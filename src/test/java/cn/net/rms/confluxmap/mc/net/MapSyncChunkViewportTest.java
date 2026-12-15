package cn.net.rms.confluxmap.mc.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.net.HelloPolicyS2C;
import cn.net.rms.confluxmap.core.net.ChunkPatchCodec;
import cn.net.rms.confluxmap.core.net.MapRegionInvalidateS2C;
import cn.net.rms.confluxmap.core.net.MapRegionSyncSubscribeC2S;
import cn.net.rms.confluxmap.core.net.MapRegionPatchS2C;
import cn.net.rms.confluxmap.core.net.MapRegionViewReqC2S;
import cn.net.rms.confluxmap.core.net.MapSyncCapability;
import cn.net.rms.confluxmap.core.net.MapSyncProgress;
import cn.net.rms.confluxmap.core.net.Message;
import cn.net.rms.confluxmap.core.net.Proto;
import cn.net.rms.confluxmap.core.net.PatchCodec;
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

class MapSyncChunkViewportTest {
    @Test
    void regionInvalidationReopensACompletedJavaViewportWithoutMovement(
        @TempDir final Path tempDir
    ) {
        final DimensionId dimension = DimensionId.OVERWORLD;
        final SessionGuard sessions = new SessionGuard();
        sessions.begin(WorldIdentity.singleplayer("region-invalidation"), dimension);
        final MapExecutors executors = new MapExecutors();
        try {
            final ConfluxConfig config = new ConfluxConfig();
            config.predictionDebounceMs = 100;
            final PredictionTileService predictions = new PredictionTileService(
                sessions,
                new PredictionState(),
                executors,
                new TileService(new MapWorldService(), executors, config, new DaylightModel())
            );
            final CorrectionStore corrections = new CorrectionStore(tempDir);
            corrections.onSessionChanged(sessions.current());
            predictions.bindCorrectionStore(corrections);
            final CompanionSession companion = new CompanionSession();
            MapSyncTestCompanion.activate(companion, new HelloPolicyS2C(
                new HelloPolicyS2C.Flags(false, true, false, false, false, true, true),
                "region-invalidation-world",
                "1.17",
                new HelloPolicyS2C.Budgets(256 * 1024, 8, 0, 4),
                List.of(new HelloPolicyS2C.DimDescriptor(
                    dimension.toString(), "overworld", true, false, 0L, WorldPreset.DEFAULT
                ))
            ));
            final List<Message> sent = new ArrayList<>();
            final long[] now = {1_000L};
            final MapSyncClient client = new MapSyncClient(
                companion,
                message -> {
                    sent.add(message);
                    return 1;
                },
                corrections,
                predictions,
                config,
                () -> now[0]
            );
            final ChunkViewport chunks = new ChunkViewport(0, 0, 0, 0);

            client.reportViewport(dimension, 0, 0, 0, 0, 0, chunks);
            now[0] += 150L;
            client.reportViewport(dimension, 0, 0, 0, 0, 0, chunks);

            final MapRegionViewReqC2S initial = sent.stream()
                .filter(MapRegionViewReqC2S.class::isInstance)
                .map(MapRegionViewReqC2S.class::cast)
                .findFirst()
                .orElseThrow();
            final MapRegionViewReqC2S.RegionReq region = initial.regions().get(0);
            client.onRegionPatch(new MapRegionPatchS2C(
                initial.reqId(), initial.dimIndex(), initial.lod(),
                region.regionX(), region.regionZ(),
                region.minLocalChunkX(), region.minLocalChunkZ(),
                region.maxLocalChunkX(), region.maxLocalChunkZ(),
                Proto.PATCH_MODE_UNAVAILABLE, 0L, new byte[0]
            ), 5);
            assertEquals(MapSyncProgress.State.COMPLETED, client.status().state());

            client.onRegionInvalidation(new MapRegionInvalidateS2C(
                0, 0, List.of(new MapRegionInvalidateS2C.Region(0, 0))
            ));
            now[0] += 150L;
            client.reportViewport(dimension, 0, 0, 0, 0, 0, chunks);

            final List<MapRegionViewReqC2S> requests = sent.stream()
                .filter(MapRegionViewReqC2S.class::isInstance)
                .map(MapRegionViewReqC2S.class::cast)
                .toList();
            assertEquals(2, requests.size());
            assertEquals(region.slice(), requests.get(1).regions().get(0).slice());
        } finally {
            executors.shutdown(2_000L);
        }
    }

