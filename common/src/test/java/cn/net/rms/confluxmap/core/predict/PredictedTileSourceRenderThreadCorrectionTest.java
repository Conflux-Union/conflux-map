package cn.net.rms.confluxmap.core.predict;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.net.PatchCodec;
import cn.net.rms.confluxmap.core.net.Proto;
import cn.net.rms.confluxmap.core.pyramid.PredictedTileSource;
import cn.net.rms.confluxmap.core.pyramid.RealCoverageMask;
import cn.net.rms.confluxmap.core.pyramid.TileNode;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.TileService;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import cn.net.rms.confluxmap.nativepredict.PredictorVersion;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Issue #229: the scheduler's cheap probe ({@link PredictedTileSource#cheapFor}) and the
 * render-thread {@code requestTile} path must never probe the filesystem, decode a persisted
 * correction file, or create correction tiles. Unresolved correction keys conservatively
 * decline the cheap channel; the worker composes the tile through the normal disk-capable
 * lookup once a worker slot is released.
 */
class PredictedTileSourceRenderThreadCorrectionTest {
    private static final DimensionId DIM = DimensionId.OVERWORLD;
    private static final WorldIdentity WORLD =
        WorldIdentity.singleplayer("render-thread-correction-test");
    private static final int LOD = 4;
    private static final int TILE_COUNT = 32;
    private static final int CORRECTED_BIOME = 4;
    private static final int CORRECTED_SURFACE_Y = 80;
    private static final int FLAT_BIOME = 11;
    private static final int FLAT_SURFACE_Y = 63;

    @Test
    void requestTileOnBlockedWorkerDoesNotProbeDiskForEmptyCorrectionDirectory(
        @TempDir final Path tempDir
    ) throws InterruptedException {
        final AtomicInteger probes = new AtomicInteger();
        final CorrectionStore store = probeStore(tempDir, probes);
        try (ServiceHarness harness = new ServiceHarness(store)) {
            harness.blockWorker();
            try {
                for (final TileKey key : tileKeys()) {
                    harness.service.requestTile(key);
                }
                assertEquals(0, probes.get(), "the render thread must not probe correction files");
                for (final TileKey key : tileKeys()) {
                    assertNull(
                        store.loadedCoverage(WORLD, DIM, LOD, key.tileX(), key.tileZ()),
                        "the render thread must not create correction tiles"
                    );
                }
            } finally {
                harness.releaseWorker();
            }
            harness.awaitIdle();

            assertTrue(
                probes.get() > 0,
                "the released worker must run the deferred correction probes"
            );
            for (final TileKey key : tileKeys()) {
                assertNull(
                    store.loadedCoverage(WORLD, DIM, LOD, key.tileX(), key.tileZ()),
                    "an empty correction lookup must not allocate a tile on the worker either"
                );
            }
            assertEquals(
                FLAT_BIOME, harness.service.predictedBiomeAt(DIM, LOD, 0, 0).orElse(-1),
                "the released tiles must compose with the flat baseline"
            );
            assertEquals(
                FLAT_SURFACE_Y, harness.service.predictedSurfaceYAt(DIM, LOD, 0, 0).orElse(-1),
                "the released tiles must publish their baseline surface metadata"
            );
        }
    }

