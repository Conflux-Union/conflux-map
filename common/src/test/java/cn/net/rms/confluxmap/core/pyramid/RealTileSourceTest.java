package cn.net.rms.confluxmap.core.pyramid;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.predict.PredictedTileKeys;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The seams {@link RealTileSource} adds for the pyramid (serves/isCurrent/admission) plus the
 * demand-free direct compose path; the pixel-level behavior behind {@code composeDirect} stays
 * pinned by the eleven {@code TileService*Test} classes through the facade.
 */
class RealTileSourceTest {

    @Test
    void servesRealKeysOfTheCurrentSessionOnly() {
        final Fixture fx = new Fixture();
        try {
            final TileKey real = fx.key(MapLayer.SURFACE.cacheId());
            assertTrue(fx.source.serves(real), "a real key of the current session is served");
            assertFalse(
                fx.source.serves(PredictedTileKeys.toPredicted(real)),
                "predicted keys belong to the prediction plane"
            );
            assertFalse(
                fx.source.serves(fx.keyOfOtherWorld(MapLayer.SURFACE.cacheId())),
                "a real key of another world is not served"
            );
        } finally {
            fx.shutdown();
        }
    }

    @Test
    void isCurrentMirrorsTheSessionIdentityOfTheNodeKey() {
        final Fixture fx = new Fixture();
        try {
            assertTrue(fx.source.isCurrent(new TileNode(fx.key(MapLayer.SURFACE.cacheId()))));
            assertFalse(
                fx.source.isCurrent(new TileNode(fx.keyOfOtherWorld(MapLayer.SURFACE.cacheId()))),
                "a node whose key belongs to another world is not current"
            );
        } finally {
            fx.shutdown();
        }
    }

    @Test
    void admissionReturnsTheBoundPolicy() {
        final Fixture fx = new Fixture();
        try {
            final RealAdmission bound = new RealAdmission();
            fx.source.bindAdmission(bound);
            assertSame(bound, fx.source.admission(), "admission() hands back the bound policy");
        } finally {
            fx.shutdown();
        }
    }

    @Test
    void composeDirectComposesAResidentLod0Region() {
        final Fixture fx = new Fixture();
        try {
            fx.world.put(MapLayer.SURFACE, fx.snapshot(0, 0), SampleSource.REAL_LIVE);
            final TileUpdate update = fx.source.composeDirect(
                fx.key(MapLayer.SURFACE.cacheId()), DirtyWork.full(fx.session.token()),
                false, 1f, 1f
            );
            assertNotNull(update);
            assertEquals(
                List.of(new TileUpdate.Rect(0, 0, RegionColumns.SIZE, RegionColumns.SIZE)),
                update.changed(),
                "a resident LOD0 region claims the full tile"
            );
            assertTrue(
                Arrays.stream(update.argbPixels()).anyMatch(p -> (p >>> 24) != 0),
                "LAND columns compose to opaque pixels"
            );
        } finally {
            fx.shutdown();
        }
    }

    @Test
    void composeDirectRefusesATileOfAnEndedSession() {
        final Fixture fx = new Fixture();
        try {
            fx.world.put(MapLayer.SURFACE, fx.snapshot(0, 0), SampleSource.REAL_LIVE);
            assertNull(
                fx.source.composeDirect(
                    fx.key(MapLayer.SURFACE.cacheId()), DirtyWork.full(fx.session.token() + 1L),
                    false, 1f, 1f
                ),
                "a stale token fails the session guard"
            );
        } finally {
            fx.shutdown();
        }
    }

    /** One live session over an in-memory world, the fixture every TileService test builds. */
    private static final class Fixture {
        final MapExecutors executors = new MapExecutors();
        final MapWorldService mapWorlds = new MapWorldService();
        final SessionGuard.Session session =
            new SessionGuard.Session(1L, new WorldIdentity("local", "world"), DimensionId.OVERWORLD);
        final MapWorld world;
        final RealTileSource source;

        Fixture() {
            mapWorlds.switchSession(session);
            world = mapWorlds.current();
            source = new RealTileSource(
                mapWorlds, executors, new ConfluxConfig(), new DaylightModel(), () -> null
            );
        }

        TileKey key(final String layerId) {
            return new TileKey(session.world(), session.dimension(), layerId, 0, 0, 0);
        }

        TileKey keyOfOtherWorld(final String layerId) {
            return new TileKey(
                new WorldIdentity("other", "world"), session.dimension(), layerId, 0, 0, 0
            );
        }

        ChunkSnapshot snapshot(final int chunkX, final int chunkZ) {
            final short[] surfaceY = new short[ChunkSnapshot.COLUMNS];
            final int[] baseArgb = new int[ChunkSnapshot.COLUMNS];
            final int[] tintArgb = new int[ChunkSnapshot.COLUMNS];
            final byte[] kind = new byte[ChunkSnapshot.COLUMNS];
            Arrays.fill(surfaceY, (short) 64);
            Arrays.fill(baseArgb, 0xFF609040);
            Arrays.fill(tintArgb, 0xFFFFFFFF);
            Arrays.fill(kind, (byte) SurfaceKind.LAND.ordinal());
            return new ChunkSnapshot(
                chunkX,
                chunkZ,
                1L,
                surfaceY,
                new String[ChunkSnapshot.COLUMNS],
                new byte[ChunkSnapshot.COLUMNS],
                baseArgb,
                tintArgb,
                new int[ChunkSnapshot.COLUMNS],
                kind,
                new byte[ChunkSnapshot.COLUMNS]
            );
        }

        void shutdown() {
            executors.shutdown(1000L);
        }
    }
}