    @Test
    void chunkCapableCompanionRequestsOnlyIntersectingRegionSlices(
        @TempDir final Path tempDir
    ) {
        final DimensionId dimension = DimensionId.OVERWORLD;
        final SessionGuard sessions = new SessionGuard();
        sessions.begin(WorldIdentity.singleplayer("chunk-viewport"), dimension);
        final MapExecutors executors = new MapExecutors();
        try {
            final ConfluxConfig config = new ConfluxConfig();
            config.predictionDebounceMs = 100;
            final PredictionTileService predictions = new PredictionTileService(
                sessions,
                new PredictionState(),
                executors,
                new TileService(new MapWorldService(), executors, config, new DaylightModel())
            );
            final CorrectionStore corrections = new CorrectionStore(tempDir);
            corrections.onSessionChanged(sessions.current());
            predictions.bindCorrectionStore(corrections);
            final CompanionSession companion = new CompanionSession();
            MapSyncTestCompanion.activate(companion, new HelloPolicyS2C(
                new HelloPolicyS2C.Flags(false, true, false, false, false, true, true),
                "chunk-viewport-world",
                "1.17",
                new HelloPolicyS2C.Budgets(256 * 1024, 8, 0, 4),
                List.of(new HelloPolicyS2C.DimDescriptor(
                    dimension.toString(), "overworld", true, false, 0L, WorldPreset.DEFAULT
                ))
            ));
            final List<Message> sent = new ArrayList<>();
            final long[] now = {1_000L};
            final MapSyncClient client = new MapSyncClient(
                companion,
                message -> {
                    sent.add(message);
                    return 1;
                },
                corrections,
                predictions,
                config,
                () -> now[0]
            );
            final ChunkViewport chunks = new ChunkViewport(15, 16, 3, 4);

            client.reportViewport(dimension, 4, 0, 0, 0, 0, chunks);
            now[0] += 150L;
            client.reportViewport(dimension, 4, 0, 0, 0, 0, chunks);

            final MapRegionSyncSubscribeC2S subscription = assertInstanceOf(
                MapRegionSyncSubscribeC2S.class, sent.get(0)
            );
            assertEquals(15, subscription.minChunkX());
            assertEquals(16, subscription.maxChunkX());
            final MapRegionViewReqC2S request = assertInstanceOf(
                MapRegionViewReqC2S.class, sent.get(1)
            );
            assertEquals(2, request.regions().size());
            assertEquals(15, request.regions().get(0).minLocalChunkX());
            assertEquals(15, request.regions().get(0).maxLocalChunkX());
            assertEquals(0, request.regions().get(1).minLocalChunkX());
            assertEquals(0, request.regions().get(1).maxLocalChunkX());
            assertEquals(MapSyncProgress.State.SYNCING, client.status().state());
            assertEquals(2, client.status().totalTiles());

            for (int i = 0; i < request.regions().size(); i++) {
                final MapRegionViewReqC2S.RegionReq region = request.regions().get(i);
                final byte[] body;
                final long revision;
                final int mode;
                if (i == 0) {
                    final byte[] generated = {3};
                    final byte[] evaluated = {3};
                    final ChunkPatchCodec.Patch page = new ChunkPatchCodec.Patch(
                        1, 2, 1, generated, evaluated,
                        List.of(new PatchCodec.Sample(0, 1, 88, 1, 1, 0))
                    );
                    body = ChunkPatchCodec.encode(page);
                    revision = ChunkPatchCodec.regionRevision(
                        request.lod(), region.slice(), page,
                        companion.mapSyncCorrectionProfile()
                    );
                    mode = Proto.PATCH_MODE_ABSOLUTE;
                } else {
                    body = new byte[0];
                    revision = 0L;
                    mode = Proto.PATCH_MODE_UNAVAILABLE;
                }
                client.onRegionPatch(new MapRegionPatchS2C(
                    request.reqId(), request.dimIndex(), request.lod(),
                    region.regionX(), region.regionZ(),
                    region.minLocalChunkX(), region.minLocalChunkZ(),
                    region.maxLocalChunkX(), region.maxLocalChunkZ(),
                    mode, revision, body
                ), 5);
            }
            assertEquals(MapSyncProgress.State.COMPLETED, client.status().state());
            assertEquals(2, client.status().completedTiles());
            assertEquals(88, corrections.get(new CorrectionStore.Key(
                dimension.toString(), 4, 0, 0
            )).sampleAt(3 * 256 + 15).surfaceY());
        } finally {
            executors.shutdown(2_000L);
        }
    }