    @Test
    void requestTileOnBlockedWorkerDoesNotProbeOrLoadPersistedCorrectionsUntilReleased(
        @TempDir final Path tempDir
    ) throws InterruptedException {
        writePersistedCorrection(tempDir);
        final AtomicInteger probes = new AtomicInteger();
        final CorrectionStore store = probeStore(tempDir, probes);
        final TileKey correctedKey = tileKey(0);
        try (ServiceHarness harness = new ServiceHarness(store)) {
            harness.blockWorker();
            try {
                for (final TileKey key : tileKeys()) {
                    harness.service.requestTile(key);
                }
                assertEquals(0, probes.get(), "the render thread must not probe correction files");
                for (final TileKey key : tileKeys()) {
                    assertNull(
                        store.loadedCoverage(WORLD, DIM, LOD, key.tileX(), key.tileZ()),
                        "the render thread must not load a persisted correction tile"
                    );
                }
                assertFalse(
                    store.lookupResident(DIM, LOD, correctedKey.tileX(), correctedKey.tileZ())
                        .known(),
                    "the persisted correction must still be unresolved in memory"
                );
            } finally {
                harness.releaseWorker();
            }
            harness.awaitIdle();

            assertTrue(probes.get() > 0, "the released worker must probe the persisted file");
            assertNotNull(
                store.loadedCoverage(WORLD, DIM, LOD, 0, 0),
                "the worker must load the persisted correction tile into memory"
            );
            assertEquals(
                CORRECTED_BIOME,
                harness.service.predictedBiomeAt(DIM, LOD, 0, 0).orElse(-1),
                "the composed tile must carry the persisted correction biome"
            );
            assertEquals(
                CORRECTED_SURFACE_Y,
                harness.service.predictedSurfaceYAt(DIM, LOD, 0, 0).orElse(-1),
                "the composed tile must carry the persisted correction surface"
            );
            assertTrue(
                harness.service.compositionCurrent(correctedKey),
                "the corrected tile must settle as the current composition"
            );
        }
    }

    @Test
    void cheapForUsesOnlyInMemoryCorrectionStateAndNeverTouchesDisk(
        @TempDir final Path tempDir
    ) throws InterruptedException {
        writePersistedCorrection(tempDir);
        final AtomicInteger probes = new AtomicInteger();
        final CorrectionStore store = probeStore(tempDir, probes);
        try (SourceHarness harness = new SourceHarness(store)) {
            for (final TileKey key : tileKeys()) {
                final TileNode<TileKey> node = new TileNode<>(key);
                assertFalse(
                    harness.source.cheapFor(node),
                    "an unresolved correction key must conservatively decline the cheap channel"
                );
            }
            assertEquals(0, probes.get(), "cheapFor must not probe correction files");
            for (final TileKey key : tileKeys()) {
                assertNull(
                    store.loadedCoverage(WORLD, DIM, LOD, key.tileX(), key.tileZ()),
                    "cheapFor must not load a persisted correction tile"
                );
            }

            // The normal compose path (worker-thread side) still loads the persisted correction
            // and applies it; a subsequent cheap probe then sees the resident state in memory.
            final TileNode<TileKey> corrected = new TileNode<>(tileKey(0));
            final TileUpdate composed = harness.source.compose(corrected);
            assertNotNull(composed, "the worker-side compose must load and apply the correction");
            assertTrue(probes.get() > 0, "the worker-side compose must probe the persisted file");
            assertNotNull(
                store.loadedCoverage(WORLD, DIM, LOD, 0, 0),
                "the worker-side compose must load the persisted tile"
            );
            final PredictedTileSource.TileMetadata metadata =
                harness.source.metadata(corrected.key);
            assertNotNull(metadata, "the composition must publish its metadata slot");
            assertEquals(
                CORRECTED_BIOME,
                Byte.toUnsignedInt(metadata.biomes()[0]),
                "the composed metadata must carry the persisted correction biome"
            );
            assertEquals(
                CORRECTED_SURFACE_Y, metadata.surfaceYAt(0),
                "the composed metadata must carry the persisted correction surface"
            );
            assertTrue(
                harness.source.cheapFor(corrected),
                "a resident correction plus cached planes must remain cheap to recolor"
            );
        }
    }

