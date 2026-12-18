package cn.net.rms.confluxmap.mc.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.net.ChunkPatchCodec;
import cn.net.rms.confluxmap.core.net.HelloPolicyS2C;
import cn.net.rms.confluxmap.core.net.MapFullSyncManifestS2C;
import cn.net.rms.confluxmap.core.net.MapRegionInvalidateS2C;
import cn.net.rms.confluxmap.core.net.MapRegionPatchS2C;
import cn.net.rms.confluxmap.core.net.MapRegionViewReqC2S;
import cn.net.rms.confluxmap.core.net.MapSyncCapability;
import cn.net.rms.confluxmap.core.net.MapSyncProgress;
import cn.net.rms.confluxmap.core.net.Message;
import cn.net.rms.confluxmap.core.net.Proto;
import cn.net.rms.confluxmap.core.predict.CorrectionStore;
import cn.net.rms.confluxmap.core.predict.PredictionState;
import cn.net.rms.confluxmap.core.predict.PredictionTileService;
import cn.net.rms.confluxmap.core.predict.WorldPreset;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.TileService;
import cn.net.rms.confluxmap.core.util.ChunkRegionSlice;
import cn.net.rms.confluxmap.core.util.ChunkViewport;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MapSyncRegionRegressionTest {
    private static final DimensionId DIM = DimensionId.OVERWORLD;
    private static final String WORLD_ID = "region-regression";

    @Test
    void lodOneInvalidationAlsoInvalidatesCachedLodZeroSlice(@TempDir final Path tempDir) {
        final long[] now = {1_000L};
        try (Fixture fixture = fixture(tempDir, 8, now)) {
            final ChunkRegionSlice cached = new ChunkRegionSlice(0, 0, 0, 0, 13, 0);
            cacheSlice(fixture, 0, cached, now[0]);

            fixture.client.onRegionInvalidation(new MapRegionInvalidateS2C(
                0, 1, List.of(new MapRegionInvalidateS2C.Region(0, 0))
            ));

            final ChunkViewport viewport = new ChunkViewport(0, 14, 0, 0);
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, viewport);
            now[0] += 150L;
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, viewport);

            final MapRegionViewReqC2S request = onlyRegionRequest(fixture.sent);
            assertEquals(
                new ChunkRegionSlice(0, 0, 0, 0, 14, 0),
                request.regions().get(0).slice(),
                "a LOD-1 region invalidation must stale cached LOD-0 chunks"
            );
        }
    }

    @Test
    void viewportAndFullSyncShareSingleSendIntervalWithoutBurstingSameTick(@TempDir final Path tempDir) {
        final long[] now = {1_000L};
        try (Fixture fixture = fixture(tempDir, 1, now, 300)) {
            final ChunkViewport viewport = new ChunkViewport(0, 15, 0, 0);
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, viewport);
            now[0] += 150L;
            // Enqueue full-sync regions for a different region (5,0) right before the viewport becomes stable.
            fixture.client.onFullSyncManifest(new MapFullSyncManifestS2C(
                1, 0, 0, 0, 1, false,
                List.of(new MapFullSyncManifestS2C.RegionCoord(5, 0), new MapFullSyncManifestS2C.RegionCoord(6, 0))
            ));
            // Manifest immediately sent 1 full-sync request at now=1150.
            assertEquals(1, regionRequests(fixture.sent).size());

            // Calling reportViewport at the SAME timestamp must respect the shared send interval (no 2nd packet!).
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, viewport);
            assertEquals(1, regionRequests(fixture.sent).size(),
                "viewport and full-sync must share one send clock and never emit two requests in the same tick");

            // After the shared interval elapses, viewport gets priority over full-sync for the next slot.
            now[0] += 350L;
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, viewport);
            final List<MapRegionViewReqC2S> sent = regionRequests(fixture.sent);
            assertEquals(2, sent.size(), "exactly one request should be sent after the shared interval");
            assertEquals(0, sent.get(1).regions().get(0).regionX(),
                "viewport request should take priority over background full-sync when both are ready");
        }
    }

    @Test
    void viewportReentryRefetchesTheWholeRegionInsteadOfReusingStaleFreshCache(
        @TempDir final Path tempDir
    ) {
        final long[] now = {1_000L};
        try (Fixture fixture = fixture(tempDir, 8, now)) {
            final ChunkRegionSlice cached = new ChunkRegionSlice(0, 0, 0, 0, 13, 0);
            cacheSlice(fixture, 0, cached, now[0]);
            final ChunkViewport first = new ChunkViewport(0, 13, 0, 0);
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, first);
            now[0] += 150L;
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, first);
            assertTrue(regionRequests(fixture.sent).isEmpty(), "fresh cached slice needs no request");

            final ChunkViewport away = new ChunkViewport(16, 16, 0, 0);
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, away);
            now[0] += 150L;
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, away);
            fixture.sent.clear();

            final ChunkViewport back = new ChunkViewport(0, 14, 0, 0);
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, back);
            now[0] += 150L;
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, back);

            final MapRegionViewReqC2S request = onlyRegionRequest(fixture.sent);
            assertEquals(
                new ChunkRegionSlice(0, 0, 0, 0, 14, 0),
                request.regions().get(0).slice(),
                "re-entering after leaving the subscription must not crop against unchecked cache"
            );
        }
    }

    @Test
    void concurrentFullSyncFreshnessSettlesViewportProgress(@TempDir final Path tempDir) {
        final long[] now = {1_000L};
        try (Fixture fixture = fixture(tempDir, 1, now)) {
            final ChunkViewport viewport = new ChunkViewport(0, 16, 0, 0);
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, viewport);
            now[0] += 150L;
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, viewport);
            final MapRegionViewReqC2S firstRequest = onlyRegionRequest(fixture.sent);
            final boolean firstRequestedRegionZero = firstRequest.regions().stream()
                .anyMatch(region -> region.regionX() == 0 && region.regionZ() == 0);
            final int otherRegionX = firstRequestedRegionZero ? 1 : 0;

            fixture.sent.clear();
            now[0] += 60L;
            fixture.client.onFullSyncManifest(new MapFullSyncManifestS2C(
                1, 0, 0, 0, 1, false,
                List.of(new MapFullSyncManifestS2C.RegionCoord(otherRegionX, 0))
            ));
            final MapRegionViewReqC2S fullSyncRequest = onlyRegionRequest(fixture.sent);
            final MapRegionViewReqC2S.RegionReq fullRegion = fullSyncRequest.regions().get(0);
            final ChunkPatchCodec.Patch fullPatch = patch(16, 16, 16);
            final long revision = ChunkPatchCodec.regionRevision(
                fullSyncRequest.lod(), fullRegion.slice(), fullPatch,
                fixture.companion.mapSyncCorrectionProfile()
            );
            fixture.client.onRegionPatch(new MapRegionPatchS2C(
                fullSyncRequest.reqId(), fullSyncRequest.dimIndex(), fullSyncRequest.lod(),
                fullRegion.regionX(), fullRegion.regionZ(),
                fullRegion.minLocalChunkX(), fullRegion.minLocalChunkZ(),
                fullRegion.maxLocalChunkX(), fullRegion.maxLocalChunkZ(),
                Proto.PATCH_MODE_ABSOLUTE, revision, ChunkPatchCodec.encode(fullPatch)
            ), 20);

            now[0] += 100L;
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, viewport);
            final MapSyncProgress.Snapshot afterFresh = fixture.client.status();
            assertEquals(MapSyncProgress.State.SYNCING, afterFresh.state());
            assertEquals(1, afterFresh.completedTiles());
            assertEquals(2, afterFresh.totalTiles());

            respondUnavailable(fixture.client, firstRequest, 10);
            assertEquals(
                MapSyncProgress.State.COMPLETED, fixture.client.status().state(),
                "freshness from concurrent full sync must settle its viewport batch page"
            );
        }
    }

    @Test
    void staleFullSyncResponseAfterInvalidationIsDiscardedAndRetried(
        @TempDir final Path tempDir
    ) {
        final long[] now = {1_000L};
        try (Fixture fixture = fixture(tempDir, 8, now)) {
            fixture.client.onFullSyncManifest(new MapFullSyncManifestS2C(
                1, 0, 0, 0, 1, false,
                List.of(new MapFullSyncManifestS2C.RegionCoord(0, 0))
            ));
            final MapRegionViewReqC2S request = onlyRegionRequest(fixture.sent);
            final ChunkRegionSlice slice = request.regions().get(0).slice();

            fixture.client.onRegionInvalidation(new MapRegionInvalidateS2C(
                0, 0, List.of(new MapRegionInvalidateS2C.Region(0, 0))
            ));
            final ChunkPatchCodec.Patch stalePatch = patch(16, 16, 16);
            final long revision = ChunkPatchCodec.regionRevision(
                request.lod(), slice, stalePatch,
                fixture.companion.mapSyncCorrectionProfile()
            );
            fixture.client.onRegionPatch(new MapRegionPatchS2C(
                request.reqId(), request.dimIndex(), request.lod(),
                slice.regionX(), slice.regionZ(),
                slice.minLocalChunkX(), slice.minLocalChunkZ(),
                slice.maxLocalChunkX(), slice.maxLocalChunkZ(),
                Proto.PATCH_MODE_ABSOLUTE, revision, ChunkPatchCodec.encode(stalePatch)
            ), 20);
            assertFalse(
                fixture.corrections.get(new CorrectionStore.Key(
                    DIM.toString(), 0, 0, 0
                )).hasCommittedState(),
                "a superseded full-sync response must not commit stale corrections"
            );

            fixture.sent.clear();
            now[0] += 100L;
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, new ChunkViewport(0, 0, 0, 0));
            final MapRegionViewReqC2S retry = onlyRegionRequest(fixture.sent);
            assertEquals(slice, retry.regions().get(0).slice());
            assertNotEquals(request.reqId(), retry.reqId());
        }
    }


    @Test
    void crossLodInvalidationSupersedesAnInFlightOrdinaryRegionRequest(@TempDir final Path tempDir) {
        final long[] now = {1_000L};
        try (Fixture fixture = fixture(tempDir, 8, now)) {
            final ChunkViewport viewport = new ChunkViewport(0, 0, 0, 0);
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, viewport);
            now[0] += 150L;
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, viewport);
            final MapRegionViewReqC2S first = onlyRegionRequest(fixture.sent);
            final MapRegionViewReqC2S.RegionReq region = first.regions().get(0);

            fixture.client.onRegionInvalidation(new MapRegionInvalidateS2C(
                0, 1, List.of(new MapRegionInvalidateS2C.Region(0, 0))
            ));
            sendAbsoluteRegionPatch(fixture, first, region);
            assertFalse(fixture.corrections.get(new CorrectionStore.Key(
                DIM.toString(), 0, 0, 0
            )).hasCommittedState(), "cross-LOD invalidation must supersede the in-flight LOD-0 request");

            fixture.sent.clear();
            now[0] += 150L;
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, viewport);
            final MapRegionViewReqC2S retry = onlyRegionRequest(fixture.sent);
            assertNotEquals(first.reqId(), retry.reqId());
        }
    }

    @Test
    void leavingViewportSupersedesLateOrdinaryAndFullSyncResponses(@TempDir final Path tempDir) {
        final long[] now = {1_000L};
        try (Fixture fixture = fixture(tempDir, 8, now)) {
            final ChunkViewport viewport = new ChunkViewport(0, 0, 0, 0);
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, viewport);
            now[0] += 150L;
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, viewport);
            final MapRegionViewReqC2S ordinary = onlyRegionRequest(fixture.sent);
            final MapRegionViewReqC2S.RegionReq ordinaryRegion = ordinary.regions().get(0);

            fixture.client.clearViewport();
            sendAbsoluteRegionPatch(fixture, ordinary, ordinaryRegion);
            assertFalse(fixture.corrections.get(new CorrectionStore.Key(
                DIM.toString(), 0, 0, 0
            )).hasCommittedState(), "a late ordinary response after leaving must be dropped");

            fixture.sent.clear();
            now[0] += 60L;
            fixture.client.onFullSyncManifest(new MapFullSyncManifestS2C(
                2, 0, 0, 0, 1, false,
                List.of(new MapFullSyncManifestS2C.RegionCoord(0, 0))
            ));
            final MapRegionViewReqC2S fullSync = onlyRegionRequest(fixture.sent);
            fixture.client.clearViewport();
            sendAbsoluteRegionPatch(fixture, fullSync, fullSync.regions().get(0));
            assertTrue(fixture.corrections.get(new CorrectionStore.Key(
                DIM.toString(), 0, 0, 0
            )).hasCommittedState(), "full sync must survive viewport close");
            assertFalse(fullSyncRunning(fixture.client));
        }
    }

    @Test
    void unrelatedViewportPanDoesNotSupersedeInFlightFullSyncResponse(
        @TempDir final Path tempDir
    ) {
        final long[] now = {1_000L};
        try (Fixture fixture = fixture(tempDir, 8, now)) {
            final ChunkViewport viewport = new ChunkViewport(0, 0, 0, 0);
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, viewport);
            now[0] += 150L;
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, viewport);
            fixture.sent.clear();

            now[0] += 60L;
            fixture.client.onFullSyncManifest(new MapFullSyncManifestS2C(
                1, 0, 0, 0, 1, false,
                List.of(new MapFullSyncManifestS2C.RegionCoord(20, 20))
            ));
            final MapRegionViewReqC2S fullSync = onlyRegionRequest(fixture.sent);
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, new ChunkViewport(1, 1, 1, 1));
            sendAbsoluteRegionPatch(fixture, fullSync, fullSync.regions().get(0));
            assertTrue(fixture.corrections.get(new CorrectionStore.Key(
                DIM.toString(), 0, 20, 20
            )).hasCommittedState());
            assertFalse(fullSyncRunning(fixture.client),
                "panning an unrelated viewport must not invalidate full-sync responses");
        }
    }

    @Test
    void fullSyncAdvancesAcrossBatchesWithoutAnOpenMap(@TempDir final Path tempDir) {
        final long[] now = {1_000L};
        try (Fixture fixture = fixture(tempDir, 1, now)) {
            fixture.client.onFullSyncManifest(new MapFullSyncManifestS2C(
                1, 0, 0, 0, 1, false,
                List.of(
                    new MapFullSyncManifestS2C.RegionCoord(0, 0),
                    new MapFullSyncManifestS2C.RegionCoord(1, 0)
                )
            ));
            final MapRegionViewReqC2S first = onlyRegionRequest(fixture.sent);
            sendAbsoluteRegionPatch(fixture, first, first.regions().get(0));

            fixture.sent.clear();
            now[0] += 150L;
            fixture.client.tick();
            final MapRegionViewReqC2S second = onlyRegionRequest(fixture.sent);
            assertNotEquals(first.reqId(), second.reqId());
            sendAbsoluteRegionPatch(fixture, second, second.regions().get(0));
            assertFalse(fullSyncRunning(fixture.client));
        }
    }

    @Test
    void repeatedClearViewportDoesNotConsumeFullSyncRetries(@TempDir final Path tempDir) {
        final long[] now = {1_000L};
        try (Fixture fixture = fixture(tempDir, 8, now)) {
            fixture.client.onFullSyncManifest(new MapFullSyncManifestS2C(
                1, 0, 0, 0, 1, false,
                List.of(new MapFullSyncManifestS2C.RegionCoord(0, 0))
            ));
            final MapRegionViewReqC2S request = onlyRegionRequest(fixture.sent);
            for (int i = 0; i < 5; i++) {
                fixture.client.clearViewport();
            }
            sendAbsoluteRegionPatch(fixture, request, request.regions().get(0));
            assertTrue(fixture.corrections.get(new CorrectionStore.Key(
                DIM.toString(), 0, 0, 0
            )).hasCommittedState());
            assertFalse(fullSyncRunning(fixture.client));
        }
    }

    @Test
    void ordinaryViewportRequestTimeoutRetriesOnNextReport(@TempDir final Path tempDir) {
        final long[] now = {1_000L};
        try (Fixture fixture = fixture(tempDir, 8, now)) {
            final ChunkViewport viewport = new ChunkViewport(0, 0, 0, 0);
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, viewport);
            now[0] += 150L;
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, viewport);
            final MapRegionViewReqC2S first = onlyRegionRequest(fixture.sent);

            fixture.sent.clear();
            now[0] += 10_100L;
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, viewport);
            final MapRegionViewReqC2S retry = onlyRegionRequest(fixture.sent);
            assertNotEquals(first.reqId(), retry.reqId());
            assertEquals(first.regions().get(0).slice(), retry.regions().get(0).slice());
        }
    }

    @Test
    void tickDoesNotExpireOrdinaryViewportRequest(@TempDir final Path tempDir) {
        final long[] now = {1_000L};
        try (Fixture fixture = fixture(tempDir, 8, now)) {
            final ChunkViewport viewport = new ChunkViewport(0, 0, 0, 0);
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, viewport);
            now[0] += 150L;
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0, viewport);
            final MapRegionViewReqC2S request = onlyRegionRequest(fixture.sent);

            now[0] += 10_100L;
            fixture.client.tick();
            assertEquals(1, regionRequests(fixture.sent).size());
            sendAbsoluteRegionPatch(fixture, request, request.regions().get(0));
            assertTrue(fixture.corrections.get(new CorrectionStore.Key(
                DIM.toString(), 0, 0, 0
            )).hasCommittedState());
        }
    }

    @Test
    void fullSyncTimeoutRetriesExhaustAndFinish(@TempDir final Path tempDir) {
        final long[] now = {1_000L};
        try (Fixture fixture = fixture(tempDir, 8, now)) {
            fixture.client.onFullSyncManifest(new MapFullSyncManifestS2C(
                1, 0, 0, 0, 1, false,
                List.of(new MapFullSyncManifestS2C.RegionCoord(0, 0))
            ));
            assertTrue(fullSyncRunning(fixture.client));
            for (int attempt = 0; attempt < 4; attempt++) {
                now[0] += 10_100L;
                fixture.client.tick();
            }
            assertFalse(fullSyncRunning(fixture.client),
                "full-sync timeout retries must be bounded and finish");
        }
    }

    @Test
    void cancellingOrRestartingFullSyncIsolatesOldResponsesFromNewGeneration(
        @TempDir final Path tempDir
    ) {
        final long[] now = {1_000L};
        try (Fixture fixture = fixture(tempDir, 8, now)) {
            fixture.client.onFullSyncManifest(new MapFullSyncManifestS2C(
                10, 0, 0, 0, 1, false,
                List.of(new MapFullSyncManifestS2C.RegionCoord(0, 0))
            ));
            final MapRegionViewReqC2S oldRequest = onlyRegionRequest(fixture.sent);
            final MapRegionViewReqC2S.RegionReq oldRegion = oldRequest.regions().get(0);
            fixture.client.onFullSyncManifest(new MapFullSyncManifestS2C(
                10, 0, 0, 0, 1, true, List.of()
            ));

            fixture.sent.clear();
            now[0] += 60L;
            fixture.client.onFullSyncManifest(new MapFullSyncManifestS2C(
                11, 0, 0, 0, 1, false,
                List.of(new MapFullSyncManifestS2C.RegionCoord(0, 0))
            ));
            final MapRegionViewReqC2S newRequest = onlyRegionRequest(fixture.sent);
            assertNotEquals(oldRequest.reqId(), newRequest.reqId());

            sendAbsoluteRegionPatch(fixture, oldRequest, oldRegion);
            assertFalse(fixture.corrections.get(new CorrectionStore.Key(
                DIM.toString(), 0, 0, 0
            )).hasCommittedState(), "old full-sync generation response must not commit");
            assertEquals(0, fullSyncValue(fixture.client, "completed"),
                "old full-sync generation response must not count toward the new sync");
            assertTrue(fullSyncRunning(fixture.client), "old generation response must not finish the new sync");

            sendAbsoluteRegionPatch(fixture, newRequest, newRequest.regions().get(0));
            assertTrue(fixture.corrections.get(new CorrectionStore.Key(
                DIM.toString(), 0, 0, 0
            )).hasCommittedState());
            assertFalse(fullSyncRunning(fixture.client), "new sync completes after its own response");
        }
    }


    private static Object fullSyncTracker(final MapSyncClient client) {
        try {
            final java.lang.reflect.Field field = MapSyncClient.class.getDeclaredField("fullSyncTracker");
            field.setAccessible(true);
            return field.get(client);
        } catch (final ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static int fullSyncValue(final MapSyncClient client, final String name) {
        try {
            final java.lang.reflect.Method method = fullSyncTracker(client).getClass().getMethod(name);
            return (Integer) method.invoke(fullSyncTracker(client));
        } catch (final ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static boolean fullSyncRunning(final MapSyncClient client) {
        try {
            final java.lang.reflect.Method method = fullSyncTracker(client).getClass().getMethod("isRunning");
            return (Boolean) method.invoke(fullSyncTracker(client));
        } catch (final ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
    private static void sendAbsoluteRegionPatch(
        final Fixture fixture,
        final MapRegionViewReqC2S request,
        final MapRegionViewReqC2S.RegionReq region
    ) {
        final ChunkPatchCodec.Patch patch = patch(
            region.slice().width(), region.slice().height(), 16 >> request.lod()
        );
        final long revision = ChunkPatchCodec.regionRevision(
            request.lod(), region.slice(), patch,
            fixture.companion.mapSyncCorrectionProfile()
        );
        fixture.client.onRegionPatch(new MapRegionPatchS2C(
            request.reqId(), request.dimIndex(), request.lod(),
            region.slice().regionX(), region.slice().regionZ(),
            region.slice().minLocalChunkX(), region.slice().minLocalChunkZ(),
            region.slice().maxLocalChunkX(), region.slice().maxLocalChunkZ(),
            Proto.PATCH_MODE_ABSOLUTE, revision, ChunkPatchCodec.encode(patch)
        ), 20);
    }
    private static ChunkPatchCodec.Patch patch(
        final int width, final int height, final int samplesPerChunk
    ) {
        return new ChunkPatchCodec.Patch(
            width, height, samplesPerChunk,
            new byte[ChunkPatchCodec.maskBytes(width * height)],
            new byte[ChunkPatchCodec.maskBytes(
                width * samplesPerChunk * height * samplesPerChunk
            )],
            List.of()
        );
    }

    private static void cacheSlice(
        final Fixture fixture,
        final int lod,
        final ChunkRegionSlice slice,
        final long now
    ) {
        final int samplesPerChunk = 16 >> lod;
        fixture.corrections.applyRegionSlice(
            DIM.toString(), lod, slice,
            patch(slice.width(), slice.height(), samplesPerChunk),
            Proto.PATCH_MODE_RESIDUAL,
            fixture.companion.mapSyncBaselineProfile(),
            now,
            fixture.companion.mapSyncCorrectionProfile()
        );
    }

    private static void respondUnavailable(
        final MapSyncClient client,
        final MapRegionViewReqC2S request,
        final int payloadBytes
    ) {
        for (final MapRegionViewReqC2S.RegionReq region : request.regions()) {
            client.onRegionPatch(new MapRegionPatchS2C(
                request.reqId(), request.dimIndex(), request.lod(),
                region.regionX(), region.regionZ(),
                region.minLocalChunkX(), region.minLocalChunkZ(),
                region.maxLocalChunkX(), region.maxLocalChunkZ(),
                Proto.PATCH_MODE_UNAVAILABLE, 0L, new byte[0]
            ), payloadBytes);
        }
    }

    private static MapRegionViewReqC2S onlyRegionRequest(final List<Message> messages) {
        final List<MapRegionViewReqC2S> requests = regionRequests(messages);
        assertEquals(1, requests.size());
        return requests.get(0);
    }

    private static List<MapRegionViewReqC2S> regionRequests(final List<Message> messages) {
        return messages.stream()
            .filter(MapRegionViewReqC2S.class::isInstance)
            .map(MapRegionViewReqC2S.class::cast)
            .toList();
    }

    private static Fixture fixture(
        final Path tempDir, final int maxTilesPerRequest, final long[] now
    ) {
        return fixture(tempDir, maxTilesPerRequest, now, 0);
    }

    private static Fixture fixture(
        final Path tempDir, final int maxTilesPerRequest, final long[] now, final int minReqIntervalMs
    ) {
        final WorldIdentity world = WorldIdentity.singleplayer(WORLD_ID);
        final SessionGuard sessions = new SessionGuard();
        sessions.begin(world, DIM);
        final MapExecutors executors = new MapExecutors();
        final ConfluxConfig config = new ConfluxConfig();
        config.predictionDebounceMs = 100;
        final TileService uploads = new TileService(
            new MapWorldService(), executors, config, new DaylightModel()
        );
        final PredictionTileService predictions = new PredictionTileService(
            sessions, new PredictionState(), executors, uploads
        );
        final CorrectionStore corrections = new CorrectionStore(tempDir.resolve("corrections"));
        corrections.onSessionChanged(sessions.current());
        predictions.bindCorrectionStore(corrections);
        final CompanionSession companion = new CompanionSession();
        MapSyncTestCompanion.activateWithCapabilities(companion, new HelloPolicyS2C(
            new HelloPolicyS2C.Flags(false, true, false, false, false, true, true),
            "region-regression-world",
            "1.17",
            new HelloPolicyS2C.Budgets(256 * 1024, maxTilesPerRequest, minReqIntervalMs, 4),
            List.of(new HelloPolicyS2C.DimDescriptor(
                DIM.toString(), "overworld", true, false, 0L, WorldPreset.DEFAULT
            ))
        ), MapSyncCapability.all());
        final List<Message> sent = new ArrayList<>();
        final MapSyncClient client = new MapSyncClient(
            companion,
            message -> {
                sent.add(message);
                return 10;
            },
            corrections,
            predictions,
            config,
            () -> now[0]
        );
        return new Fixture(executors, client, corrections, companion, sent);
    }

    private record Fixture(
        MapExecutors executors,
        MapSyncClient client,
        CorrectionStore corrections,
        CompanionSession companion,
        List<Message> sent
    ) implements AutoCloseable {
        @Override
        public void close() {
            executors.shutdown(2_000L);
        }
    }
}
