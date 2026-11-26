package cn.net.rms.confluxmap.core.predict;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.TileService;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import cn.net.rms.confluxmap.core.util.ChunkViewport;
import cn.net.rms.confluxmap.nativepredict.McVersions;
import cn.net.rms.confluxmap.nativepredict.NativeLib;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * A zoom round trip must not re-pay the sampler: after a LOD-1 viewport composes, the
 * player crossing chunks (live-coverage refreshes), a LOD-2 pass over the same world rect,
 * and the return to LOD-1 must all rebuild every tile from cached planes, so the injected
 * sampler records zero entries across the whole marked phase. The LOD-2 pass pushes the
 * sample-plane cache up against the test's own budget - exactly the pressure the trip has
 * to survive.
 */
class PredictionZoomRoundTripTest {
    private static final DimensionId DIM = DimensionId.OVERWORLD;
    private static final WorldIdentity WORLD = WorldIdentity.singleplayer("prediction-zoom-round-trip-test");
    private static final String PREDICTED_LAYER = "surface!pred";

    /**
     * LOD-1 viewport side; the LOD-2 pass covers the same world rect (an LOD-2 tile spans
     * twice an LOD-1 tile per side). 64 LOD-1 + 16 LOD-2 tiles make an 80-entry working
     * set; the test sizes its budget to exactly that, so the LOD-2 pass fills the sample
     * cache to its ceiling without evicting the LOD-1 planes the return trip rebuilds from.
     */
    private static final int LOD1_TILES = 8;
    private static final int LOD2_TILES = 4;

    @Test
    void zoomRoundTripMustNotResample() throws InterruptedException {
        Assumptions.assumeTrue(NativeLib.initForTests(), "native prediction library unavailable on this platform");
        final SessionGuard sessionGuard = new SessionGuard();
        sessionGuard.begin(WORLD, DIM);
        final MapExecutors executors = new MapExecutors(8);
        final TileService uploads = new TileService(
            new MapWorldService(), executors, new ConfluxConfig(), new DaylightModel()
        );
        final PredictionState state = new PredictionState();
        state.setPresets(WorldPreset.DEFAULT, WorldPreset.DEFAULT);
        state.setSeed(146008555L, McVersions.toCubiomes("1.17").orElseThrow());
        final PredictionTileService predictionTiles = new PredictionTileService(sessionGuard, state, executors, uploads);
        // The trip's own budget: 80 entries = the LOD-1 working set (64) plus the LOD-2
        // pass (16), 21,236,480 B sample worst case - near the working set, not a tier
        // ceiling, replacing the 64-entry construction default.
        predictionTiles.setCacheLimit(LOD1_TILES * LOD1_TILES + LOD2_TILES * LOD2_TILES);
        final RecordingWaveSampler sampler = new RecordingWaveSampler();
        predictionTiles.waveSamplerFactoryForTest = (mcVersion, seed, nativeDim, flags) -> sampler;

        try {
            openLod1Viewport(predictionTiles, uploads);
            final long mark = sampler.recordedCalls();

            // Player crossing chunks: coverage refreshes must rebuild from planes, never sample.
            for (int step = 0; step < 3; step++) {
                uploads.setLocalAuthorityViewport(new ChunkViewport(step, step + 1, step, step + 1));
                predictionTiles.refreshLiveCoverage();
                awaitQuiescent(predictionTiles, uploads);
            }

            // Zoom out one LOD and back: the LOD-2 pass must not cost the LOD-1 planes.
            predictionTiles.setViewport(DIM, 2, 0, LOD2_TILES - 1, 0, LOD2_TILES - 1);
            awaitQuiescent(predictionTiles, uploads);
            openLod1Viewport(predictionTiles, uploads);

            final long resampled = sampler.sampledSince(mark);
            assertEquals(0L, resampled, "a zoom round trip must not resample");
        } finally {
            executors.shutdown(2000L);
        }
    }

    /** Opens the LOD-1 viewport and requests every tile the way the fullscreen map does per frame. */
    private static void openLod1Viewport(final PredictionTileService service, final TileService uploads)
            throws InterruptedException {
        service.setViewport(DIM, 1, 0, LOD1_TILES - 1, 0, LOD1_TILES - 1);
        for (int tileZ = 0; tileZ < LOD1_TILES; tileZ++) {
            for (int tileX = 0; tileX < LOD1_TILES; tileX++) {
                service.requestTile(new TileKey(WORLD, DIM, PREDICTED_LAYER, 1, tileX, tileZ));
            }
        }
        awaitQuiescent(service, uploads);
    }

    /**
     * Quiescence under upload-queue backpressure: past 64 queued updates the oldest is
     * evicted and its predicted tile re-requested, so a wait that never drains never settles.
     */
    private static void awaitQuiescent(final PredictionTileService service, final TileService uploads)
            throws InterruptedException {
        final long deadline = System.currentTimeMillis() + 30_000L;
        List<TileUpdate> drained = uploads.drainUploads(4096);
        while ((!service.isIdleForTest() || !drained.isEmpty()) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
            drained = uploads.drainUploads(4096);
        }
        assertTrue(service.isIdleForTest(), "prediction tile service never drained its queue in time");
    }
}