    @Test
    void panningRequestsOnlyNewColumnsAndRetriesAnInvalidatedBorder(@TempDir final Path tempDir) {
        final DimensionId dimension = DimensionId.OVERWORLD;
        final SessionGuard sessions = new SessionGuard();
        sessions.begin(WorldIdentity.singleplayer("pan"), dimension);
        final MapExecutors executors = new MapExecutors();
        try {
            final ConfluxConfig config = new ConfluxConfig();
            config.predictionDebounceMs = 100;
            final PredictionTileService predictions = new PredictionTileService(
                sessions, new PredictionState(), executors,
                new TileService(new MapWorldService(), executors, config, new DaylightModel())
            );
            final CorrectionStore corrections = new CorrectionStore(tempDir);
            corrections.onSessionChanged(sessions.current());
            predictions.bindCorrectionStore(corrections);
            final CompanionSession companion = new CompanionSession();
            MapSyncTestCompanion.activateWithCapabilities(companion, new HelloPolicyS2C(
                new HelloPolicyS2C.Flags(false, true, false, false, false, true, true),
                "pan", "1.17", new HelloPolicyS2C.Budgets(256 * 1024, 8, 0, 4),
                List.of(new HelloPolicyS2C.DimDescriptor(
                    dimension.toString(), "overworld", true, false, 0L, WorldPreset.DEFAULT
                ))
            ), MapSyncCapability.all());
            final List<Message> sent = new ArrayList<>();
            final long[] now = {1_000L};
            final MapSyncClient client = new MapSyncClient(
                companion, message -> {
                    sent.add(message);
                    return 10;
                }, corrections, predictions, config, () -> now[0]
            );
            final ChunkRegionSlice cached = new ChunkRegionSlice(-1, -1, 0, 0, 13, 0);
            corrections.applyRegionSlice(
                dimension.toString(), 4, cached, new ChunkPatchCodec.Patch(
                    14, 1, 1, new byte[2], new byte[2], List.of()
                ), Proto.PATCH_MODE_ABSOLUTE, "", now[0], companion.mapSyncCorrectionProfile()
            );
            for (int right = 14; right <= 15; right++) {
                final ChunkViewport view = new ChunkViewport(-16, right - 16, -16, -16);
                client.reportViewport(dimension, 4, -1, -1, -1, -1, view);
                now[0] += 150L;
                client.reportViewport(dimension, 4, -1, -1, -1, -1, view);
                final MapRegionViewReqC2S request = assertInstanceOf(
                    MapRegionViewReqC2S.class, sent.get(sent.size() - 1)
                );
                final ChunkRegionSlice column = new ChunkRegionSlice(-1, -1, right, 0, right, 0);
                assertEquals(column, request.regions().get(0).slice());
                final ChunkPatchCodec.Patch page = new ChunkPatchCodec.Patch(
                    1, 1, 1, new byte[] {1}, new byte[] {1}, List.of(new PatchCodec.Sample(0, 1, 70, 1, 1, 0))
                );
                if (right == 15) {
                    client.onRegionInvalidation(new MapRegionInvalidateS2C(
                        0, 4, List.of(new MapRegionInvalidateS2C.Region(-1, -1))
                    ));
                }
                client.onRegionPatch(new MapRegionPatchS2C(
                    request.reqId(), 0, 4, -1, -1, right, 0, right, 0, Proto.PATCH_MODE_ABSOLUTE,
                    ChunkPatchCodec.regionRevision(4, column, page, companion.mapSyncCorrectionProfile()),
                    ChunkPatchCodec.encode(page)
                ), 45);
                now[0] += 150L;
                if (right == 14) {
                    assertEquals(MapSyncProgress.State.COMPLETED, client.status().state());
                    assertEquals(55L, client.status().trafficBytes());
                } else {
                    assertEquals(MapSyncProgress.State.SYNCING, client.status().state());
                    client.reportViewport(dimension, 4, -1, -1, -1, -1, view);
                    final MapRegionViewReqC2S retry = assertInstanceOf(
                        MapRegionViewReqC2S.class, sent.get(sent.size() - 1)
                    );
                    assertEquals(new ChunkRegionSlice(-1, -1, 0, 0, 15, 0), retry.regions().get(0).slice());
                }
            }
        } finally {
            executors.shutdown(2_000L);
        }
    }

