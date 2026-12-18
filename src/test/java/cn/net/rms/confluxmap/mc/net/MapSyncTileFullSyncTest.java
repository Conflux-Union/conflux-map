package cn.net.rms.confluxmap.mc.net;

import static org.junit.jupiter.api.Assertions.assertEquals;

import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.net.HelloPolicyS2C;
import cn.net.rms.confluxmap.core.net.MapFullSyncManifestS2C;
import cn.net.rms.confluxmap.core.net.MapPatchS2C;
import cn.net.rms.confluxmap.core.net.MapRegionViewReqC2S;
import cn.net.rms.confluxmap.core.net.MapViewReqC2S;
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
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A running full sync shares the send clock and the in-flight window with tile viewport requests. */
class MapSyncTileFullSyncTest {
    private static final DimensionId DIM = DimensionId.OVERWORLD;
    private static final WorldIdentity WORLD = WorldIdentity.singleplayer("map-sync-tile-full-sync-test");

    @Test
    void manifestInsideTheSendIntervalDoesNotEmitASecondRequest(@TempDir final Path tempDir) {
        final long[] nowMillis = {10_000L};
        final Fixture fixture = fixture(tempDir, nowMillis);
        try {
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0);
            nowMillis[0] += 400L;
            fixture.client.reportViewport(DIM, 0, 0, 0, 0, 0);
            assertEquals(1, tileRequests(fixture.sent).size());

            fixture.client.onFullSyncManifest(manifest(1, 5, 0));
            assertEquals(
                0,
                regionRequests(fixture.sent).size(),
                "a manifest must wait out the send interval the viewport request just started"
            );

            nowMillis[0] += 400L;
            fixture.client.tick();
            assertEquals(
                1,
                regionRequests(fixture.sent).size(),
                "the full sync takes the send interval the viewport leaves free"
            );
        } finally {
            fixture.executors.shutdown(2000);
        }
    }

    @Test
    void fullSyncWaitsWhileTheViewportHoldsBothInFlightSlots(@TempDir final Path tempDir) {
        final long[] nowMillis = {10_000L};
        final Fixture fixture = fixture(tempDir, nowMillis);
        try {
            fixture.client.reportViewport(DIM, 0, 0, 8, 0, 0);
            nowMillis[0] += 400L;
            fixture.client.reportViewport(DIM, 0, 0, 8, 0, 0);
            nowMillis[0] += 400L;
            fixture.client.reportViewport(DIM, 0, 0, 8, 0, 0);
            final List<MapViewReqC2S> viewportRequests = tileRequests(fixture.sent);
            assertEquals(2, viewportRequests.size(), "nine tiles need two requests of at most eight");

            nowMillis[0] += 400L;
            fixture.client.onFullSyncManifest(manifest(2, 5, 0));
            fixture.client.tick();
            assertEquals(
                0,
                regionRequests(fixture.sent).size(),
                "the full sync must not take an in-flight slot from the viewport"
            );

            for (final MapViewReqC2S.TileReq tile : viewportRequests.get(0).tiles()) {
                fixture.client.onPatch(new MapPatchS2C(
                    viewportRequests.get(0).reqId(), 0, 0, tile.tileX(), tile.tileZ(),
                    Proto.PATCH_MODE_UNAVAILABLE, 0L,
                    new byte[Proto.PATCH_PRESENCE_BYTES], new byte[0]
                ), 40);
            }
            fixture.client.tick();
            assertEquals(
                1,
                regionRequests(fixture.sent).size(),
                "a slot the viewport released goes to the full sync"
            );
        } finally {
            fixture.executors.shutdown(2000);
        }
    }

    private static MapFullSyncManifestS2C manifest(final int syncId, final int regionX, final int regionZ) {
        return new MapFullSyncManifestS2C(
            syncId, 0, 0, 0, 1, false,
            List.of(new MapFullSyncManifestS2C.RegionCoord(regionX, regionZ))
        );
    }

    private static Fixture fixture(final Path tempDir, final long[] nowMillis) {
        final SessionGuard sessions = new SessionGuard();
        sessions.begin(WORLD, DIM);
        final MapExecutors executors = new MapExecutors();
        final TileService uploads = new TileService(
            new MapWorldService(), executors, new ConfluxConfig(), new DaylightModel()
        );
        final PredictionTileService predictions = new PredictionTileService(
            sessions, new PredictionState(), executors, uploads
        );
        final CorrectionStore corrections = new CorrectionStore(tempDir);
        corrections.onSessionChanged(sessions.current());
        predictions.bindCorrectionStore(corrections);
        final CompanionSession companion = new CompanionSession();
        MapSyncTestCompanion.activate(companion, new HelloPolicyS2C(
            new HelloPolicyS2C.Flags(false, true, false, false, false, true),
            "11111111-2222-3333-4444-555555555555",
            "1.17",
            new HelloPolicyS2C.Budgets(65_536, 8, 300, Proto.DEFAULT_MAX_PATCH_LOD),
            List.of(new HelloPolicyS2C.DimDescriptor(
                DIM.toString(), "overworld", true, false, 0L, WorldPreset.DEFAULT
            ))
        ));
        final List<Message> sent = new ArrayList<>();
        final MapSyncClient client = new MapSyncClient(
            companion,
            message -> {
                sent.add(message);
                return 32;
            },
            corrections,
            predictions,
            new ConfluxConfig(),
            () -> nowMillis[0]
        );
        return new Fixture(executors, client, sent);
    }

    private record Fixture(MapExecutors executors, MapSyncClient client, List<Message> sent) {
    }

    private static List<MapViewReqC2S> tileRequests(final List<Message> messages) {
        return messages.stream()
            .filter(MapViewReqC2S.class::isInstance)
            .map(MapViewReqC2S.class::cast)
            .toList();
    }

    private static List<MapRegionViewReqC2S> regionRequests(final List<Message> messages) {
        return messages.stream()
            .filter(MapRegionViewReqC2S.class::isInstance)
            .map(MapRegionViewReqC2S.class::cast)
            .toList();
    }
}
