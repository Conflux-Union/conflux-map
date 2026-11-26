package cn.net.rms.confluxmap.core.predict;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.color.MapColorStyle;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.net.PatchCodec;
import cn.net.rms.confluxmap.core.net.Proto;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.TileService;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import cn.net.rms.confluxmap.core.util.ChunkViewport;
import cn.net.rms.confluxmap.nativepredict.McVersions;
import cn.net.rms.confluxmap.nativepredict.NativeLib;
import cn.net.rms.confluxmap.nativepredict.PredictorVersion;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The per-event invalidation contract of plan §3.4 (Task 2.10): real-coverage and authority
 * events mark stale without deleting any plane, a correction invalidates exactly its tile and
 * ancestors, the lower-LOD reduce writes the derived plane only and never enqueues an update
 * (I6), and a presentation bump leaves both caches byte-identical while requeueing shading.
 */
class PredictionInvalidationRulesTest {
    private static final DimensionId DIM = DimensionId.OVERWORLD;
    private static final WorldIdentity WORLD = WorldIdentity.singleplayer("prediction-invalidation-rules-test");

    private static TileKey predKey(final int lod, final int tileX, final int tileZ) {
        return new TileKey(WORLD, DIM, "surface!pred", lod, tileX, tileZ);
    }

    /** One committed land sample - the smallest patch that gives a tile server state. */
    private static PatchCodec.Patch oneLandSample() {
        return new PatchCodec.Patch(List.of(new PatchCodec.Sample(
            0, 4, 80, SurfaceKind.LAND.ordinal(), 12, 0
        )));
    }

    private static SessionGuard.Session beginSession(
        final SessionGuard sessionGuard,
        final MapWorldService worlds
    ) {
        final SessionGuard.Session session = sessionGuard.begin(WORLD, DIM);
        worlds.switchSession(session);
        return session;
    }

    private record FlatHarness(
        PredictionTileService service,
        TileService uploads,
        MapExecutors executors
    ) {
    }

    /** The superflat harness the queue-discipline tests use; no native library involved. */
    private static FlatHarness newFlatHarness(final SessionGuard sessionGuard, final MapWorldService worlds) {
        final MapExecutors executors = new MapExecutors();
        final TileService uploads = new TileService(
            worlds, executors, new ConfluxConfig(), new DaylightModel()
        );
        final PredictionState state = new PredictionState();
        state.setPresets(WorldPreset.FLAT, WorldPreset.DEFAULT);
        state.setFlatBaseline(new FlatBaseline(1, 63, SurfaceKind.LAND.ordinal(), 11, 0));
        final PredictionTileService service = new PredictionTileService(sessionGuard, state, executors, uploads);
        return new FlatHarness(service, uploads, executors);
    }

    private record WaveHarness(PredictionTileService service, RecordingWaveSampler sampler) {
    }

    /** Same recipe as {@code PredictionTileServiceTest.newWaveHarness}: seeded, sampler faked. */
    private static WaveHarness newNativeHarness(
        final SessionGuard sessionGuard,
        final MapExecutors executors,
        final TileService uploads
    ) {
        final PredictionState state = new PredictionState();
        state.setPresets(WorldPreset.DEFAULT, WorldPreset.DEFAULT);
        state.setSeed(146008555L, McVersions.toCubiomes("1.17").orElseThrow());
        final PredictionTileService service = new PredictionTileService(sessionGuard, state, executors, uploads);
        final RecordingWaveSampler sampler = new RecordingWaveSampler();
        service.waveSamplerFactoryForTest = (mcVersion, seed, nativeDim, flags) -> sampler;
        return new WaveHarness(service, sampler);
    }

    private static int sampledCalls(final RecordingWaveSampler sampler) {
        return sampler.perTileCalls.size() + sampler.batchCalls.size();
    }

    private static void awaitIdle(final PredictionTileService service) throws InterruptedException {
        awaitIdle(service, 2000L);
    }

