package cn.net.rms.confluxmap.core.predict;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.pyramid.InputEpochs;
import cn.net.rms.confluxmap.core.pyramid.PredictedAdmission;
import cn.net.rms.confluxmap.core.pyramid.PredictedTileSource;
import cn.net.rms.confluxmap.core.pyramid.TileNode;
import cn.net.rms.confluxmap.core.pyramid.TilePyramid;
import cn.net.rms.confluxmap.core.pyramid.TileScheduler;
import cn.net.rms.confluxmap.core.pyramid.UploadMailbox;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.TileService;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/**
 * The staged composition's party guard: a registered wave group whose members are not all
 * dispatched members of one live wave can never assemble its exact-size barrier, because the
 * missing member is composing outside the wave - or already finished before the registration
 * existed. That mismatch is the mechanism behind the gated-gametest viewport-load stall: a
 * refused {@code requestWave} fell back to per-member requests, the fallback members located
 * the registration and waited on a 6-party barrier whose sixth member had settled solo, five
 * worker slots leaked, and every later wave starved on {@code fits}. The guard dissolves the
 * unattendable composer at compose start and runs the tile single-shot instead.
 */
class PredictedTileSourcePartyGuardTest {
    private static final DimensionId DIM = DimensionId.OVERWORLD;
    private static final WorldIdentity WORLD = WorldIdentity.singleplayer("party-guard-test");

    private static boolean awaitTrue(final BooleanSupplier condition, final long timeoutMs)
            throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            Thread.sleep(5);
        }
        return true;
    }

    @Test
    void aStagedPartyWithoutItsWholeDispatchComposesSoloInsteadOfHanging() throws Exception {
        final SessionGuard sessionGuard = new SessionGuard();
        sessionGuard.begin(WORLD, DIM);
        final MapExecutors executors = new MapExecutors(4);
        final TileService uploads = new TileService(
            new MapWorldService(), executors, new ConfluxConfig(), new DaylightModel()
        );
        final PredictionState state = new PredictionState();
        state.setPresets(WorldPreset.FLAT, WorldPreset.DEFAULT);
        state.setFlatBaseline(new FlatBaseline(1, 63, SurfaceKind.LAND.ordinal(), 11, 0));
        final TilePyramid pyramid = new TilePyramid(
            new TileScheduler(executors, uploads.uploadQueue()), new InputEpochs()
        );
        pyramid.bindUploads(uploads.uploadQueue());
        final Set<TileKey> settled = new HashSet<>();
        final PredictedTileSource source = new PredictedTileSource(
            sessionGuard, state, executors, () -> 0L, uploads.realCoverageMask(),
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
                    settled.add(key);
                    pyramid.flushPendingStaged();
                }

                @Override
                public void waveMemberFaulted(final WaveComposer composer) {
                    if (composer != null) {
                        composer.dissolve();
                    }
                }

                @Override
                public WaveComposer buildWave(
                    final int size,
                    final BooleanSupplier expired,
                    final int lod,
                    final int[] tileOriginX,
                    final int[] tileOriginZ
                ) {
                    return new WaveComposer(
                        size, expired, new RecordingWaveSampler(), 0L, 1, false, lod,
                        tileOriginX, tileOriginZ, null
                    );
                }

                @Override
                public void noteWaveAdmissionForTest(final int size) {
                }
            },
            () -> null,
            () -> null
        );
        source.bindAdmission(new PredictedAdmission());
        pyramid.attachSource(source);
        source.bindPyramid(pyramid);

        try {
            // One registered six-member group; only five members are ever dispatched, and as
            // singles - the shape a refused requestWave's fallback produces when one member got
            // work in the race (here: the sixth already composed and settled before staging).
            final List<TileNode> members = new ArrayList<>();
            final List<TileKey> keys = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                final TileKey waveKey = new TileKey(WORLD, DIM, "surface!pred", 1, 10 + i, 0);
                keys.add(waveKey);
                members.add(new TileNode(waveKey));
            }
            source.stageWave(members);
            for (int i = 1; i < 6; i++) {
                pyramid.requestTile(keys.get(i));
            }

            assertTrue(awaitTrue(pyramid::isIdleForTest, 10_000),
                "the five dispatched members must settle; the unguarded party hangs on a "
                    + "barrier whose sixth member never attends");
            assertEquals(Set.copyOf(keys.subList(1, 6)), settled,
                "exactly the five dispatched members composed, each solo");
            assertEquals(0, pyramid.sameWaveInFlight(keys),
                "nothing may read as a live wave once the work settled");
        } finally {
            executors.shutdown(5000);
        }
    }
}
