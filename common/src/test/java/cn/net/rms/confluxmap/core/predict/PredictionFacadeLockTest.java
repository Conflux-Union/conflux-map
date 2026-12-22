package cn.net.rms.confluxmap.core.predict;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.net.PatchCodec;
import cn.net.rms.confluxmap.core.net.Proto;
import cn.net.rms.confluxmap.core.pyramid.AdmissionPolicy;
import cn.net.rms.confluxmap.core.pyramid.TileNode;
import cn.net.rms.confluxmap.core.pyramid.TilePyramid;
import cn.net.rms.confluxmap.core.pyramid.TileSource;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.TileService;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import cn.net.rms.confluxmap.nativepredict.PredictorVersion;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link PredictionTileService} must not call the pyramid's {@code markStale} while holding
 * its own monitor: markStale dispatches work and runs the scheduler's {@code cheapFor} probe
 * on the source, which {@code setViewMode} keeps outside the monitor. The observation is the
 * real lock state, not source text: a wrapped tile source records
 * {@code Thread.holdsLock(facade)} when the scheduler consults it on the calling thread. A
 * single worker plus a sentinel task makes the first composition's tail (commit and slot
 * release) a happens-before barrier, so the rework dispatch under test is deterministic.
 */
class PredictionFacadeLockTest {
    private static final DimensionId DIM = DimensionId.OVERWORLD;
    private static final WorldIdentity WORLD = WorldIdentity.singleplayer("prediction-facade-lock-test");

    /**
     * Tile source that turns the scheduler's {@code cheapFor} probe into a lock observation.
     * Compositions block on a latch so the test controls exactly when the node settles idle.
     */
    private static final class ObservingSource implements TileSource<TileKey> {
        private final PredictionTileService facade;
        private final CountDownLatch composeStarted = new CountDownLatch(1);
        private final CountDownLatch releaseCompose = new CountDownLatch(1);
        private final List<Boolean> cheapProbeHeldFacade = new ArrayList<>();

        ObservingSource(final PredictionTileService facade) {
            this.facade = facade;
        }

        @Override
        public boolean serves(final TileKey key) {
            return true;
        }

        @Override
        public boolean isCurrent(final TileNode<TileKey> node) {
            return false;
        }