    @Test
    void cheapForOnEmptyCorrectionDirectoryNeverProbesOrCreatesTiles(
        @TempDir final Path tempDir
    ) throws InterruptedException {
        final AtomicInteger probes = new AtomicInteger();
        final CorrectionStore store = probeStore(tempDir, probes);
        try (SourceHarness harness = new SourceHarness(store)) {
            for (final TileKey key : tileKeys()) {
                final TileNode<TileKey> node = new TileNode<>(key);
                assertFalse(
                    harness.source.cheapFor(node),
                    "an unresolved empty-directory key must conservatively decline"
                );
            }
            assertEquals(0, probes.get(), "cheapFor must not probe correction files");
            for (final TileKey key : tileKeys()) {
                assertNull(
                    store.loadedCoverage(WORLD, DIM, LOD, key.tileX(), key.tileZ()),
                    "cheapFor must not create correction tiles"
                );
            }

            // The worker path resolves the empty directory to a known miss, records the cached
            // tile, and the cheap channel then answers from memory alone.
            final TileNode<TileKey> node = new TileNode<>(tileKey(0));
            assertNotNull(harness.source.compose(node));
            assertEquals(
                CorrectionStore.MemoryState.KNOWN_MISSING,
                store.lookupResident(DIM, LOD, 0, 0).state(),
                "the worker's empty-directory lookup must leave a confirmed in-memory miss"
            );
            assertTrue(
                harness.source.cheapFor(node),
                "a known-miss correction plus cached planes must remain cheap to recolor"
            );
            assertNull(
                store.loadedCoverage(WORLD, DIM, LOD, 0, 0),
                "a known miss must not allocate a correction tile"
            );
        }
    }

    @Test
    void lookupAndCheapForDoNotBlockBehindAStalledWorkerDiskProbe(@TempDir final Path tempDir)
        throws Exception {
        final CountDownLatch probeEntered = new CountDownLatch(1);
        final CountDownLatch releaseProbe = new CountDownLatch(1);
        final CorrectionStore store = new CorrectionStore(
            tempDir,
            path -> {
                probeEntered.countDown();
                try {
                    releaseProbe.await(10, TimeUnit.SECONDS);
                } catch (final InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                return Files.isRegularFile(path);
            },
            System::nanoTime
        );
        store.setNamespace(WORLD);
        final ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            final Future<CorrectionTile> workerLoad = pool.submit(
                () -> store.residentOrPersisted(DIM, LOD, 0, 0)
            );
            assertTrue(
                probeEntered.await(2, TimeUnit.SECONDS),
                "the worker must reach the stalled disk probe"
            );
            final TileNode<TileKey> node = new TileNode<>(tileKey(0));
            try (SourceHarness harness = new SourceHarness(store)) {
                final Future<CorrectionStore.MemoryLookup> lookup = pool.submit(
                    () -> store.lookupResident(DIM, LOD, 0, 0)
                );
                final CorrectionStore.MemoryLookup memory = lookup.get(2, TimeUnit.SECONDS);
                assertEquals(
                    CorrectionStore.MemoryState.UNKNOWN, memory.state(),
                    "an unresolved key must answer UNKNOWN without waiting on disk I/O"
                );
                final Future<Boolean> cheap = pool.submit(
                    () -> harness.source.cheapFor(node)
                );
                assertFalse(
                    cheap.get(2, TimeUnit.SECONDS),
                    "cheapFor must answer from memory without waiting on stalled disk I/O"
                );
            } finally {
                releaseProbe.countDown();
            }
            assertNull(
                workerLoad.get(2, TimeUnit.SECONDS),
                "the released probe resolves the empty directory as a miss"
            );
        } finally {
            releaseProbe.countDown();
            pool.shutdownNow();
        }
    }

    private static CorrectionStore probeStore(
        final Path tempDir, final AtomicInteger probes
    ) {
        final CorrectionStore store = new CorrectionStore(
            tempDir,
            path -> {
                probes.incrementAndGet();
                return Files.isRegularFile(path);
            },
            System::nanoTime
        );
        store.setNamespace(WORLD);
        return store;
    }