    @Test
    void chunkCapableCompanionDoesNotRequestPlayerViewDistance(
        @TempDir final Path tempDir
    ) {
        final DimensionId dimension = DimensionId.OVERWORLD;
        final SessionGuard sessions = new SessionGuard();
        sessions.begin(WorldIdentity.singleplayer("excluded-player-view"), dimension);
        final MapExecutors executors = new MapExecutors();
        try {
            final ConfluxConfig config = new ConfluxConfig();
            config.predictionDebounceMs = 100;
            final PredictionTileService predictions = new PredictionTileService(
                sessions,
                new PredictionState(),
                executors,
                new TileService(new MapWorldService(), executors, config, new DaylightModel())
            );
            final CorrectionStore corrections = new CorrectionStore(tempDir);
            corrections.onSessionChanged(sessions.current());
            predictions.bindCorrectionStore(corrections);
            final CompanionSession companion = new CompanionSession();
            MapSyncTestCompanion.activate(companion, new HelloPolicyS2C(
                new HelloPolicyS2C.Flags(false, true, false, false, false, true, true),
                "excluded-player-view-world",
                "1.17",
                new HelloPolicyS2C.Budgets(256 * 1024, 8, 0, 4),
                List.of(new HelloPolicyS2C.DimDescriptor(
                    dimension.toString(), "overworld", true, false, 0L, WorldPreset.DEFAULT
                ))
            ));
            final List<Message> sent = new ArrayList<>();
            final long[] now = {1_000L};
            final MapSyncClient client = new MapSyncClient(
                companion,
                message -> {
                    sent.add(message);
                    return 1;
                },
                corrections,
                predictions,
                config,
                () -> now[0]
            );
            final ChunkViewport chunks = new ChunkViewport(14, 18, 2, 6);
            final ChunkViewport playerView = new ChunkViewport(15, 17, 3, 5);

            client.reportViewport(dimension, 0, 0, 1, 0, 0, chunks, playerView);
            now[0] += 150L;
            client.reportViewport(dimension, 0, 0, 1, 0, 0, chunks, playerView);

            final MapRegionViewReqC2S request = assertInstanceOf(
                MapRegionViewReqC2S.class, sent.get(1)
            );
            assertEquals(
                16L,
                request.regions().stream().mapToLong(region -> region.slice().chunkCount()).sum()
            );
        } finally {
            executors.shutdown(2_000L);
        }
    }