    private static void awaitIdle(final PredictionTileService service, final long timeoutMillis)
        throws InterruptedException {
        final long deadline = System.currentTimeMillis() + timeoutMillis;
        while (!service.isIdleForTest() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(service.isIdleForTest(), "prediction tile service never drained its queue in time");
    }

    private static Set<TileKey> drainedKeys(final TileService uploads) {
        return uploads.drainUploads(64).stream().map(TileUpdate::key).collect(Collectors.toSet());
    }

    /**
     * A real-coverage event (local exploration stores a chunk) must leave every derived entry
     * in place - the recompose re-shades through the cached planes instead of paying the plane
     * rebuild again (§3.5: re-composition never deletes a plane). Both chain entries are alive
     * at once because compositions invalidate only their own coarser ancestors as they land.
     */
    @Test
    void coverageChangeKeepsMipAndAncestors() throws InterruptedException {
        final SessionGuard sessionGuard = new SessionGuard();
        final MapWorldService worlds = new MapWorldService();
        final SessionGuard.Session session = beginSession(sessionGuard, worlds);
        final FlatHarness harness = newFlatHarness(sessionGuard, worlds);
        try {
            final TileKey finer = predKey(1, 0, 0);
            final TileKey coarser = predKey(2, 0, 0);
            harness.service().setViewport(DIM, 1, 0, 0, 0, 0);
            harness.service().requestTile(finer);
            awaitIdle(harness.service());
            harness.uploads().drainUploads(64);
            harness.service().setViewport(DIM, 2, 0, 0, 0, 0);
            harness.service().requestTile(coarser);
            awaitIdle(harness.service());
            harness.uploads().drainUploads(64);

            final Object finerEntry = harness.service().mipEntryForTest(finer);
            final Object coarserEntry = harness.service().mipEntryForTest(coarser);
            assertNotNull(finerEntry, "setup: the finer tile holds a derived entry");
            assertNotNull(coarserEntry, "setup: the coarser tile holds a derived entry");

            harness.uploads().markChunksStored(
                session.token(), DIM, MapLayer.SURFACE, List.of(new TileService.RegionUnit(0, 0))
            );
            awaitIdle(harness.service());
            harness.uploads().drainUploads(64);

            assertSame(finerEntry, harness.service().mipEntryForTest(finer),
                "a real-coverage event must not remove the out-of-viewport chain entry");
            assertSame(coarserEntry, harness.service().mipEntryForTest(coarser),
                "a real-coverage event must not remove the in-viewport chain entry");
        } finally {
            harness.executors().shutdown(2000L);
        }
    }

    /**
     * Pins the surviving correction rule (§3.4): a correction patch invalidates exactly the
     * patched tile and its ancestors on the derived plane, while the sample plane and every
     * other chain stay untouched.
     */
    @Test
    void correctionChangeInvalidatesOnlyThatTileAndAncestors(@TempDir final Path tempDir)
        throws InterruptedException {
        Assumptions.assumeTrue(NativeLib.initForTests(), "native prediction library unavailable on this platform");
        final SessionGuard sessionGuard = new SessionGuard();
        sessionGuard.begin(WORLD, DIM);
        final MapExecutors executors = new MapExecutors(4);
        final TileService uploads = new TileService(
            new MapWorldService(), executors, new ConfluxConfig(), new DaylightModel()
        );
        final WaveHarness harness = newNativeHarness(sessionGuard, executors, uploads);
        harness.service().bindCorrectionStore(new CorrectionStore(tempDir));

        try {
            // The target chain composed fine-to-coarse so lod0..lod2 coexist; the unrelated
            // tile sits at (4, 0), whose ancestor chain never overlaps (0, 0)'s entries.
            final TileKey target = predKey(0, 0, 0);
            final TileKey parent = predKey(1, 0, 0);
            final TileKey grandparent = predKey(2, 0, 0);
            final TileKey unrelated = predKey(0, 4, 0);
            harness.service().setViewport(DIM, 0, 0, 0, 0, 0);
            harness.service().requestTile(target);
            awaitIdle(harness.service());
            uploads.drainUploads(64);
            harness.service().setViewport(DIM, 1, 0, 0, 0, 0);
            harness.service().requestTile(parent);
            awaitIdle(harness.service());
            uploads.drainUploads(64);
            harness.service().setViewport(DIM, 2, 0, 0, 0, 0);
            harness.service().requestTile(grandparent);
            awaitIdle(harness.service());
            uploads.drainUploads(64);
            harness.service().setViewport(DIM, 0, 4, 4, 0, 0);
            harness.service().requestTile(unrelated);
            awaitIdle(harness.service());
            uploads.drainUploads(64);

            final Object targetEntry = harness.service().mipEntryForTest(target);
            final Object parentEntry = harness.service().mipEntryForTest(parent);
            final Object grandparentEntry = harness.service().mipEntryForTest(grandparent);
            final Object unrelatedEntry = harness.service().mipEntryForTest(unrelated);
            assertNotNull(targetEntry, "setup: the target holds a derived entry");
            assertNotNull(parentEntry, "setup: the parent holds a derived entry");
            assertNotNull(grandparentEntry, "setup: the grandparent holds a derived entry");
            assertNotNull(unrelatedEntry, "setup: the unrelated tile holds a derived entry");
            assertEquals(4, harness.service().baselineCacheSizeForTest(),
                "setup: every composed tile holds sample planes");
            final int samplesBefore = sampledCalls(harness.sampler());

            assertTrue(harness.service().applyCorrection(
                new CorrectionStore.Key(DIM.toString(), 0, 0, 0),
                1L,
                new byte[Proto.PATCH_PRESENCE_BYTES],
                oneLandSample(),
                Proto.PATCH_MODE_RESIDUAL,
                PredictorVersion.full(),
                System.currentTimeMillis()
            ), "the correction must reach the store");
            awaitIdle(harness.service());
            uploads.drainUploads(64);

            assertNotNull(harness.service().mipEntryForTest(target),
                "the patched tile recomposes and holds a fresh derived entry");
            assertNotSame(targetEntry, harness.service().mipEntryForTest(target),
                "the patched tile's old derived entry must be gone, not reused");
            assertNull(harness.service().mipEntryForTest(parent),
                "a correction invalidates the tile's parent entry");
            assertNull(harness.service().mipEntryForTest(grandparent),
                "a correction invalidates the tile's grandparent entry");
            assertSame(unrelatedEntry, harness.service().mipEntryForTest(unrelated),
                "a correction must not touch another chain's derived entry");
            assertEquals(4, harness.service().baselineCacheSizeForTest(),
                "the sample plane is untouched by a correction");
            assertEquals(samplesBefore, sampledCalls(harness.sampler()),
                "the recompose must rebuild from the sample planes, not sample again");
        } finally {
            executors.shutdown(2000L);
        }
    }

    /**
     * I6: the lower-LOD reduce finishes writing the derived plane and never enqueues an
     * update - the reduced parent's GPU texture arrives through the pyramid's scheduled
     * compose, whose commit carries the relight data the old direct enqueue dropped.
     */
    @Test
    void reduceNeverUploads(@TempDir final Path tempDir) throws InterruptedException {
        final long nowMillis = 20_000L;
        final SessionGuard sessionGuard = new SessionGuard();
        final SessionGuard.Session session = sessionGuard.begin(WORLD, DIM);
        final CorrectionStore writer = new CorrectionStore(tempDir);
        writer.onSessionChanged(session);
        for (int tileZ = 0; tileZ < 16; tileZ++) {
            for (int tileX = 0; tileX < 16; tileX++) {
                assertTrue(writer.apply(
                    new CorrectionStore.Key(DIM.toString(), 0, tileX, tileZ),
                    1L,
                    new byte[Proto.PATCH_PRESENCE_BYTES],
                    new PatchCodec.Patch(List.of()),
                    Proto.PATCH_MODE_RESIDUAL,
                    PredictorVersion.full(),
                    nowMillis
                ), "the persisted lod0 corrections must land");
            }
        }
        writer.flush();

        final MapExecutors executors = new MapExecutors();
        final DaylightModel daylight = new DaylightModel();
        final TileService uploads = new TileService(
            new MapWorldService(), executors, new ConfluxConfig(), daylight
        );
        final PredictionState state = new PredictionState();
        state.setPresets(WorldPreset.FLAT, WorldPreset.DEFAULT);
        state.setFlatBaseline(new FlatBaseline(1, 63, SurfaceKind.LAND.ordinal(), 11, 0));
        final PredictionTileService service = new PredictionTileService(
            sessionGuard, state, executors, uploads, () -> nowMillis
        );
        // A bound model makes every compose commit carry relight data; the bare reduce
        // enqueue this test forbids never does.
        service.bindDaylightModel(daylight);
        final CorrectionStore reopened = new CorrectionStore(tempDir);
        reopened.onSessionChanged(session);
        service.bindCorrectionStore(reopened);

        try {
            assertEquals(
                PredictionTileService.LowerCoverageState.PENDING,
                service.prepareFreshLowerCoverage(DIM, 4, 0, 0, nowMillis)
            );

            // The reduce commits the derived plane, then the pyramid schedules the parent
            // compose (the markDirty rework); wait for that compose's update rather than for
            // the reduce queues alone - the reduce is idle a moment before its compose starts.
            TileUpdate reduced = null;
            final long deadline = System.currentTimeMillis() + 20_000L;
            while (reduced == null && System.currentTimeMillis() < deadline) {
                for (final TileUpdate update : uploads.drainUploads(16)) {
                    if (update.key().lod() == 4) {
                        reduced = update;
                    }
                }
                if (reduced == null) {
                    Thread.sleep(10);
                }
            }
            assertNotNull(reduced,
                "the reduced parent must still reach the GPU, through the scheduled compose");
            assertNotNull(reduced.relight(),
                "the parent texture must arrive through a compose commit - the reduce itself must "
                    + "never enqueue an update, and a compose commit carries the relight data");
            awaitIdle(service, 20_000L);
            assertEquals(
                PredictionTileService.LowerCoverageState.READY,
                service.prepareFreshLowerCoverage(DIM, 4, 0, 0, nowMillis),
                "the reduce must finish writing the derived plane"
            );
            assertNotNull(service.mipEntryForTest(predKey(4, 0, 0)),
                "the reduce's derived-plane product must be resident");
        } finally {
            executors.shutdown(2000L);
        }
    }

    /**
     * §3.4: a player crossing chunks (the local-authority boundary moving) re-shades only the
     * nodes holding server state - a serverless tile's pixels do not depend on the boundary,
     * so the jitter must not recompose it nor mark it stale.
     */
    @Test
    void authorityJitterDoesNotRecomposeServerlessTiles(@TempDir final Path tempDir)
        throws InterruptedException {
        final SessionGuard sessionGuard = new SessionGuard();
        final MapWorldService worlds = new MapWorldService();
        beginSession(sessionGuard, worlds);
        final FlatHarness harness = newFlatHarness(sessionGuard, worlds);
        harness.service().bindCorrectionStore(new CorrectionStore(tempDir));

        try {
            final TileKey synced = predKey(0, 0, 0);
            final TileKey serverless = predKey(0, 1, 0);
            harness.service().setViewport(DIM, 0, 0, 1, 0, 1);
            harness.service().requestTile(synced);
            harness.service().requestTile(serverless);
            awaitIdle(harness.service());
            harness.uploads().drainUploads(64);

            assertTrue(harness.service().applyCorrection(
                new CorrectionStore.Key(DIM.toString(), 0, 0, 0),
                1L,
                new byte[Proto.PATCH_PRESENCE_BYTES],
                oneLandSample(),
                Proto.PATCH_MODE_RESIDUAL,
                PredictorVersion.full(),
                System.currentTimeMillis()
            ), "the correction must reach the store");
            awaitIdle(harness.service());
            harness.uploads().drainUploads(64);

            harness.uploads().setLocalAuthorityViewport(new ChunkViewport(2, 2, 0, 0));
            harness.service().refreshLiveCoverage();
            awaitIdle(harness.service());

            assertEquals(Set.of(synced), drainedKeys(harness.uploads()),
                "an authority-viewport change re-shades only the node with server state");
            assertTrue(harness.service().compositionCurrent(serverless),
                "a serverless tile must not go stale on authority jitter");
        } finally {
            harness.executors().shutdown(2000L);
        }
    }

    /**
     * D7: a presentation bump (the map color style here; gamma rides the same epochs) leaves
     * both caches byte-identical and requeues only shading - the next viewport anchor
     * recomposes the demanded node from the cached planes without sampling again.
     */
    @Test
    void presentationEpochKeepsCaches() throws InterruptedException {
        Assumptions.assumeTrue(NativeLib.initForTests(), "native prediction library unavailable on this platform");
        final SessionGuard sessionGuard = new SessionGuard();
        sessionGuard.begin(WORLD, DIM);
        final MapExecutors executors = new MapExecutors(4);
        final TileService uploads = new TileService(
            new MapWorldService(), executors, new ConfluxConfig(), new DaylightModel()
        );
        final WaveHarness harness = newNativeHarness(sessionGuard, executors, uploads);

        try {
            final TileKey key = predKey(2, 0, 0);
            harness.service().setViewport(DIM, 2, 0, 0, 0, 0);
            harness.service().requestTile(key);
            awaitIdle(harness.service(), 10_000L);
            uploads.drainUploads(64);

            final Object derivedBefore = harness.service().mipEntryForTest(key);
            assertNotNull(derivedBefore, "setup: the tile holds a derived entry");
            assertEquals(1, harness.service().baselineCacheSizeForTest(),
                "setup: the tile holds sample planes");
            final int samplesBefore = sampledCalls(harness.sampler());

            harness.service().setMapColorStyle(MapColorStyle.XAERO);
            assertSame(derivedBefore, harness.service().mipEntryForTest(key),
                "the derived plane must survive a presentation bump");
            assertEquals(1, harness.service().baselineCacheSizeForTest(),
                "the sample plane must survive a presentation bump");

            harness.service().setViewport(DIM, 2, 0, 0, 0, 0);
            awaitIdle(harness.service(), 10_000L);

            assertEquals(Set.of(key), drainedKeys(uploads),
                "the presentation bump must requeue shading for the demanded node");
            assertEquals(samplesBefore, sampledCalls(harness.sampler()),
                "the re-shade must come from the cached planes, not the sampler");
            assertSame(derivedBefore, harness.service().mipEntryForTest(key),
                "a re-shade must not republish the derived plane");
            assertEquals(1, harness.service().baselineCacheSizeForTest(),
                "a re-shade must not touch the sample plane");
        } finally {
            executors.shutdown(2000L);
        }
    }

    /**
     * The composition root's reload surface (Ruling R32): the manual reload path bumps the
     * style epoch even when the style value itself did not change - a re-shade, not an
     * identity clear - while a style write that reports no change must not reshade at all.
     */
    @Test
    void reloadPathBumpReshadesWithoutAValueChange() throws InterruptedException {
        Assumptions.assumeTrue(NativeLib.initForTests(), "native prediction library unavailable on this platform");
        final SessionGuard sessionGuard = new SessionGuard();
        sessionGuard.begin(WORLD, DIM);
        final MapExecutors executors = new MapExecutors(4);
        final TileService uploads = new TileService(
            new MapWorldService(), executors, new ConfluxConfig(), new DaylightModel()
        );
        final WaveHarness harness = newNativeHarness(sessionGuard, executors, uploads);

        try {
            final TileKey key = predKey(2, 0, 0);
            harness.service().setViewport(DIM, 2, 0, 0, 0, 0);
            harness.service().requestTile(key);
            awaitIdle(harness.service(), 10_000L);
            uploads.drainUploads(64);

            final Object derivedBefore = harness.service().mipEntryForTest(key);
            final int samplesBefore = sampledCalls(harness.sampler());

            // The config rows' guarded setter: an unchanged value reports no change.
            harness.service().setMapColorStyle(MapColorStyle.CONFLUX);
            harness.service().setViewport(DIM, 2, 0, 0, 0, 0);
            awaitIdle(harness.service(), 10_000L);
            assertEquals(Set.of(), drainedKeys(uploads),
                "a style write that changed nothing must not requeue shading");

            harness.service().bumpMapColorStyle();
            harness.service().setViewport(DIM, 2, 0, 0, 0, 0);
            awaitIdle(harness.service(), 10_000L);

            assertEquals(Set.of(key), drainedKeys(uploads),
                "the reload path's unconditional bump must requeue shading");
            assertEquals(samplesBefore, sampledCalls(harness.sampler()),
                "the re-shade must come from the cached planes, not the sampler");
            assertSame(derivedBefore, harness.service().mipEntryForTest(key),
                "the reload bump must keep the derived plane");
            assertEquals(1, harness.service().baselineCacheSizeForTest(),
                "the reload bump must keep the sample plane");
        } finally {
            executors.shutdown(2000L);
        }
    }

    /** The composition root's gamma surface (Ruling R32): a LIGHTING bump requeues shading. */
    @Test
    void lightingBumpReshadesFromCachedPlanes() throws InterruptedException {
        Assumptions.assumeTrue(NativeLib.initForTests(), "native prediction library unavailable on this platform");
        final SessionGuard sessionGuard = new SessionGuard();
        sessionGuard.begin(WORLD, DIM);
        final MapExecutors executors = new MapExecutors(4);
        final TileService uploads = new TileService(
            new MapWorldService(), executors, new ConfluxConfig(), new DaylightModel()
        );
        final WaveHarness harness = newNativeHarness(sessionGuard, executors, uploads);

        try {
            final TileKey key = predKey(2, 0, 0);
            harness.service().setViewport(DIM, 2, 0, 0, 0, 0);
            harness.service().requestTile(key);
            awaitIdle(harness.service(), 10_000L);
            uploads.drainUploads(64);

            final Object derivedBefore = harness.service().mipEntryForTest(key);
            final int samplesBefore = sampledCalls(harness.sampler());

            harness.service().bumpLighting();
            harness.service().setViewport(DIM, 2, 0, 0, 0, 0);
            awaitIdle(harness.service(), 10_000L);

            assertEquals(Set.of(key), drainedKeys(uploads),
                "the lighting bump must requeue shading for the demanded node");
            assertEquals(samplesBefore, sampledCalls(harness.sampler()),
                "the re-shade must come from the cached planes, not the sampler");
            assertSame(derivedBefore, harness.service().mipEntryForTest(key),
                "the lighting bump must keep the derived plane");
            assertEquals(1, harness.service().baselineCacheSizeForTest(),
                "the lighting bump must keep the sample plane");
        } finally {
            executors.shutdown(2000L);
        }
    }
}