    private static void writePersistedCorrection(final Path tempDir) {
        final CorrectionStore writer = new CorrectionStore(tempDir);
        writer.setNamespace(WORLD);
        final PatchCodec.Sample sample = new PatchCodec.Sample(
            0, CORRECTED_BIOME, CORRECTED_SURFACE_Y,
            SurfaceKind.LAND.ordinal(), Proto.MAP_COLOR_NONE, 0
        );
        assertTrue(writer.apply(
            new CorrectionStore.Key(DIM.toString(), LOD, 0, 0),
            1L,
            new byte[Proto.PATCH_PRESENCE_BYTES],
            new PatchCodec.Patch(List.of(sample)),
            Proto.PATCH_MODE_RESIDUAL,
            PredictorVersion.full(),
            System.currentTimeMillis()
        ));
        writer.flush();
    }

    private static PredictionState flatState() {
        final PredictionState state = new PredictionState();
        state.setPresets(WorldPreset.FLAT, WorldPreset.DEFAULT);
        state.setFlatBaseline(
            new FlatBaseline(FLAT_BIOME, FLAT_SURFACE_Y, SurfaceKind.LAND.ordinal(), 11, 0)
        );
        return state;
    }

    private static TileKey tileKey(final int tileX) {
        return new TileKey(WORLD, DIM, "surface!pred", LOD, tileX, 0);
    }

    private static List<TileKey> tileKeys() {
        final List<TileKey> keys = new ArrayList<>(TILE_COUNT);
        for (int tileX = 0; tileX < TILE_COUNT; tileX++) {
            keys.add(tileKey(tileX));
        }
        return keys;
    }

    /** Facade harness on a single tile worker this test can pin behind a latch. */
    private static final class ServiceHarness implements AutoCloseable {
        final SessionGuard sessionGuard = new SessionGuard();
        final MapExecutors executors = new MapExecutors(1);
        final TileService uploads;
        final PredictionTileService service;
        final CountDownLatch workerBusy = new CountDownLatch(1);
        final CountDownLatch workerRelease = new CountDownLatch(1);

        ServiceHarness(final CorrectionStore store) {
            uploads = new TileService(
                new MapWorldService(), executors, new ConfluxConfig(), new DaylightModel()
            );
            service = new PredictionTileService(
                sessionGuard, flatState(), executors, uploads
            );
            service.bindCorrectionStore(store);
            sessionGuard.begin(WORLD, DIM);
        }

        void blockWorker() throws InterruptedException {
            executors.tiles().execute(() -> {
                workerBusy.countDown();
                try {
                    workerRelease.await();
                } catch (final InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(workerBusy.await(2, TimeUnit.SECONDS), "the tile worker never started");
        }

        void releaseWorker() {
            workerRelease.countDown();
        }

        void awaitIdle() throws InterruptedException {
            final long deadline = System.currentTimeMillis() + 10_000L;
            while (!service.isIdleForTest() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            assertTrue(service.isIdleForTest(), "prediction tiles never drained their queue");
        }

        @Override
        public void close() {
            workerRelease.countDown();
            executors.shutdown(2000L);
        }
    }

    /** Direct source harness for the cheap-channel probe assertions. */
    private static final class SourceHarness implements AutoCloseable {
        final SessionGuard sessionGuard = new SessionGuard();
        final MapExecutors executors = new MapExecutors(1);
        final PredictedTileSource source;

        SourceHarness(final CorrectionStore store) {
            source = new PredictedTileSource(
                sessionGuard, flatState(), executors, System::currentTimeMillis,
                new RealCoverageMask(() -> null),
                new PredictedTileSource.Host() {
                    @Override
                    public void markDirty(final TileKey key) {
                    }

                    @Override
                    public void markBiomeDirtyIfRequested(final TileKey key) {
                    }

                    @Override
                    public long reloadGeneration() {
                        return 0L;
                    }

                    @Override
                    public void compositionStarted(final TileKey key) {
                    }

                    @Override
                    public void compositionSettled(
                        final TileKey key,
                        final PredictedTileSource.Composition composition,
                        final long composeNanos
                    ) {
                    }
                },
                () -> null,
                () -> null
            );
            source.bindCorrectionStore(store);
            source.bindDaylightModel(new DaylightModel());
            sessionGuard.begin(WORLD, DIM);
        }

        @Override
        public void close() {
            executors.shutdown(2000L);
        }
    }
}