    @Test
    void visibleRegionSlicePredicateMatchesMaterializedRegionSlices() {
        final ChunkViewport chunks = new ChunkViewport(-18, 20, -4, 19);
        final ChunkViewport excluded = new ChunkViewport(-2, 17, 1, 16);
        final List<ChunkRegionSlice> materialized = chunks.regionSlicesExcluding(excluded);
        for (final ChunkRegionSlice slice : materialized) {
            assertTrue(MapSyncClient.isVisibleRegionSlice(slice, chunks, excluded));
        }
        assertFalse(MapSyncClient.isVisibleRegionSlice(
            new ChunkRegionSlice(-3, 0, 0, 0, 15, 15), chunks, excluded
        ));
        assertFalse(MapSyncClient.isVisibleRegionSlice(
            new ChunkRegionSlice(0, 0, 0, 0, 15, 15), chunks, excluded
        ));
        assertTrue(MapSyncClient.isVisibleRegionSlice(
            new ChunkRegionSlice(0, 0, 0, 0, 15, 15), chunks, null
        ));
    }

    @Test
    void legacyRegionInvalidationV1ServerReceivesUncroppedRequests(@TempDir final Path tempDir) {
        final DimensionId dimension = DimensionId.OVERWORLD;
        final SessionGuard sessions = new SessionGuard();
        sessions.begin(WorldIdentity.singleplayer("legacy-pan"), dimension);
        final MapExecutors executors = new MapExecutors();
        try {
            final ConfluxConfig config = new ConfluxConfig();
            config.predictionDebounceMs = 100;
            final PredictionTileService predictions = new PredictionTileService(
                sessions, new PredictionState(), executors,
                new TileService(new MapWorldService(), executors, config, new DaylightModel())
            );
            final CorrectionStore corrections = new CorrectionStore(tempDir);
            corrections.onSessionChanged(sessions.current());
            predictions.bindCorrectionStore(corrections);
            final CompanionSession companion = new CompanionSession();
            MapSyncTestCompanion.activateWithCapabilities(companion, new HelloPolicyS2C(
                new HelloPolicyS2C.Flags(false, true, false, false, false, true, true),
                "legacy-pan", "1.17", new HelloPolicyS2C.Budgets(256 * 1024, 8, 0, 4),
                List.of(new HelloPolicyS2C.DimDescriptor(
                    dimension.toString(), "overworld", true, false, 0L, WorldPreset.DEFAULT
                ))
            ), java.util.Map.of(
                MapSyncCapability.REGION_CORRECTION, 1,
                MapSyncCapability.REGION_INVALIDATION, 1
            ));
            final List<Message> sent = new ArrayList<>();
            final long[] now = {1_000L};
            final MapSyncClient client = new MapSyncClient(
                companion, message -> {
                    sent.add(message);
                    return 10;
                }, corrections, predictions, config, () -> now[0]
            );
            final ChunkRegionSlice cached = new ChunkRegionSlice(0, 0, 0, 0, 13, 0);
            corrections.applyRegionSlice(
                dimension.toString(), 4, cached,
                new ChunkPatchCodec.Patch(
                    14, 1, 1, new byte[2], new byte[2], List.of()
                ),
                Proto.PATCH_MODE_RESIDUAL, companion.mapSyncBaselineProfile(), now[0],
                companion.mapSyncCorrectionProfile()
            );
            final ChunkViewport panned = new ChunkViewport(0, 14, 0, 0);
            client.reportViewport(dimension, 4, 0, 0, 0, 0, panned);
            now[0] += 150L;
            client.reportViewport(dimension, 4, 0, 0, 0, 0, panned);
            final MapRegionViewReqC2S req = assertInstanceOf(MapRegionViewReqC2S.class, sent.get(1));
            assertEquals(
                new ChunkRegionSlice(0, 0, 0, 0, 14, 0),
                req.regions().get(0).slice(),
                "servers without REGION_INVALIDATION v2 must receive uncropped visible slices"
            );

            // An invalidation arriving after clearViewport() must still drop freshness in CorrectionStore.
            client.clearViewport();
            client.onRegionInvalidation(new MapRegionInvalidateS2C(
                0, 4, List.of(new MapRegionInvalidateS2C.Region(0, 0))
            ));
            assertFalse(corrections.regionSliceFreshAt(
                dimension.toString(), 4, cached, now[0], PredictionTileService.CORRECTION_REUSE_TTL_MS,
                Proto.PATCH_MODE_RESIDUAL, companion.mapSyncBaselineProfile(), companion.mapSyncCorrectionProfile()
            ));
        } finally {
            executors.shutdown(2_000L);
        }
    }

