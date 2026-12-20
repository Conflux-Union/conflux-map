package cn.net.rms.confluxmap.core.cache;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.ShellShape;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.model.SurfaceShellCodec;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import cn.net.rms.confluxmap.core.store.ViewportPinRegistry;
import cn.net.rms.confluxmap.core.store.WorldMutationBus;
import cn.net.rms.confluxmap.core.store.WorldMutationListener;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.DeflaterOutputStream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Step 2 verification suite covering Schema v8 dual fixed-length Deflate frames, exact 16 MiB
 * compressible/incompressible round-trips, unsigned u32 checks, 2D zero-Frame-2 decompression,
 * first-upgrade {@code .v7.bak} safety backup, {@link RegionColumns.ShellLoadState} 4-state
 * transitions, lazy Frame 2 hydration, {@code #249} clean session-end flush skip,
 * {@link SampleSource#priority()} shell retention, {@link ShellHeapBudgetMonitor}, and
 * multi-threaded {@link RegionFileWriter#lockFor(Path)} race stress testing.
 */
class RegionV8ShellStorageTest {
    private static final Logger LOGGER = LogManager.getLogger("RegionV8ShellStorageTest");
    private static final long TOKEN = 42L;

    @TempDir
    Path tempDir;

    private MapExecutors executors;
    private MapWorldService mapWorlds;
    private WorldMutationBus mutations;
    private ViewportPinRegistry viewportPins;
    private SessionGuard.Session session;

    @BeforeEach
    void setUp() {
        executors = new MapExecutors();
        mapWorlds = new MapWorldService();
        mutations = new WorldMutationBus();
        viewportPins = new ViewportPinRegistry();
        session = new SessionGuard.Session(
            TOKEN, new WorldIdentity("local", "v8-storage-test"), DimensionId.OVERWORLD
        );
        mapWorlds.switchSession(session);
    }

    @AfterEach
    void tearDown() {
        executors.shutdown(2_000L);
    }

    @Test
    void decodeColumnsOnlyNeverReadsOrDecompressesFrame2Bytes() throws Exception {
        final ChunkShell[] shells = new ChunkShell[256];
        shells[0] = makeSampleShell(SampleSource.REAL_LIVE, 100L, 64, 0xFF55AA33);
        shells[17] = makeSampleShell(SampleSource.REAL_LIVE, 101L, 78, 0xFF778899);
        final RegionFileCodec.RegionData original = makeRegionData(1, -2, shells);

        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        RegionFileCodec.encode(out, 0, original);
        final byte[] v8Bytes = out.toByteArray();

        // Determine exact byte boundary where Frame 1 ends
        final int frame1LenOff = RegionFileCodec.HEADER_SIZE + RegionFileCodec.CHUNK_TABLE_SIZE;
        final int v7CompLen = ((v8Bytes[frame1LenOff] & 0xFF) << 24)
            | ((v8Bytes[frame1LenOff + 1] & 0xFF) << 16)
            | ((v8Bytes[frame1LenOff + 2] & 0xFF) << 8)
            | (v8Bytes[frame1LenOff + 3] & 0xFF);
        final int frame2Start = frame1LenOff + 4 + v7CompLen;
        assertTrue(frame2Start < v8Bytes.length, "Frame 2 bytes must follow Frame 1");

        // Stream that explodes if ANY byte inside Frame 2 is ever touched by decodeColumnsOnly!
        final InputStream guarded = new FilterInputStream(new ByteArrayInputStream(v8Bytes)) {
            int pos;

            @Override
            public int read() throws IOException {
                if (pos >= frame2Start) {
                    throw new AssertionError("decodeColumnsOnly read into Frame 2 at byte " + pos);
                }
                final int b = super.read();
                if (b >= 0) pos++;
                return b;
            }

            @Override
            public int read(final byte[] b, final int off, final int len) throws IOException {
                if (pos >= frame2Start) {
                    throw new AssertionError("decodeColumnsOnly read into Frame 2 at byte " + pos);
                }
                final int maxAllowed = Math.min(len, frame2Start - pos);
                final int n = super.read(b, off, maxAllowed);
                if (n > 0) pos += n;
                return n;
            }
        };

        final RegionFileCodec.ColumnsDecodeResult cols = RegionFileCodec.decodeColumnsOnly(guarded, 1, -2, 0);
        assertEquals(8, cols.schemaVersion());
        assertTrue(cols.hasSurfaceShell());
        assertNull(cols.data().chunkShells(), "2D decode must not allocate Frame 2 shells");
        assertArrayEquals(original.surfaceY(), cols.data().surfaceY());

        // Now verify decodeShellsOnly skips Frame 1 and recovers identical shells
        final ChunkShell[] lazyShells = RegionFileCodec.decodeShellsOnly(
            new ByteArrayInputStream(v8Bytes), 1, -2, 0
        );
        assertNotNull(lazyShells);
        assertTrue(shells[0].contentEquals(lazyShells[0]));
        assertTrue(shells[17].contentEquals(lazyShells[17]));
        assertNull(lazyShells[1]);
    }

    @Test
    void exact16MiBCompressibleAndNearIncompressibleShellSectionsRoundTripLosslessly() throws Exception {
        // Construct two maximal legal Frame 2 sections right near 16 MiB (<= 16,777,216 B):
        // Case A: Highly compressible uniform payload; Case B: High-entropy near-incompressible payload
        // (exercises MAX_SHELL_COMPRESSED_BYTES = 16 MiB + 64 KiB for worst-case Deflate overhead!).
        for (final boolean incompressible : new boolean[]{false, true}) {
            final ChunkShell[] shells = buildExactNear16MiBShells(incompressible);
            long exactRaw = 3;
            for (final ChunkShell s : shells) {
                if (s != null) exactRaw += s.wireByteSize();
            }
            assertTrue(exactRaw > 15_900_000 && exactRaw <= SurfaceShellCodec.MAX_SHELL_SECTION_RAW_BYTES,
                "Expected near-16MiB payload, got " + exactRaw);

            final RegionFileCodec.RegionData data = makeRegionData(0, 0, shells);
            final ByteArrayOutputStream out = new ByteArrayOutputStream(incompressible ? 17_000_000 : 1_000_000);
            RegionFileCodec.encode(out, 0, data);

            final byte[] encoded = out.toByteArray();
            final RegionFileCodec.RegionData decoded = RegionFileCodec.decode(
                new ByteArrayInputStream(encoded), 0, 0, 0
            );
            assertNotNull(decoded.chunkShells());
            for (int c = 0; c < 256; c++) {
                if (shells[c] == null) {
                    assertNull(decoded.chunkShells()[c]);
                } else {
                    assertNotNull(decoded.chunkShells()[c]);
                    assertTrue(shells[c].contentEquals(decoded.chunkShells()[c]),
                        "Mismatch at chunk " + c + " (incompressible=" + incompressible + ")");
                }
            }
        }
    }

    @Test
    void unsignedU32OverflowTruncationAndTrailingBytesAreRejected() throws Exception {
        final ChunkShell[] shells = new ChunkShell[256];
        shells[0] = makeSampleShell(SampleSource.REAL_LIVE, 10L, 70, 0xFF66AA44);
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        RegionFileCodec.encode(out, 0, makeRegionData(0, 0, shells));
        final byte[] valid = out.toByteArray();

        final int f1Off = RegionFileCodec.HEADER_SIZE + RegionFileCodec.CHUNK_TABLE_SIZE;
        final int v7Len = readIntBE(valid, f1Off);
        final int f2Off = f1Off + 4 + v7Len;

        // 1. Unsigned u32 overflow (> 2 GiB, negative signed int!) on v7CompressedLen -> RegionFileException
        final byte[] badF1Len = valid.clone();
        writeIntBE(badF1Len, f1Off, 0x80000001);
        assertThrows(RegionFileCodec.RegionFileException.class, () ->
            RegionFileCodec.decodeColumnsOnly(new ByteArrayInputStream(badF1Len), 0, 0, 0)
        );

        // 2. Unsigned u32 overflow on Frame 2 shellCompressedLen -> RegionFileException
        final byte[] badF2CompLen = valid.clone();
        writeIntBE(badF2CompLen, f2Off, 0xFFFFFFFF);
        assertThrows(RegionFileCodec.RegionFileException.class, () ->
            RegionFileCodec.decode(new ByteArrayInputStream(badF2CompLen), 0, 0, 0)
        );

        // 3. Unsigned u32 overflow on Frame 2 shellRawLen -> RegionFileException
        final byte[] badF2RawLen = valid.clone();
        writeIntBE(badF2RawLen, f2Off + 4, 0x80000005);
        assertThrows(RegionFileCodec.RegionFileException.class, () ->
            RegionFileCodec.decodeShellsOnly(new ByteArrayInputStream(badF2RawLen), 0, 0, 0)
        );

        // 4. Trailing garbage bytes after Frame 2 EOF -> rejected!
        final byte[] trailing = Arrays.copyOf(valid, valid.length + 1);
        trailing[trailing.length - 1] = 0x5A;
        assertThrows(RegionFileCodec.RegionFileException.class, () ->
            RegionFileCodec.decode(new ByteArrayInputStream(trailing), 0, 0, 0)
        );

        // 5. Truncated Frame 2 -> isolated cleanly by decodeWithFrame2Isolation (Frame 1 intact!)
        final byte[] truncF2 = Arrays.copyOf(valid, valid.length - 8);
        final RegionFileCodec.IsolatedDecodeResult iso = RegionFileCodec.decodeWithFrame2Isolation(
            new ByteArrayInputStream(truncF2), 0, 0, 0
        );
        assertTrue(iso.hasSurfaceShell());
        assertTrue(iso.frame2Corrupt());
        assertNull(iso.data().chunkShells());
        assertEquals(64, iso.data().surfaceY()[0]);
    }

    @Test
    void legacyV7FirstUpgradeCreatesBackupAndAbortsOnInsufficientDiskSpace() throws Exception {
        final Path file = tempDir.resolve("r.0.0.cfr");
        final RegionFileCodec.RegionData legacyData = makeRegionData(0, 0, null);
        final byte[] v7Bytes = encodeLegacyV7(legacyData, 0);
        Files.write(file, v7Bytes);

        // 1. Insufficient usable disk space must abort v8 upgrade and leave original v7 intact!
        final boolean aborted = RegionFileWriter.writeAtomic(
            file, legacyData, 0, LOGGER, dir -> 1024L // way below existing + 64 KiB
        );
        assertFalse(aborted, "Upgrade write must abort when disk space is insufficient for .v7.bak");
        assertFalse(Files.exists(RegionFileWriter.legacyBackupPath(file)));
        assertArrayEquals(v7Bytes, Files.readAllBytes(file), "Original v7 file must stay completely untouched");

        // 2. Sufficient disk space creates .v7.bak with exact original bytes and upgrades .cfr to v8!
        final ChunkShell[] shells = new ChunkShell[256];
        shells[0] = makeSampleShell(SampleSource.REAL_LIVE, 50L, 64, 0xFF44AA22);
        final boolean upgraded = RegionFileWriter.writeAtomic(
            file, makeRegionData(0, 0, shells), 0, LOGGER
        );
        assertTrue(upgraded);
        final Path bak = RegionFileWriter.legacyBackupPath(file);
        assertTrue(Files.isRegularFile(bak));
        assertArrayEquals(v7Bytes, Files.readAllBytes(bak), ".v7.bak must match exact pre-upgrade v7 bytes");
        try (InputStream in = Files.newInputStream(file)) {
            assertEquals(8, RegionFileCodec.peekSchemaVersion(in));
        }

        // 3. Subsequent v8 writes must NOT overwrite .v7.bak
        final var bakMtime = Files.getLastModifiedTime(bak);
        assertTrue(RegionFileWriter.writeAtomic(file, makeRegionData(0, 0, shells), 0, LOGGER));
        assertEquals(bakMtime, Files.getLastModifiedTime(bak));
        assertArrayEquals(v7Bytes, Files.readAllBytes(bak));
    }

    @Test
    void shellLoadStateLifecycleLazyHydrationFlushProtectionAndCorruptSelfHealing() throws Exception {
        final Path root = tempDir.resolve("lifecycle-cache");
        final RegionDiskCache disk1 = new RegionDiskCache(
            root, session, mapWorlds, Runnable::run, mutations, viewportPins, LOGGER
        );

        // 1. New region starts ABSENT_ON_DISK; putChunk with shell + flush -> LOADED
        final ChunkShell shell0 = makeSampleShell(SampleSource.REAL_LIVE, 10L, 64, 0xFF55AA33);
        final ChunkShell shell1 = makeSampleShell(SampleSource.REAL_LIVE, 10L, 72, 0xFF3377CC);
        putChunkWithShell(0, 0, (short) 64, shell0, SampleSource.REAL_LIVE, 10L);
        putChunkWithShell(1, 0, (short) 72, shell1, SampleSource.REAL_LIVE, 10L);
        final RegionColumns reg1 = mapWorlds.current().store(MapLayer.SURFACE).region(0, 0);
        assertEquals(RegionColumns.ShellLoadState.ABSENT_ON_DISK, reg1.shellLoadState());

        disk1.flushRegionIfDirty(MapLayer.SURFACE.type(), 0, 0);
        assertEquals(RegionColumns.ShellLoadState.LOADED, reg1.shellLoadState());

        // 2. New session: 2D load -> NOT_LOADED (memory shells null!)
        final SessionGuard.Session session2 = new SessionGuard.Session(TOKEN + 1, session.world(), DimensionId.OVERWORLD);
        mapWorlds.switchSession(session2);
        final RegionDiskCache disk2 = new RegionDiskCache(
            root, session2, mapWorlds, Runnable::run, mutations, viewportPins, LOGGER
        );
        disk2.awaitRegionLoaded(MapLayer.SURFACE.type(), 0, 0).join();

        final RegionColumns reg2 = mapWorlds.current().store(MapLayer.SURFACE).region(0, 0);
        assertNotNull(reg2);
        assertEquals(RegionColumns.ShellLoadState.NOT_LOADED, reg2.shellLoadState());
        assertNull(reg2.chunkShell(0, 0), "2D load must NOT hydrate Frame 2 shells into memory");

        // 3. Edit chunk (2,0) in K=1 mode while NOT_LOADED and flush:
        //    Disk must keep shell0 & shell1 intact, AND memory MUST stay NOT_LOADED (Rule c)!
        putChunkWithShell(2, 0, (short) 80, null, SampleSource.REAL_LIVE, 20L);
        disk2.flushRegionIfDirty(MapLayer.SURFACE.type(), 0, 0);
        assertEquals(RegionColumns.ShellLoadState.NOT_LOADED, reg2.shellLoadState(),
            "Flushing a NOT_LOADED region must NOT falsely flip memory state to LOADED");
        assertNull(reg2.chunkShell(0, 0), "Flush merge must not hydrate memory shells");

        // Verify disk preserved shell0 & shell1 alongside newly written chunk (2,0)
        final Path cfr = disk2.regionFile(MapLayer.SURFACE.type(), 0, 0);
        try (InputStream in = Files.newInputStream(cfr)) {
            final RegionFileCodec.RegionData onDisk = RegionFileCodec.decode(in, 0, 0, 0);
            assertNotNull(onDisk.chunkShells());
            assertTrue(shell0.contentEquals(onDisk.chunkShells()[0]));
            assertTrue(shell1.contentEquals(onDisk.chunkShells()[1]));
            assertEquals((short) 80, onDisk.surfaceY()[2 * 16]);
        }

        // 4. Before lazy Frame 2 finishes, a fresher REAL_LIVE shell arrives for chunk (0,0)
        final ChunkShell newerLiveShell0 = makeSampleShell(SampleSource.REAL_LIVE, 99L, 95, 0xFFDD4422);
        putChunkWithShell(0, 0, (short) 95, newerLiveShell0, SampleSource.REAL_LIVE, 99L);
        final int versionBeforeLazy = reg2.version();
        final AtomicInteger hydratedNotifications = new AtomicInteger();
        mutations.subscribe(new WorldMutationListener() {
            @Override
            public void onRegionShellsHydrated(
                final long sessionToken,
                final DimensionId dimension,
                final MapLayer.Type layer,
                final int rx,
                final int rz
            ) {
                hydratedNotifications.incrementAndGet();
            }
        });

        // Trigger 2.5D lazy hydration -> LOADED, version unchanged, shell1 hydrated, newerLiveShell0 preserved!
        disk2.ensureShellLoadedAsync(MapLayer.SURFACE.type(), 0, 0).join();
        assertEquals(RegionColumns.ShellLoadState.LOADED, reg2.shellLoadState());
        assertEquals(versionBeforeLazy, reg2.version(), "Pure disk shell hydration must NEVER bump version");
        assertEquals(1, hydratedNotifications.get());
        assertTrue(newerLiveShell0.contentEquals(reg2.chunkShell(0, 0)),
            "Lazy disk hydration must NEVER overwrite fresher REAL_LIVE shell");
        assertTrue(shell1.contentEquals(reg2.chunkShell(1, 0)),
            "Lazy disk hydration must populate untouched disk shell1");

        // 5. Corrupt Frame 2 on disk -> next session 2D loads Frame 1 OK -> 2.5D lazy load enters
        //    CORRUPT_FALLBACK + bumps version++ -> flush heals file and recovers state cleanly!
        disk2.flushRegionIfDirty(MapLayer.SURFACE.type(), 0, 0);
        final byte[] rawDisk = Files.readAllBytes(cfr);
        // Flip the last 4 bytes (inside Frame 2 compressed payload)
        for (int i = rawDisk.length - 4; i < rawDisk.length; i++) {
            rawDisk[i] ^= (byte) 0xFF;
        }
        Files.write(cfr, rawDisk);

        final SessionGuard.Session session3 = new SessionGuard.Session(TOKEN + 2, session.world(), DimensionId.OVERWORLD);
        mapWorlds.switchSession(session3);
        final RegionDiskCache disk3 = new RegionDiskCache(
            root, session3, mapWorlds, Runnable::run, mutations, viewportPins, LOGGER
        );
        disk3.awaitRegionLoaded(MapLayer.SURFACE.type(), 0, 0).join();
        final RegionColumns reg3 = mapWorlds.current().store(MapLayer.SURFACE).region(0, 0);
        assertEquals(RegionColumns.ShellLoadState.NOT_LOADED, reg3.shellLoadState());
        final int verBeforeCorrupt = reg3.version();

        disk3.ensureShellLoadedAsync(MapLayer.SURFACE.type(), 0, 0).join();
        assertEquals(RegionColumns.ShellLoadState.CORRUPT_FALLBACK, reg3.shellLoadState());
        assertEquals(verBeforeCorrupt + 1, reg3.version(),
            "CORRUPT_FALLBACK must bump version++ so next flush auto-heals the file");

        // Flush repairs the corrupt file and recovers to ABSENT_ON_DISK (no live shells in reg3)
        final int verBeforeHealFlush = reg3.version();
        disk3.flushRegionIfDirty(MapLayer.SURFACE.type(), 0, 0);
        assertEquals(RegionColumns.ShellLoadState.ABSENT_ON_DISK, reg3.shellLoadState());
        assertEquals(verBeforeHealFlush, reg3.version(), "Healing flush must not add an extra version++");
        try (InputStream in = Files.newInputStream(cfr)) {
            final RegionFileCodec.ColumnsDecodeResult healed = RegionFileCodec.decodeColumnsOnly(in, 0, 0, 0);
            assertFalse(healed.hasSurfaceShell());
            assertEquals((short) 95, healed.data().surfaceY()[0]);
        }
    }

    @Test
    void issue249CleanNotLoadedRegionsSkippedOnSessionEndFlush() throws Exception {
        final Path root = tempDir.resolve("issue-249");
        final RegionDiskCache writerCache = new RegionDiskCache(
            root, session, mapWorlds, Runnable::run, mutations, viewportPins, LOGGER
        );

        // Seed 6 v8 regions with shells on disk
        for (int rx = 0; rx < 6; rx++) {
            final ChunkShell sh = makeSampleShell(SampleSource.REAL_LIVE, 5L, 64 + rx, 0xFF55AA33);
            putChunkWithShell(rx * 16, 0, (short) (64 + rx), sh, SampleSource.REAL_LIVE, 5L);
            writerCache.flushRegionIfDirty(MapLayer.SURFACE.type(), rx, 0);
        }

        // Fresh session: 2D read-only browse loads all 6 regions (all NOT_LOADED)
        final SessionGuard.Session browseSession = new SessionGuard.Session(TOKEN + 1, session.world(), DimensionId.OVERWORLD);
        mapWorlds.switchSession(browseSession);
        final AtomicInteger diskOpens = new AtomicInteger();
        final RegionDiskCache browseCache = new RegionDiskCache(
            browseSession,
            root.resolve("local/v8-storage-test"),
            mapWorlds,
            Runnable::run,
            mutations,
            viewportPins,
            LOGGER,
            true,
            false,
            file -> {
                diskOpens.incrementAndGet();
                return Files.newInputStream(file);
            }
        );
        for (int rx = 0; rx < 6; rx++) {
            browseCache.awaitRegionLoaded(MapLayer.SURFACE.type(), rx, 0).join();
            assertEquals(
                RegionColumns.ShellLoadState.NOT_LOADED,
                mapWorlds.current().store(MapLayer.SURFACE).region(rx, 0).shellLoadState()
            );
        }
        assertEquals(6, diskOpens.get(), "Each region opened once for Frame 1 decodeColumnsOnly");

        // Record file modification times, then run session-end flush with ZERO modifications
        final var mtimesBefore = new java.nio.file.attribute.FileTime[6];
        for (int rx = 0; rx < 6; rx++) {
            mtimesBefore[rx] = Files.getLastModifiedTime(browseCache.regionFile(MapLayer.SURFACE.type(), rx, 0));
        }
        diskOpens.set(0);
        browseCache.flushAllOnSessionEnd(mapWorlds.current()).join();
        assertEquals(0, diskOpens.get(), "#249: clean NOT_LOADED regions must NOT trigger Frame 2 reads on session end");
        for (int rx = 0; rx < 6; rx++) {
            assertEquals(
                mtimesBefore[rx],
                Files.getLastModifiedTime(browseCache.regionFile(MapLayer.SURFACE.type(), rx, 0)),
                "Clean region r." + rx + ".0 must not be rewritten on session end"
            );
        }

        // Modify ONLY region (3,0), then flushAllOnSessionEnd -> ONLY region (3,0) opens disk & preserves Frame 2!
        putChunkWithShell(3 * 16 + 1, 0, (short) 99, null, SampleSource.REAL_LIVE, 50L);
        browseCache.flushAllOnSessionEnd(mapWorlds.current()).join();
        assertEquals(1, diskOpens.get(), "Only the single dirty NOT_LOADED region should read Frame 2 for merge");
        try (InputStream in = Files.newInputStream(browseCache.regionFile(MapLayer.SURFACE.type(), 3, 0))) {
            final RegionFileCodec.RegionData onDisk = RegionFileCodec.decode(in, 3, 0, 0);
            assertNotNull(onDisk.chunkShells());
            assertNotNull(onDisk.chunkShells()[0], "Preserved existing Frame 2 shell in modified NOT_LOADED region");
        }
    }

    @Test
    void sampleSourcePriorityAndShellOnlyChangeDetectionAreStrict() {
        // Verify REAL_SCAN (ordinal=5, priority=3) < REAL_CACHED (ordinal=3, priority=4) < REAL_LIVE (ordinal=4, priority=5)
        assertEquals(5, SampleSource.REAL_SCAN.ordinal());
        assertEquals(3, SampleSource.REAL_SCAN.priority());
        assertEquals(4, SampleSource.REAL_CACHED.priority());

        final ChunkShell cachedShell = makeSampleShell(SampleSource.REAL_CACHED, 10L, 64, 0xFF448844);
        putChunkWithShell(0, 0, (short) 64, cachedShell, SampleSource.REAL_CACHED, 10L);
        final RegionColumns reg = mapWorlds.current().store(MapLayer.SURFACE).region(0, 0);
        assertNotNull(reg.chunkShell(0, 0));

        // REAL_SCAN has higher ordinal (5 > 3) but LOWER priority (3 < 4): must NOT overwrite or clear shell!
        putChunkWithShell(0, 0, (short) 64, null, SampleSource.REAL_SCAN, 999L);
        assertTrue(cachedShell.contentEquals(reg.chunkShell(0, 0)),
            "REAL_SCAN (priority 3) must NEVER clear REAL_CACHED (priority 4) shell despite higher ordinal");

        // Same source (REAL_CACHED) with OLDER revision (5 < 10) and null shell: must keep existing shell!
        putChunkWithShell(0, 0, (short) 64, null, SampleSource.REAL_CACHED, 5L);
        assertTrue(cachedShell.contentEquals(reg.chunkShell(0, 0)));

        // Same source (REAL_CACHED) with NEWER revision (20 > 10) and null shell: clears obsolete shell!
        putChunkWithShell(0, 0, (short) 64, null, SampleSource.REAL_CACHED, 20L);
        assertNull(reg.chunkShell(0, 0));

        // Live K=1 snapshot (REAL_LIVE, shell == null) must NEVER wipe an existing REAL_LIVE or
        // REAL_CACHED shell back to K=1 fallback while sliced shell capture is in flight.
        final ChunkShell liveShell = makeSampleShell(SampleSource.REAL_LIVE, 100L, 80, 0xFF4CAF50);
        putChunkWithShell(0, 0, (short) 80, liveShell, SampleSource.REAL_LIVE, 100L);
        assertNotNull(reg.chunkShell(0, 0));
        putChunkWithShell(0, 0, (short) 80, null, SampleSource.REAL_LIVE, 200L);
        assertNotNull(reg.chunkShell(0, 0),
            "Live K=1 recapture must preserve existing REAL_LIVE ChunkShell until sliced capture replaces it");
        assertTrue(liveShell.contentEquals(reg.chunkShell(0, 0)));

        // Reloading Frame 2 from disk (mergeDiskShells): must NOT drop a REAL_LIVE or REAL_SCAN
        // disk shell when memory has REAL_LIVE K=1 with a newer revision and null shell.
        putChunkWithShell(2, 0, (short) 72, null, SampleSource.REAL_LIVE, 500L);
        putChunkWithShell(3, 0, (short) 72, null, SampleSource.REAL_LIVE, 500L);
        assertNull(reg.chunkShell(2, 0));
        assertNull(reg.chunkShell(3, 0));
        final ChunkShell[] diskReload = new ChunkShell[RegionColumns.CHUNKS * RegionColumns.CHUNKS];
        final ChunkShell olderLiveShell = makeSampleShell(SampleSource.REAL_LIVE, 100L, 72, 0xFF228822);
        final ChunkShell scanShell = makeSampleShell(SampleSource.REAL_SCAN, 50L, 72, 0xFF336699);
        diskReload[2] = olderLiveShell;
        diskReload[3] = scanShell;
        final int mergedReload = reg.mergeDiskShells(diskReload, RegionColumns.ShellLoadState.LOADED);
        assertEquals(2, mergedReload, "mergeDiskShells must accept older-rev REAL_LIVE and REAL_SCAN shells under REAL_LIVE K=1");
        assertTrue(olderLiveShell.contentEquals(reg.chunkShell(2, 0)));
        assertTrue(scanShell.contentEquals(reg.chunkShell(3, 0)));

        // Shell-only change (identical v7 planes, different ChunkShell underside) MUST bump version++!
        final ChunkShell bridgeA = makeSampleShell(SampleSource.REAL_LIVE, 1L, 70, 0xFF888888);
        final ChunkShell bridgeB = makeSampleShell(SampleSource.REAL_LIVE, 2L, 70, 0xFF996633);
        putChunkWithShell(1, 0, (short) 70, bridgeA, SampleSource.REAL_LIVE, 1L);
        final int vA = reg.version();
        // Re-putting identical v7 + identical shell -> NO version bump!
        putChunkWithShell(1, 0, (short) 70, bridgeA, SampleSource.REAL_LIVE, 1L);
        assertEquals(vA, reg.version());
        // Same v7 top surface, different ChunkShell -> MUST bump version++!
        putChunkWithShell(1, 0, (short) 70, bridgeB, SampleSource.REAL_LIVE, 2L);
        assertEquals(vA + 1, reg.version(), "Shell-only change must bump RegionColumns.version()");
    }

    @Test
    void shellHeapBudgetMonitorEvictsFarthestRegionsUnderBudget() throws Exception {
        final Path root = tempDir.resolve("heap-budget");
        final ChunkShell sample = makeSampleShell(SampleSource.REAL_LIVE, 1L, 64, 0xFF55AA33);
        final long oneRegionBytes = sample.estimatedBytes();

        // Cap heap budget to hold at most 2 regions' worth of shells
        final ShellHeapBudgetMonitor monitor = new ShellHeapBudgetMonitor(oneRegionBytes * 2 + 64);
        final RegionDiskCache disk = new RegionDiskCache(
            session, root.resolve("local/v8-storage-test"), mapWorlds, Runnable::run,
            mutations, viewportPins, LOGGER, true, false, Files::newInputStream, monitor
        );

        // Populate 4 regions at distances 0, 1, 2, 3 from player (0, 0)
        for (int rx = 0; rx < 4; rx++) {
            putChunkWithShell(rx * 16, 0, (short) 64, sample, SampleSource.REAL_LIVE, 1L);
        }
        assertEquals(4, mapWorlds.current().store(MapLayer.SURFACE).regionCount());

        // Sweep with player at (0, 0): regions (3,0) and (2,0) are evicted to meet the 2-region shell cap,
        // while nearest (0,0) and (1,0) remain resident!
        disk.sweepForTest(0, 0);
        assertNotNull(mapWorlds.current().store(MapLayer.SURFACE).region(0, 0));
        assertNotNull(mapWorlds.current().store(MapLayer.SURFACE).region(1, 0));
        assertNull(mapWorlds.current().store(MapLayer.SURFACE).region(2, 0), "Farthest regions should be evicted");
        assertNull(mapWorlds.current().store(MapLayer.SURFACE).region(3, 0), "Farthest regions should be evicted");
        assertTrue(Files.isRegularFile(disk.regionFile(MapLayer.SURFACE.type(), 3, 0)),
            "Evicted region must be safely flushed to disk first");
    }

    @Test
    void concurrentFileLockStressLoadShellFlushEvictRemainsConsistent() throws Exception {
        final Path root = tempDir.resolve("stress-cache");
        final ExecutorService ioPool = Executors.newFixedThreadPool(4);
        final RegionDiskCache disk = new RegionDiskCache(
            session, root.resolve("local/v8-storage-test"), mapWorlds, ioPool,
            mutations, viewportPins, LOGGER, true, false, Files::newInputStream
        );

        // Seed 4 regions on disk
        for (int rx = 0; rx < 4; rx++) {
            final ChunkShell sh = makeSampleShell(SampleSource.REAL_LIVE, 1L, 64 + rx, 0xFF55AA33);
            putChunkWithShell(rx * 16, 0, (short) (64 + rx), sh, SampleSource.REAL_LIVE, 1L);
        }
        disk.flushAllOnSessionEnd(mapWorlds.current()).join();

        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(4);

        // Thread 1: Live chunk writer updating shells
        ioPool.execute(() -> {
            try {
                start.await();
                for (int i = 0; i < 40; i++) {
                    final int rx = i % 4;
                    final ChunkShell sh = makeSampleShell(SampleSource.REAL_LIVE, 10L + i, 70 + (i % 20), 0xFF44AA55 + i);
                    putChunkWithShell(rx * 16 + (i % 4), 0, (short) (70 + (i % 20)), sh, SampleSource.REAL_LIVE, 10L + i);
                }
            } catch (final Throwable t) {
                failure.compareAndSet(null, t);
            } finally {
                done.countDown();
            }
        });
        // Thread 2: Lazy 2.5D shell hydrator
        ioPool.execute(() -> {
            try {
                start.await();
                for (int i = 0; i < 40; i++) {
                    disk.ensureShellLoadedAsync(MapLayer.SURFACE.type(), i % 4, 0).join();
                }
            } catch (final Throwable t) {
                failure.compareAndSet(null, t);
            } finally {
                done.countDown();
            }
        });
        // Thread 3: Flusher & sweeper (player far away at (100, 100) to exercise eviction races!)
        ioPool.execute(() -> {
            try {
                start.await();
                for (int i = 0; i < 15; i++) {
                    disk.sweepForTest(100, 100);
                }
            } catch (final Throwable t) {
                failure.compareAndSet(null, t);
            } finally {
                done.countDown();
            }
        });
        // Thread 4: 2D loader re-loading evicted regions
        ioPool.execute(() -> {
            try {
                start.await();
                for (int i = 0; i < 30; i++) {
                    final CompletableFuture<Void> f = disk.ensureRegionLoadedAsync(MapLayer.SURFACE.type(), i % 4, 0);
                    if (f != null) f.join();
                }
            } catch (final Throwable t) {
                failure.compareAndSet(null, t);
            } finally {
                done.countDown();
            }
        });

        start.countDown();
        assertTrue(done.await(20, TimeUnit.SECONDS), "Stress threads timed out (possible deadlock)");
        ioPool.shutdown();
        assertTrue(ioPool.awaitTermination(10, TimeUnit.SECONDS));
        if (failure.get() != null) {
            throw new AssertionError("Concurrent lock stress test failed", failure.get());
        }

        // Every region file on disk must decode cleanly with zero corruption!
        for (int rx = 0; rx < 4; rx++) {
            final Path cfr = disk.regionFile(MapLayer.SURFACE.type(), rx, 0);
            assertTrue(Files.isRegularFile(cfr));
            try (InputStream in = Files.newInputStream(cfr)) {
                final RegionFileCodec.RegionData decoded = RegionFileCodec.decode(in, rx, 0, 0);
                assertNotNull(decoded.chunkShells());
            }
        }
    }

    // ---- Test Fixtures ----

    private void putChunkWithShell(
        final int chunkX,
        final int chunkZ,
        final short y,
        final ChunkShell shell,
        final SampleSource source,
        final long revision
    ) {
        final short[] surfaceY = new short[ChunkSnapshot.COLUMNS];
        final String[] biomeId = new String[ChunkSnapshot.COLUMNS];
        final byte[] fluidDepth = new byte[ChunkSnapshot.COLUMNS];
        final int[] baseArgb = new int[ChunkSnapshot.COLUMNS];
        final int[] tintArgb = new int[ChunkSnapshot.COLUMNS];
        final int[] overlayArgb = new int[ChunkSnapshot.COLUMNS];
        final byte[] kind = new byte[ChunkSnapshot.COLUMNS];
        final byte[] light = new byte[ChunkSnapshot.COLUMNS];
        Arrays.fill(surfaceY, y);
        Arrays.fill(biomeId, "minecraft:plains");
        Arrays.fill(baseArgb, 0xFF55AA33);
        Arrays.fill(tintArgb, 0xFFFFFFFF);
        Arrays.fill(kind, (byte) SurfaceKind.LAND.ordinal());
        final ChunkSnapshot snap = new ChunkSnapshot(
            chunkX, chunkZ, mapWorlds.current().session().token(), revision,
            surfaceY, biomeId, fluidDepth, baseArgb, baseArgb, tintArgb, overlayArgb, overlayArgb,
            kind, light, shell
        );
        mapWorlds.current().put(MapLayer.SURFACE, snap, source);
    }

    private static ChunkShell makeSampleShell(
        final SampleSource source,
        final long revision,
        final int topY,
        final int topArgb
    ) {
        final ChunkShell.Builder b = new ChunkShell.Builder(ChunkShell.QualityTier.STANDARD, source, revision);
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                b.addSegment(
                    lx, lz, topY, 4,
                    ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    topArgb, 0xFF866043, 15, 0, 16
                );
            }
        }
        return b.build();
    }

    private static ChunkShell[] buildExactNear16MiBShells(final boolean incompressible) {
        // Each chunk with 14 layers/col (3,584 nodes) + 3,500 palette entries = 277 + 28,000 + 35,840 = 64,117 B.
        // 256 chunks * 64,117 B + 3 B = 16,413,955 B (~15.65 MiB <= 16 MiB).
        // Add 2 more chunks or bump palette to 3,665 -> 277 + 29,320 + 35,840 = 65,437 B * 256 + 3 = 16,751,875 B (~15.98 MiB)!
        final ChunkShell[] out = new ChunkShell[256];
        final Random rng = new Random(0x5EED_16L);
        final int layers = 14;
        final int nodes = 256 * layers; // 3,584
        final int palSize = 3665;
        for (int c = 0; c < 256; c++) {
            final int[] palTop = new int[palSize];
            final int[] palSide = new int[palSize];
            for (int p = 0; p < palSize; p++) {
                palTop[p] = incompressible ? (0xFF000000 | rng.nextInt(0x01000000)) : (0xFF000000 | ((c * 31 + p) & 0xFFFFFF));
                palSide[p] = incompressible ? (0xFF000000 | rng.nextInt(0x01000000)) : (0xFF000000 | ((p * 17) & 0xFFFFFF));
            }
            final int[] colOffsets = new int[257];
            final short[] yTop = new short[nodes];
            final byte[] thick = new byte[nodes];
            final byte[] shape = new byte[nodes];
            final short[] meta = new short[nodes];
            final byte[] flags = new byte[nodes];
            final short[] palIdx = new short[nodes];
            final byte[] light = new byte[nodes];
            int k = 0;
            for (int col = 0; col < 256; col++) {
                colOffsets[col] = k;
                for (int l = 0; l < layers; l++) {
                    yTop[k] = (short) (240 - l * 10);
                    thick[k] = incompressible ? (byte) rng.nextInt(4) : (byte) 0;
                    shape[k] = incompressible ? (byte) rng.nextInt(11) : (byte) 0;
                    meta[k] = incompressible ? (short) rng.nextInt(0x10000) : (short) 0;
                    flags[k] = incompressible ? (byte) (rng.nextInt(0x40)) : (byte) 0;
                    palIdx[k] = (short) (incompressible ? rng.nextInt(palSize) : (k % palSize));
                    light[k] = incompressible ? (byte) rng.nextInt(256) : (byte) 0xF0;
                    k++;
                }
            }
            colOffsets[256] = k;
            out[c] = new ChunkShell(
                (byte) ChunkShell.QualityTier.DEEP.code(),
                SampleSource.REAL_LIVE,
                c + 1L,
                0xA83A84D8,
                (short) 90,
                (short) 240,
                palTop, palSide, colOffsets,
                yTop, thick, shape, meta, flags, palIdx, light
            );
        }
        return out;
    }

    private static RegionFileCodec.RegionData makeRegionData(
        final int rx,
        final int rz,
        final ChunkShell[] shells
    ) {
        final byte[] src = new byte[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        final int[] upd = new int[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        final long[] rev = new long[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        src[0] = (byte) SampleSource.REAL_LIVE.ordinal();
        upd[0] = 1_700_000_000;
        rev[0] = 10L;
        final short[] y = new short[RegionFileCodec.COLUMN_COUNT];
        Arrays.fill(y, (short) 64);
        final String[] biomes = new String[RegionFileCodec.COLUMN_COUNT];
        Arrays.fill(biomes, "minecraft:plains");
        final byte[] kind = new byte[RegionFileCodec.COLUMN_COUNT];
        Arrays.fill(kind, (byte) SurfaceKind.LAND.ordinal());
        final int[] argb = new int[RegionFileCodec.COLUMN_COUNT];
        Arrays.fill(argb, 0xFF55AA33);
        return new RegionFileCodec.RegionData(
            rx, rz, 1_700_000_123_456L,
            src, upd, rev,
            y, new byte[RegionFileCodec.COLUMN_COUNT], kind, biomes,
            argb, argb, argb, new int[RegionFileCodec.COLUMN_COUNT], new int[RegionFileCodec.COLUMN_COUNT],
            new byte[RegionFileCodec.COLUMN_COUNT],
            shells
        );
    }

    private static byte[] encodeLegacyV7(final RegionFileCodec.RegionData data, final int layerOrdinal) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final DataOutputStream header = new DataOutputStream(out);
        header.write(RegionFileCodec.MAGIC);
        header.writeByte(RegionFileCodec.FORMAT_VERSION);
        header.writeByte(7);
        header.writeByte(RegionFileCodec.SOURCE_CLASS);
        header.writeByte(layerOrdinal);
        header.writeInt(data.rx());
        header.writeInt(data.rz());
        header.writeLong(data.lastWriteEpochMs());
        header.write(new byte[8]);
        for (int i = 0; i < RegionFileCodec.CHUNK_TABLE_ENTRIES; i++) {
            header.writeByte(data.chunkSourceOrdinal()[i]);
            header.writeInt(data.chunkUpdateEpochSeconds()[i]);
            header.writeLong(data.chunkSourceRevision()[i]);
        }
        header.flush();
        final DeflaterOutputStream comp = new DeflaterOutputStream(out);
        final DataOutputStream cols = new DataOutputStream(comp);
        cols.writeInt(1);
        cols.writeUTF("minecraft:plains");
        for (int i = 0; i < RegionFileCodec.COLUMN_COUNT; i++) {
            cols.writeShort(data.surfaceY()[i]);
            cols.writeByte(data.fluidDepth()[i]);
            cols.writeByte(data.kind()[i]);
            cols.writeShort(1);
            cols.writeInt(data.baseArgb()[i]);
            cols.writeInt(data.xaeroBaseArgb()[i]);
            cols.writeInt(data.biomeTint()[i]);
            cols.writeInt(data.overlayArgb()[i]);
            cols.writeInt(data.xaeroOverlayArgb()[i]);
            cols.writeByte(data.light()[i]);
        }
        cols.flush();
        comp.finish();
        return out.toByteArray();
    }

    private static int readIntBE(final byte[] b, final int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
            | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static void writeIntBE(final byte[] b, final int off, final int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }
}
