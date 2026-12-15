package cn.net.rms.confluxmap.core.predict;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.net.ChunkPatchCodec;
import cn.net.rms.confluxmap.core.net.PatchCodec;
import cn.net.rms.confluxmap.core.net.Proto;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.util.ChunkRegionSlice;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CorrectionStoreTest {
    @Test
    void absoluteSourceProfileSurvivesReload(@TempDir final Path tempDir) {
        final CorrectionStore.Key key = new CorrectionStore.Key(
            "minecraft:overworld", 0, 0, 0
        );
        final CorrectionStore writer = new CorrectionStore(tempDir);
        writer.apply(
            key,
            1L,
            new byte[Proto.PATCH_PRESENCE_BYTES],
            new PatchCodec.Patch(List.of()),
            Proto.PATCH_MODE_ABSOLUTE,
            "",
            10_000L
        );
        writer.flush();

        final CorrectionTile reopened = new CorrectionStore(tempDir).get(key);

        assertEquals(Proto.PATCH_MODE_ABSOLUTE, reopened.patchMode());
        assertEquals("", reopened.baselineProfile());
    }

    @Test
    void regionSliceRevisionAndFreshnessSurviveReload(@TempDir final Path tempDir) {
        final String dimension = "minecraft:overworld";
        final ChunkRegionSlice slice = new ChunkRegionSlice(0, 0, 15, 3, 15, 4);
        final byte[] generated = new byte[ChunkPatchCodec.maskBytes(2)];
        final byte[] evaluated = new byte[ChunkPatchCodec.maskBytes(2)];
        ChunkPatchCodec.setBit(generated, 0);
        ChunkPatchCodec.setBit(evaluated, 0);
        ChunkPatchCodec.setBit(evaluated, 1);
        final ChunkPatchCodec.Patch patch = new ChunkPatchCodec.Patch(
            1, 2, 1, generated, evaluated,
            List.of(new PatchCodec.Sample(0, 1, 70, 1, 1, 0))
        );
        final CorrectionStore writer = new CorrectionStore(tempDir);
        writer.applyRegionSlice(dimension, 4, slice, patch, 10_000L);
        final long revision = writer.regionSliceRevision(dimension, 4, slice);
        writer.flush();

        final CorrectionStore reopened = new CorrectionStore(tempDir);

        assertEquals(revision, reopened.regionSliceRevision(dimension, 4, slice));
        assertTrue(reopened.regionSliceFreshAt(dimension, 4, slice, 10_500L, 1_000L));
        assertEquals(70, reopened.get(new CorrectionStore.Key(dimension, 4, 0, 0))
            .sampleAt(3 * 256 + 15).surfaceY());
    }

    @Test
    void regionRevisionAndFreshnessAreNotReusedAcrossSourceProfiles(
        @TempDir final Path tempDir
    ) {
        final String dimension = "minecraft:overworld";
        final ChunkRegionSlice slice = new ChunkRegionSlice(0, 0, 0, 0, 0, 0);
        final ChunkPatchCodec.Patch patch = new ChunkPatchCodec.Patch(
            1, 1, 1, new byte[] {1}, new byte[] {1}, List.of()
        );
        final CorrectionStore store = new CorrectionStore(tempDir);
        store.applyRegionSlice(
            dimension,
            4,
            slice,
            patch,
            Proto.PATCH_MODE_RESIDUAL,
            "baseline-v1",
            10_000L
        );

        assertEquals(
            Long.MIN_VALUE,
            store.regionSliceRevision(
                dimension, 4, slice, Proto.PATCH_MODE_RESIDUAL, "baseline-v2"
            )
        );
        assertFalse(store.regionSliceFreshAt(
            dimension,
            4,
            slice,
            10_500L,
            1_000L,
            Proto.PATCH_MODE_ABSOLUTE,
            ""
        ));
    }

    @Test
    void regionInvalidationAtOneLodDropsFreshnessAtOtherLoadedLodsWithoutAllocatingNewTiles(
        @TempDir final Path tempDir
    ) {
        final String dimension = "minecraft:overworld";
        final ChunkRegionSlice cached = new ChunkRegionSlice(0, 0, 0, 0, 13, 0);
        final byte[] evaluated = new byte[ChunkPatchCodec.maskBytes(14 * 16 * 16)];
        final ChunkPatchCodec.Patch patch = new ChunkPatchCodec.Patch(
            14, 1, 16, new byte[ChunkPatchCodec.maskBytes(14)], evaluated, List.of()
        );
        final CorrectionStore store = new CorrectionStore(tempDir);
        store.applyRegionSlice(
            dimension, 0, cached, patch,
            Proto.PATCH_MODE_RESIDUAL, "baseline-v1", 10_000L
        );
        assertTrue(store.regionSliceFreshAt(
            dimension, 0, cached, 10_500L, 1_000L,
            Proto.PATCH_MODE_RESIDUAL, "baseline-v1"
        ));

        store.invalidateRegionSlice(
            dimension, 1, new ChunkRegionSlice(0, 0, 0, 0, 15, 15)
        );

        assertFalse(store.regionSliceFreshAt(
            dimension, 0, cached, 10_500L, 1_000L,
            Proto.PATCH_MODE_RESIDUAL, "baseline-v1"
        ));
        assertNull(
            store.loadedCoverage(new WorldIdentity("local", "world"), DimensionId.OVERWORLD, 1, 0, 0),
            "cross-LOD invalidation must not allocate a correction tile for an uncached LOD"
        );
    }

    @Test
    void readOnlyRegionSliceQueriesAndInvalidationDoNotAllocateEmptyTiles(
        @TempDir final Path tempDir
    ) {
        final String dimension = "minecraft:overworld";
        final ChunkRegionSlice slice = new ChunkRegionSlice(0, 0, 0, 0, 0, 0);
        final CorrectionStore store = new CorrectionStore(tempDir);

        assertEquals(
            slice,
            store.trimFreshRegionSlice(
                dimension, 0, slice, 1_000L, 1_000L,
                Proto.PATCH_MODE_RESIDUAL, "baseline-v1",
                cn.net.rms.confluxmap.core.net.CorrectionProfile.SOURCE_LIGHT_V2
            )
        );
        assertFalse(store.regionSliceFreshAt(
            dimension, 0, slice, 1_000L, 1_000L,
            Proto.PATCH_MODE_RESIDUAL, "baseline-v1"
        ));
        assertEquals(
            Long.MIN_VALUE,
            store.regionSliceRevision(dimension, 0, slice)
        );
        assertFalse(store.invalidateRegionSlice(
            dimension, 1, new ChunkRegionSlice(0, 0, 0, 0, 15, 15)
        ));
        final WorldIdentity world = new WorldIdentity("local", "world");
        assertNull(store.loadedCoverage(world, DimensionId.OVERWORLD, 0, 0, 0));
        assertNull(store.loadedCoverage(world, DimensionId.OVERWORLD, 1, 0, 0));
    }

    @Test
    void missesAvoidRepeatProbesAndRetryAfterExternalFileAppears(@TempDir final Path tempDir) {
        final AtomicInteger probes = new AtomicInteger();
        final AtomicLong nanos = new AtomicLong();
        final CorrectionStore store = new CorrectionStore(tempDir, path -> {
            probes.incrementAndGet();
            return Files.isRegularFile(path);
        }, nanos::get);
        final DimensionId dimension = DimensionId.OVERWORLD;
        for (int pass = 0; pass < 16; pass++) {
            for (int x = 0; x < 32; x++) {
                assertNull(store.residentOrPersisted(dimension, 4, x, 0));
            }
        }
        assertEquals(32, probes.get());

        final CorrectionStore writer = new CorrectionStore(tempDir);
        final CorrectionStore.Key key = new CorrectionStore.Key(dimension.toString(), 4, 0, 0);
        writer.apply(key, 7L, new byte[Proto.PATCH_PRESENCE_BYTES], new PatchCodec.Patch(List.of()));
        writer.flush();
        nanos.addAndGet(TimeUnit.MINUTES.toNanos(1));

        final CorrectionTile restored = store.residentOrPersisted(dimension, 4, 0, 0);
        assertNotNull(restored);
        assertTrue(restored.hasCommittedState());
        assertEquals(7L, restored.storedRevision());
        assertEquals(33, probes.get());
    }

    @Test
    void missesDoNotHidePartialPatchesOrCorrectionsInAnotherWorld(@TempDir final Path tempDir) {
        final WorldIdentity first = WorldIdentity.singleplayer("read-miss-first");
        final WorldIdentity second = WorldIdentity.singleplayer("read-miss-second");
        final DimensionId dimension = DimensionId.OVERWORLD;
        final CorrectionStore.Key key = new CorrectionStore.Key(dimension.toString(), 4, 0, 0);
        final CorrectionStore store = new CorrectionStore(tempDir, Files::isRegularFile, () -> 0L);
        final byte[] presence = new byte[Proto.PATCH_PRESENCE_BYTES];
        final PatchCodec.Patch patch = new PatchCodec.Patch(List.of());
        store.setNamespace(first);
        assertNull(store.residentOrPersisted(dimension, 4, 0, 0));

        final CorrectionStore writer = new CorrectionStore(tempDir);
        writer.setNamespace(second);
        writer.apply(key, 8L, presence, patch);
        writer.flush();
        store.setNamespace(second);
        assertEquals(8L, store.residentOrPersisted(dimension, 4, 0, 0).storedRevision());

        store.setNamespace(first);
        assertNull(store.residentOrPersisted(dimension, 4, 0, 0));
        assertTrue(store.applyPartial(key, presence, patch));
        final CorrectionTile partial = store.residentOrPersisted(dimension, 4, 0, 0);
        assertNotNull(partial);
        assertFalse(partial.hasCommittedState());
        store.apply(key, 9L, presence, patch);
        assertEquals(9L, store.residentOrPersisted(dimension, 4, 0, 0).storedRevision());
    }

    @Test
    void persistedTileInvalidationExpiresUnloadedRegionMetadata(@TempDir final Path tempDir) {
        final String dimension = "minecraft:overworld";
        final ChunkRegionSlice slice = new ChunkRegionSlice(0, 0, 0, 0, 0, 0);
        final byte[] generated = {1};
        final byte[] evaluated = {1};
        final ChunkPatchCodec.Patch patch = new ChunkPatchCodec.Patch(
            1, 1, 1, generated, evaluated, List.of()
        );
        final CorrectionStore writer = new CorrectionStore(tempDir);
        writer.applyRegionSlice(dimension, 4, slice, patch, 10_000L);
        writer.flush();

        final CorrectionStore invalidator = new CorrectionStore(tempDir);
        invalidator.invalidateCoverage(new CorrectionStore.Key(dimension, 4, 0, 0));

        final CorrectionStore reopened = new CorrectionStore(tempDir);
        assertFalse(reopened.regionSliceFreshAt(dimension, 4, slice, 10_001L, 1_000L));
    }

    @Test
    void singleplayerCorrectionsUseTheCurrentSaveIdentity(@TempDir final Path tempDir) throws IOException {
        final Path saveRoot = tempDir.resolve("saves").resolve("New World");
        Files.createDirectories(saveRoot);
        Files.writeString(saveRoot.resolve("level.dat"), "test save");
        final WorldIdentity world = WorldIdentity.singleplayerSave(saveRoot);
        final CorrectionStore store = new CorrectionStore(tempDir);
        store.onSessionChanged(new SessionGuard.Session(1L, world, DimensionId.OVERWORLD));

        final CorrectionStore.Key key = new CorrectionStore.Key("minecraft:overworld", 0, 3, -2);
        store.apply(
            key, 1L, new byte[Proto.PATCH_PRESENCE_BYTES], new PatchCodec.Patch(List.of()), 12_345L
        );
        store.flush();

        final Path file = tempDir.resolve(world.serverId()).resolve(world.worldId())
            .resolve("minecraft_overworld").resolve("pred").resolve("0").resolve("t.3.-2.cfp");
        assertTrue(Files.isRegularFile(file));

        final CorrectionStore reopened = new CorrectionStore(tempDir);
        reopened.setNamespace(world);
        assertEquals(12_345L, reopened.get(key).validatedAtMillis());
    }

    @Test
    void sessionChangesFlushEachWorldBeforeClearing(@TempDir final Path tempDir) {
        final WorldIdentity first = WorldIdentity.singleplayer("first-world");
        final WorldIdentity second = WorldIdentity.singleplayer("second-world");
        final CorrectionStore store = new CorrectionStore(tempDir);
        final CorrectionStore.Key key = new CorrectionStore.Key("minecraft:overworld", 0, 0, 0);

        store.onSessionChanged(new SessionGuard.Session(1L, first, DimensionId.OVERWORLD));
        store.apply(key, 1L, new byte[Proto.PATCH_PRESENCE_BYTES], new PatchCodec.Patch(List.of()));
        store.onSessionChanged(new SessionGuard.Session(2L, second, DimensionId.OVERWORLD));

        store.apply(key, 2L, new byte[Proto.PATCH_PRESENCE_BYTES], new PatchCodec.Patch(List.of()));
        store.onSessionChanged(SessionGuard.Session.NONE);

        assertTrue(Files.isRegularFile(correctionFile(tempDir, first, 0, 0)));
        assertTrue(Files.isRegularFile(correctionFile(tempDir, second, 0, 0)));
    }

    @Test
    void persistentIdentityMigratesDirectoryBasedCorrections(@TempDir final Path tempDir) throws IOException {
        final Path saveRoot = tempDir.resolve("saves").resolve("New World");
        Files.createDirectories(saveRoot);
        Files.writeString(saveRoot.resolve("level.dat"), "test save");
        final WorldIdentity currentWorld = WorldIdentity.singleplayerSave(saveRoot);
        final WorldIdentity directoryBasedWorld = new WorldIdentity("local", currentWorld.legacyStorageIds().get(0));
        final CorrectionStore.Key key = new CorrectionStore.Key("minecraft:overworld", 0, 3, -2);
        final CorrectionStore oldStore = new CorrectionStore(tempDir.resolve("corrections"));
        oldStore.setNamespace(directoryBasedWorld);
        oldStore.apply(key, 7L, new byte[Proto.PATCH_PRESENCE_BYTES], new PatchCodec.Patch(List.of()));
        oldStore.flush();
        final Path oldRoot = tempDir.resolve("corrections").resolve("local").resolve(directoryBasedWorld.worldId());

        final CorrectionStore currentStore = new CorrectionStore(tempDir.resolve("corrections"));
        currentStore.setNamespace(currentWorld);

        assertEquals(7L, currentStore.get(key).revision());
        assertFalse(Files.exists(oldRoot));
        assertTrue(Files.isRegularFile(correctionFile(tempDir.resolve("corrections"), currentWorld, 3, -2)));
    }

    @Test
    void coarseInvalidationExpiresLoadedChildrenButNotNeighbors(@TempDir final Path tempDir) {
        final CorrectionStore store = new CorrectionStore(tempDir);
        final byte[] presence = new byte[Proto.PATCH_PRESENCE_BYTES];
        final PatchCodec.Patch patch = new PatchCodec.Patch(List.of());
        final CorrectionStore.Key child = new CorrectionStore.Key("minecraft:overworld", 0, 2, 3);
        final CorrectionStore.Key sibling = new CorrectionStore.Key("minecraft:overworld", 0, 3, 3);
        final CorrectionStore.Key neighbor = new CorrectionStore.Key("minecraft:overworld", 0, 4, 3);
        store.apply(child, 1L, presence, patch, 10_000L);
        store.apply(sibling, 1L, presence, patch, 10_000L);
        store.apply(neighbor, 1L, presence, patch, 10_000L);

        assertTrue(store.invalidateCoverage(new CorrectionStore.Key("minecraft:overworld", 1, 1, 1)));

        assertEquals(0L, store.get(child).validatedAtMillis());
        assertEquals(0L, store.get(sibling).validatedAtMillis());
        assertEquals(10_000L, store.get(neighbor).validatedAtMillis());
    }

    @Test
    void coarseInvalidationSurvivesAStoreReloadForUnloadedChildren(@TempDir final Path tempDir) {
        final WorldIdentity world = WorldIdentity.singleplayer("persistent-invalidation");
        final CorrectionStore writer = new CorrectionStore(tempDir);
        writer.setNamespace(world);
        final CorrectionStore.Key child = new CorrectionStore.Key("minecraft:overworld", 0, 2, 3);
        writer.apply(
            child,
            1L,
            new byte[Proto.PATCH_PRESENCE_BYTES],
            new PatchCodec.Patch(List.of()),
            System.currentTimeMillis()
        );
        writer.flush();

        final CorrectionStore invalidator = new CorrectionStore(tempDir);
        invalidator.setNamespace(world);
        assertTrue(invalidator.invalidateCoverage(
            new CorrectionStore.Key("minecraft:overworld", 1, 1, 1)
        ));

        final CorrectionStore reopened = new CorrectionStore(tempDir);
        reopened.setNamespace(world);
        assertEquals(
            0L,
            reopened.get(child).validatedAtMillis(),
            "a persisted invalidation must override an overlapping correction file"
        );
    }

    private static Path correctionFile(
        final Path root,
        final WorldIdentity world,
        final int tileX,
        final int tileZ
    ) {
        return root.resolve(world.serverId()).resolve(world.worldId())
            .resolve("minecraft_overworld").resolve("pred").resolve("0")
            .resolve("t." + tileX + "." + tileZ + ".cfp");
    }

    @Test
    void batchRegionInvalidationPersistsAndTransientInvalidationSurvivesReload(@TempDir final Path tempDir) {
        final WorldIdentity world = WorldIdentity.singleplayer("batch-invalidation");
        final String dimension = "minecraft:overworld";
        final ChunkRegionSlice slice = new ChunkRegionSlice(0, 0, 0, 0, 15, 0);
        final ChunkPatchCodec.Patch patch = new ChunkPatchCodec.Patch(
            16, 1, 16, new byte[ChunkPatchCodec.maskBytes(16)],
            new byte[ChunkPatchCodec.maskBytes(16 * 16 * 16)], List.of()
        );
        final CorrectionStore writer = new CorrectionStore(tempDir);
        writer.setNamespace(world);
        writer.applyRegionSlice(
            dimension, 0, slice, patch, Proto.PATCH_MODE_RESIDUAL, "baseline", 10_000L
        );
        assertTrue(writer.regionSliceFreshAt(
            dimension, 0, slice, 10_500L, 1_000L,
            Proto.PATCH_MODE_RESIDUAL, "baseline"
        ));

        assertTrue(writer.invalidateRegionSlices(dimension, 0, List.of(slice)));
        final CorrectionStore reopened = new CorrectionStore(tempDir);
        reopened.setNamespace(world);
        assertFalse(reopened.regionSliceFreshAt(
            dimension, 0, slice, 10_500L, 1_000L,
            Proto.PATCH_MODE_RESIDUAL, "baseline"
        ));

        // Transient (viewport-leave) invalidation is persisted by the next flush.
        final ChunkRegionSlice other = new ChunkRegionSlice(1, 0, 0, 0, 15, 0);
        reopened.applyRegionSlice(
            dimension, 0, other, patch, Proto.PATCH_MODE_RESIDUAL, "baseline", 20_000L
        );
        reopened.invalidateRegionSliceTransientBatch(dimension, 0, List.of(other));
        reopened.flush();
        final CorrectionStore afterRestart = new CorrectionStore(tempDir);
        afterRestart.setNamespace(world);
        assertFalse(afterRestart.regionSliceFreshAt(
            dimension, 0, other, 20_500L, 1_000L,
            Proto.PATCH_MODE_RESIDUAL, "baseline"
        ), "transient invalidation must survive restart after flush");
    }

    @Test
    void invalidationJournalNeverExceedsCapacityAcrossRepeatedPersistAndRestart(
        @TempDir final Path tempDir
    ) throws IOException {
        final WorldIdentity world = WorldIdentity.singleplayer("journal-capacity");
        final String dimension = "minecraft:overworld";
        final CorrectionStore store = new CorrectionStore(tempDir);
        store.setNamespace(world);
        final CorrectionStore.Key key = new CorrectionStore.Key(dimension, 0, 0, 0);
        store.apply(
            key, 1L, new byte[Proto.PATCH_PRESENCE_BYTES], new PatchCodec.Patch(List.of()), 10_000L
        );
        store.flush();
        store.invalidateCoverages(invalidationKeys(65_536));
        final Path journal = journalFile(tempDir, world);
        assertEquals(65_536, journalHeader(journal)[1]);

        store.invalidateCoverage(new CorrectionStore.Key(dimension, 0, 70_000, 70_000));

        assertTrue(journalHeader(journal)[1] <= 65_536,
            "persisted invalidation count must stay bounded after pruning");
        final CorrectionStore reopened = new CorrectionStore(tempDir);
        reopened.setNamespace(world);
        assertEquals(0L, reopened.get(key).validatedAtMillis(),
            "existing invalidation protection must survive pruning and restart");
    }

    @Test
    void failedInvalidationJournalWriteKeepsDirtyAndRetriesOnFlush(@TempDir final Path tempDir)
        throws IOException {
        final WorldIdentity world = WorldIdentity.singleplayer("journal-retry");
        final String dimension = "minecraft:overworld";
        final CorrectionStore store = new CorrectionStore(tempDir);
        store.setNamespace(world);
        final CorrectionStore.Key key = new CorrectionStore.Key(dimension, 0, 0, 0);
        store.apply(
            key, 1L, new byte[Proto.PATCH_PRESENCE_BYTES], new PatchCodec.Patch(List.of()), 10_000L
        );
        store.flush();
        final Path journal = journalFile(tempDir, world);
        Files.createDirectories(journal);
        Files.writeString(journal.resolve("blocked"), "x");

        store.invalidateCoverage(key);
        assertFalse(Files.isRegularFile(journal));

        Files.delete(journal.resolve("blocked"));
        Files.delete(journal);
        store.flush();

        assertTrue(Files.isRegularFile(journal));
        assertEquals(1, journalHeader(journal)[1]);
        final CorrectionStore reopened = new CorrectionStore(tempDir);
        reopened.setNamespace(world);
        assertEquals(0L, reopened.get(key).validatedAtMillis());
    }

    @Test
    void batchEvictionUpdatesFloorForUnrelatedValidation(@TempDir final Path tempDir)
        throws IOException {
        final WorldIdentity world = WorldIdentity.singleplayer("journal-floor");
        final String dimension = "minecraft:overworld";
        final CorrectionStore store = new CorrectionStore(tempDir);
        store.setNamespace(world);
        final CorrectionStore.Key farKey = new CorrectionStore.Key(dimension, 0, 500, 500);
        store.apply(
            farKey, 1L, new byte[Proto.PATCH_PRESENCE_BYTES], new PatchCodec.Patch(List.of()), 10_000L
        );
        store.flush();

        store.invalidateCoverages(invalidationKeys(65_536));
        store.invalidateCoverage(new CorrectionStore.Key(dimension, 0, 70_000, 70_000));

        final long[] header = journalHeader(journalFile(tempDir, world));
        assertTrue(header[0] > 0L, "batch eviction must persist a conservative floor");
        assertTrue(header[1] <= 65_536);
        final CorrectionStore reopened = new CorrectionStore(tempDir);
        reopened.setNamespace(world);
        assertEquals(0L, reopened.get(farKey).validatedAtMillis(),
            "floor protection must invalidate old validations outside evicted entries");
    }

    private static java.util.List<CorrectionStore.Key> invalidationKeys(final int count) {
        final java.util.List<CorrectionStore.Key> keys = new java.util.ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            keys.add(new CorrectionStore.Key(
                "minecraft:overworld", 0, index % 256, index / 256
            ));
        }
        return keys;
    }

    private static Path journalFile(final Path root, final WorldIdentity world) {
        return root.resolve(world.serverId()).resolve(world.worldId())
            .resolve("correction-invalidations.cfi");
    }

    /** Returns {floorMillis, entryCount} from the v2 journal header. */
    private static long[] journalHeader(final Path journal) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(journal)))) {
            assertEquals(0x43464956, in.readInt());
            assertEquals(2, in.readUnsignedByte());
            final long floor = in.readLong();
            final int count = in.readInt();
            return new long[] {floor, count};
        }
    }
}