    @Test
    void invalidatedInFlightRequestFromPreviousViewportIsDiscarded(@TempDir final Path tempDir) {
        final DimensionId dimension = DimensionId.OVERWORLD;
        final SessionGuard sessions = new SessionGuard();
        sessions.begin(WorldIdentity.singleplayer("superseded-pan"), dimension);
        final MapExecutors executors = new MapExecutors();
        try {
            final ConfluxConfig config = new ConfluxConfig();
            config.predictionDebounceMs = 100;
            final PredictionTileService predictions = new PredictionTileService(
                sessions, new PredictionState(), executors,
                new TileService(new MapWorldService(), executors, config, new DaylightModel())
            );
            final CorrectionStore corrections = new CorrectionStore(tempDir);
            corrections.onSessionChanged(sessions.current());
            predictions.bindCorrectionStore(corrections);
            final CompanionSession companion = new CompanionSession();
            MapSyncTestCompanion.activateWithCapabilities(companion, new HelloPolicyS2C(
                new HelloPolicyS2C.Flags(false, true, false, false, false, true, true),
                "superseded-pan", "1.17", new HelloPolicyS2C.Budgets(256 * 1024, 8, 0, 4),
                List.of(new HelloPolicyS2C.DimDescriptor(
                    dimension.toString(), "overworld", true, false, 0L, WorldPreset.DEFAULT
                ))
            ), MapSyncCapability.all());
            final List<Message> sent = new ArrayList<>();
            final long[] now = {1_000L};
            final MapSyncClient client = new MapSyncClient(
                companion, message -> {
                    sent.add(message);
                    return 10;
                }, corrections, predictions, config, () -> now[0]
            );
            final ChunkViewport first = new ChunkViewport(0, 0, 0, 0);
            client.reportViewport(dimension, 4, 0, 0, 0, 0, first);
            now[0] += 150L;
            client.reportViewport(dimension, 4, 0, 0, 0, 0, first);
            final MapRegionViewReqC2S firstReq = assertInstanceOf(MapRegionViewReqC2S.class, sent.get(1));
            final MapRegionViewReqC2S.RegionReq inFlightRegion = firstReq.regions().get(0);

            // Pan to another region while firstReq is still in flight, then invalidate region (0, 0).
            final ChunkViewport second = new ChunkViewport(16, 16, 0, 0);
            client.reportViewport(dimension, 4, 0, 0, 0, 0, second);
            client.onRegionInvalidation(new MapRegionInvalidateS2C(
                0, 4, List.of(new MapRegionInvalidateS2C.Region(0, 0))
            ));

            final ChunkPatchCodec.Patch stalePatch = new ChunkPatchCodec.Patch(
                1, 1, 1, new byte[] {1}, new byte[] {1},
                List.of(new PatchCodec.Sample(0, 0, 77, 1, 1, 0))
            );
            client.onRegionPatch(new MapRegionPatchS2C(
                firstReq.reqId(), firstReq.dimIndex(), firstReq.lod(),
                inFlightRegion.regionX(), inFlightRegion.regionZ(),
                inFlightRegion.minLocalChunkX(), inFlightRegion.minLocalChunkZ(),
                inFlightRegion.maxLocalChunkX(), inFlightRegion.maxLocalChunkZ(),
                Proto.PATCH_MODE_ABSOLUTE, 9L, ChunkPatchCodec.encode(stalePatch)
            ), 5);

            assertFalse(corrections.regionSliceFreshAt(
                dimension.toString(), 4, inFlightRegion.slice(), now[0],
                PredictionTileService.CORRECTION_REUSE_TTL_MS, Proto.PATCH_MODE_RESIDUAL,
                companion.mapSyncBaselineProfile(), companion.mapSyncCorrectionProfile()
            ));
        } finally {
            executors.shutdown(2_000L);
        }
    }

