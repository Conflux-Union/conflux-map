package cn.net.rms.confluxmap.core.tile;

import static org.junit.jupiter.api.Assertions.assertEquals;

import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The two rendering surfaces publish viewports into the same composer, and neither publish
 * may evict the other's demand: the fullscreen map opening must not stop the minimap's tiles
 * from recomposing on capture, and the minimap must keep working while a coarse fullscreen
 * window is published. This is the multi-consumer demand seam (the plan's root cause 6).
 */
class TileServiceConsumerViewportTest {
    @Test
    void twoSurfacesGetIndependentViewports() throws InterruptedException {
        final Fixture fixture = new Fixture();
        try {
            // The fullscreen map publishes a LOD2 window; the minimap, its own LOD0 window.
            fixture.tiles.setViewport("fullscreen", MapLayer.SURFACE, 2, 0, 1, 0, 1);
            fixture.tiles.setViewport("minimap", MapLayer.SURFACE, 0, 4, 5, 4, 5);
            final TileKey coarse = fixture.key(2, 0, 0);
            final TileKey fine = fixture.key(0, 4, 4);
            fixture.tiles.requestTile(coarse);
            fixture.tiles.requestTile(fine);
            fixture.settle();

            // Chunks arrive under both viewports; both surfaces' tiles must recompose.
            fixture.tiles.markChunkStored(1L, DimensionId.OVERWORLD, MapLayer.SURFACE, 8, 8);
            fixture.tiles.markChunkStored(
                1L, DimensionId.OVERWORLD, MapLayer.SURFACE, 4 * 16 + 8, 4 * 16 + 8
            );

            assertEquals(
                Set.of(coarse, fine),
                fixture.drainKeys(2),
                "a capture under one surface's viewport must not drop the other surface's tile"
            );
        } finally {
            fixture.close();
        }
    }

    private static final class Fixture {
        private final SessionGuard.Session session = new SessionGuard.Session(
            1L, new WorldIdentity("local", "consumers"), DimensionId.OVERWORLD
        );
        private final MapExecutors executors = new MapExecutors();
        private final TileService tiles;

        private Fixture() {
            final MapWorldService worlds = new MapWorldService();
            worlds.switchSession(session);
            tiles = new TileService(worlds, executors, new ConfluxConfig(), new DaylightModel());
        }

        private TileKey key(final int lod, final int tileX, final int tileZ) {
            return new TileKey(
                session.world(), session.dimension(), MapLayer.SURFACE.cacheId(), lod, tileX, tileZ
            );
        }

        private void settle() throws InterruptedException {
            int idle = 0;
            while (idle < 3) {
                Thread.sleep(20L);
                idle = tiles.drainUploads(64).isEmpty() ? idle + 1 : 0;
            }
        }

        private Set<TileKey> drainKeys(final int count) throws InterruptedException {
            final Set<TileKey> keys = new HashSet<>();
            final long deadline = System.nanoTime() + 5_000_000_000L;
            while (System.nanoTime() < deadline && keys.size() < count) {
                for (final TileUpdate update : tiles.drainUploads(64)) {
                    keys.add(update.key());
                }
                Thread.sleep(10L);
            }
            return keys;
        }

        private void close() {
            executors.shutdown(1000L);
        }
    }
}