        @Override
        public TileUpdate compose(final TileNode<TileKey> node) {
            composeStarted.countDown();
            try {
                releaseCompose.await(2, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            // Abandoned compose: the node settles idle with no upload and no I4 requeue.
            return null;
        }

        @Override
        public boolean cheapFor(final TileNode<TileKey> node) {
            cheapProbeHeldFacade.add(Thread.holdsLock(facade));
            return false;
        }

        @Override
        public AdmissionPolicy<TileKey> admission() {
            return new AdmissionPolicy<TileKey>() {
                @Override
                public int tier(final TileNode<TileKey> node) {
                    return 0;
                }

                @Override
                public int compare(final TileNode<TileKey> a, final TileNode<TileKey> b) {
                    return 0;
                }
            };
        }
    }

    private record Harness(
        PredictionTileService service,
        TileService uploads,
        MapExecutors executors,
        SessionGuard.Session session,
        ObservingSource source
    ) {
    }

    private static Harness newHarness(final Path tempDir) throws Exception {
        final SessionGuard sessionGuard = new SessionGuard();
        final SessionGuard.Session session = sessionGuard.begin(WORLD, DIM);
        final MapWorldService worlds = new MapWorldService();
        worlds.switchSession(session);
        // One worker: queue FIFO makes a sentinel task a deterministic compose-tail barrier.
        final MapExecutors executors = new MapExecutors(1);
        final TileService uploads = new TileService(
            worlds, executors, new ConfluxConfig(), new DaylightModel()
        );
        final PredictionState state = new PredictionState();
        state.setPresets(WorldPreset.FLAT, WorldPreset.DEFAULT);
        state.setFlatBaseline(new FlatBaseline(1, 63, SurfaceKind.LAND.ordinal(), 11, 0));
        final PredictionTileService service = new PredictionTileService(
            sessionGuard, state, executors, uploads
        );
        service.bindCorrectionStore(new CorrectionStore(tempDir));
        final ObservingSource source = new ObservingSource(service);
        pyramidOf(service).attachSource(source);
        return new Harness(service, uploads, executors, session, source);
    }

    private static TilePyramid pyramidOf(final PredictionTileService service) throws Exception {
        final Field field = PredictionTileService.class.getDeclaredField("pyramid");
        field.setAccessible(true);
        return (TilePyramid) field.get(service);
    }

    /**
     * Runs a sentinel task on the single worker: the queue is FIFO, so it cannot start
     * before the composition task ahead of it has fully finished - commit, slot release,
     * and scheduler finish included. After it runs, the node is idle with nothing composing.
     */
    private static void awaitComposeSettled(final MapExecutors executors) throws InterruptedException {
        final CountDownLatch settled = new CountDownLatch(1);
        executors.tiles().execute(settled::countDown);
        assertTrue(settled.await(2, TimeUnit.SECONDS), "compose tail never drained");
    }

    @Test
    void realCoverageChangeMarksStaleOutsideTheFacadeMonitor(@TempDir final Path tempDir) throws Exception {
        final Harness harness = newHarness(tempDir);
        final TileKey key = new TileKey(WORLD, DIM, "surface!pred", 0, 0, 0);
        try {
            harness.service().setViewport(DIM, 0, 0, 0, 0, 0);
            harness.service().requestTile(key);
            // First dispatch: the cheap probe runs outside the facade monitor (facade.requestTile
            // calls the pyramid outside its own monitor), the composition blocks on the worker,
            // and after the sentinel barrier the node is idle, demanded, and stale-eligible.
            assertTrue(harness.source().composeStarted.await(2, TimeUnit.SECONDS),
                "the first dispatch never started composing");
            harness.source().releaseCompose.countDown();
            awaitComposeSettled(harness.executors());
            assertEquals(1, harness.source().cheapProbeHeldFacade.size(),
                "the first dispatch must have run exactly one cheap probe");

            // The coverage event fires on this thread; its rework dispatch must be observable
            // with the facade monitor released.
            harness.uploads().markChunksStored(
                harness.session().token(), DIM, MapLayer.SURFACE,
                List.of(new TileService.RegionUnit(0, 0))
            );

            assertEquals(2, harness.source().cheapProbeHeldFacade.size(),
                "the coverage event must dispatch the idle demanded node's rework");
            assertFalse(harness.source().cheapProbeHeldFacade.get(1),
                "markStale from a real-coverage change must not run under the facade monitor");
        } finally {
            harness.executors().shutdown(2000L);
        }
    }

    @Test
    void refreshLiveCoverageMarksStaleOutsideTheFacadeMonitor(@TempDir final Path tempDir) throws Exception {
        final Harness harness = newHarness(tempDir);
        final TileKey key = new TileKey(WORLD, DIM, "surface!pred", 0, 0, 0);
        try {
            // Server state first, so refreshLiveCoverage's hasServerState gate lets the tile
            // through; the correction event itself creates the node and blocks composing.
            final PatchCodec.Sample correction = new PatchCodec.Sample(
                0, 4, 80, SurfaceKind.LAND.ordinal(), Proto.MAP_COLOR_NONE, 0
            );
            assertTrue(harness.service().applyCorrection(
                new CorrectionStore.Key(DIM.toString(), 0, 0, 0),
                1L,
                new byte[Proto.PATCH_PRESENCE_BYTES],
                new PatchCodec.Patch(List.of(correction)),
                Proto.PATCH_MODE_RESIDUAL,
                PredictorVersion.full(),
                System.currentTimeMillis()
            ));
            assertTrue(harness.source().composeStarted.await(2, TimeUnit.SECONDS),
                "the correction's rework never started composing");
            harness.source().releaseCompose.countDown();
            awaitComposeSettled(harness.executors());

            harness.service().setViewport(DIM, 0, 0, 0, 0, 0);
            harness.service().requestTile(key);
            awaitComposeSettled(harness.executors());
            final int probesBefore = harness.source().cheapProbeHeldFacade.size();

            harness.service().refreshLiveCoverage();

            assertEquals(probesBefore + 1, harness.source().cheapProbeHeldFacade.size(),
                "the authority move must dispatch the idle demanded node's rework");
            assertFalse(harness.source().cheapProbeHeldFacade.get(probesBefore),
                "markStale from an authority move must not run under the facade monitor");
        } finally {
            harness.executors().shutdown(2000L);
        }
    }
}