    @Test
    void horizontalEightBySixteenPanRequestsOnlyNewChunkColumns(@TempDir final Path tempDir) {
        assertEquals(256L, panChunkRequestTotal(tempDir.resolve("trimmed"), true));
        assertEquals(1152L, panChunkRequestTotal(tempDir.resolve("untrimmed"), false));
    }

    private static long panChunkRequestTotal(final Path root, final boolean freshTrimming) {
        final DimensionId dimension = DimensionId.OVERWORLD;
        final SessionGuard sessions = new SessionGuard();
        sessions.begin(WorldIdentity.singleplayer(freshTrimming ? "trimmed" : "untrimmed"), dimension);
        final MapExecutors executors = new MapExecutors();
        try {
            final ConfluxConfig config = new ConfluxConfig();
            config.predictionDebounceMs = 100;
            final PredictionTileService predictions = new PredictionTileService(
                sessions, new PredictionState(), executors,
                new TileService(new MapWorldService(), executors, config, new DaylightModel())
            );
            final CorrectionStore corrections = new CorrectionStore(root);
            corrections.onSessionChanged(sessions.current());
            predictions.bindCorrectionStore(corrections);
            final CompanionSession companion = new CompanionSession();
            MapSyncTestCompanion.activateWithCapabilities(companion, new HelloPolicyS2C(
                new HelloPolicyS2C.Flags(false, true, false, false, false, true, true),
                "pan-cost", "1.17", new HelloPolicyS2C.Budgets(1024 * 1024, 8, 0, 4),
                List.of(new HelloPolicyS2C.DimDescriptor(
                    dimension.toString(), "overworld", true, false, 0L, WorldPreset.DEFAULT
                ))
            ), freshTrimming
                ? MapSyncCapability.all()
                : java.util.Map.of(
                    MapSyncCapability.REGION_CORRECTION, 1,
                    MapSyncCapability.REGION_INVALIDATION, 1
                ));
            final List<Message> sent = new ArrayList<>();
            final long[] now = {1_000L};
            final MapSyncClient client = new MapSyncClient(
                companion, message -> {
                    sent.add(message);
                    return 10;
                }, corrections, predictions, config, () -> now[0]
            );
            long chunks = 0L;
            for (int shift = 0; shift <= 8; shift++) {
                final ChunkViewport view = new ChunkViewport(shift, shift + 7, 0, 15);
                sent.clear();
                client.reportViewport(dimension, 0, 0, 0, 0, 0, view);
                now[0] += 150L;
                client.reportViewport(dimension, 0, 0, 0, 0, 0, view);
                final MapRegionViewReqC2S request = assertInstanceOf(
                    MapRegionViewReqC2S.class, sent.get(sent.size() - 1)
                );
                for (final MapRegionViewReqC2S.RegionReq region : request.regions()) {
                    chunks += region.slice().chunkCount();
                    final ChunkPatchCodec.Patch patch = new ChunkPatchCodec.Patch(
                        region.slice().width(), region.slice().height(), 16,
                        new byte[ChunkPatchCodec.maskBytes(
                            region.slice().width() * region.slice().height())],
                        new byte[ChunkPatchCodec.maskBytes(
                            region.slice().width() * 16 * region.slice().height() * 16)],
                        List.of()
                    );
                    final long revision = ChunkPatchCodec.regionRevision(
                        0, region.slice(), patch, companion.mapSyncCorrectionProfile()
                    );
                    client.onRegionPatch(new MapRegionPatchS2C(
                        request.reqId(), request.dimIndex(), request.lod(),
                        region.regionX(), region.regionZ(),
                        region.minLocalChunkX(), region.minLocalChunkZ(),
                        region.maxLocalChunkX(), region.maxLocalChunkZ(),
                        Proto.PATCH_MODE_ABSOLUTE, revision, ChunkPatchCodec.encode(patch)
                    ), 20);
                }
                assertEquals(MapSyncProgress.State.COMPLETED, client.status().state());
                now[0] += 150L;
            }
            return chunks;
        } finally {
            executors.shutdown(2_000L);
        }
    }
}
