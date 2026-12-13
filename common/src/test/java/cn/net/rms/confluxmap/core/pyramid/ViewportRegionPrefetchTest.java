package cn.net.rms.confluxmap.core.pyramid;

import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.cache.RegionDiskCache;
import cn.net.rms.confluxmap.core.cache.RegionFileCodec;
import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.WorldStorageMigration;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.TileService;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.apache.logging.log4j.LogManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ViewportRegionPrefetchTest {

    /**
     * Once the cursor has walked a viewport's total, only a changed rect restarts the traversal:
     * without the reset every later offer dead-ends on {@code cursor >= total} and a panned-in
     * viewport never reaches the disk cache.
     */
    @Test
    void aTranslatedViewportRestartsTheRegionTraversal(@TempDir final Path tempDir) throws Exception {
        final CacheFixture fixture = new CacheFixture(tempDir, "prefetch-cursor-test");
        try {
            for (int regionZ = 0; regionZ < 2; regionZ++) {
                for (int regionX = 2; regionX < 4; regionX++) {
                    writeRegion(tempDir, fixture.session, regionX, regionZ);
                }
            }
            final ViewportRegionPrefetch prefetch = new ViewportRegionPrefetch(() -> fixture.cache);

            // One offer covers the whole first viewport (4 regions against the 128-offer cap).
            prefetch.offer(rect(MapLayer.Type.SURFACE, 0, 0, 1, 0, 1));
            prefetch.offer(rect(MapLayer.Type.SURFACE, 0, 2, 3, 0, 1));

            final List<TileService.RegionUnit> panned = regions(2, 4, 0, 2);
            assertTrue(
                awaitStored(fixture.mapWorlds.current(), panned, prefetch,
                    rect(MapLayer.Type.SURFACE, 0, 2, 3, 0, 1)),
                () -> "translated viewport's regions were never offered: "
                    + missing(fixture.mapWorlds.current(), panned)
            );
        } finally {
            fixture.close();
        }
    }

    /**
     * A rect different from the one the cursor is traversing restarts the traversal from the
     * first region: a cursor already past the new rect's whole traversal must not dead-end
     * every later offer on the {@code cursor >= total} early-out.
     */
    @Test
    void aDifferentRectRestartsTheTraversalFromTheFirstRegion(@TempDir final Path tempDir)
            throws Exception {
        final CacheFixture fixture = new CacheFixture(tempDir, "prefetch-rect-change-test");
        try {
            final ViewportRegionPrefetch prefetch = new ViewportRegionPrefetch(() -> fixture.cache);
            // Nine by eight tiles span 72 regions; one offer accepts at most the disk queue's
            // pending cap (64), so the traversal of this rect stops partway at cursor 64.
            prefetch.offer(rect(MapLayer.Type.SURFACE, 0, 0, 8, 0, 7));

            final List<TileService.RegionUnit> panned = List.of(
                new TileService.RegionUnit(20, 0),
                new TileService.RegionUnit(21, 0),
                new TileService.RegionUnit(20, 1),
                new TileService.RegionUnit(21, 1)
            );
            for (final TileService.RegionUnit region : panned) {
                writeRegion(tempDir, fixture.session, region.x(), region.z());
            }
            assertTrue(
                awaitStored(fixture.mapWorlds.current(), panned, prefetch,
                    rect(MapLayer.Type.SURFACE, 0, 20, 21, 0, 1)),
                () -> "a different rect must restart the traversal from its first region: "
                    + missing(fixture.mapWorlds.current(), panned)
            );
        } finally {
            fixture.close();
        }
    }

    /**
     * Re-offering the rect the cursor is already traversing continues past the accepted prefix
     * instead of walking it again: the tail of a viewport larger than the acceptance caps must
     * still be reached on later offers of the same rect.
     */
    @Test
    void reofferingTheSameRectContinuesPastTheAcceptedPrefix(@TempDir final Path tempDir)
            throws Exception {
        final CacheFixture fixture = new CacheFixture(tempDir, "prefetch-cursor-continue-test");
        try {
            final ViewportRegionPrefetch prefetch = new ViewportRegionPrefetch(() -> fixture.cache);
            // Twelve by twelve tiles span 144 regions; the first offer accepts 64 and the
            // second another 64, so the last 16 only reach the disk queue on a third offer
            // that continued from the cursor instead of restarting it.
            final ViewportRegionPrefetch.LayerViewportRect viewport =
                rect(MapLayer.Type.SURFACE, 0, 0, 11, 0, 11);
            prefetch.offer(viewport);

            final List<TileService.RegionUnit> tail = new ArrayList<>();
            for (int regionZ = 10; regionZ <= 11; regionZ++) {
                for (int regionX = 8; regionX <= 11; regionX++) {
                    writeRegion(tempDir, fixture.session, regionX, regionZ);
                    tail.add(new TileService.RegionUnit(regionX, regionZ));
                }
            }
            assertTrue(
                awaitStored(fixture.mapWorlds.current(), tail, prefetch, viewport),
                () -> "re-offers of the same rect must continue past the accepted prefix: "
                    + missing(fixture.mapWorlds.current(), tail)
            );
        } finally {
            fixture.close();
        }
    }

    private static ViewportRegionPrefetch.LayerViewportRect rect(
        final MapLayer.Type layerType,
        final int lod,
        final int minTileX,
        final int maxTileX,
        final int minTileZ,
        final int maxTileZ
    ) {
        return new ViewportRegionPrefetch.LayerViewportRect(
            layerType, lod, minTileX, maxTileX, minTileZ, maxTileZ
        );
    }

    /** Row-major LOD-0 regions of the tile span {@code [minX, maxX) x [minZ, maxZ)}. */
    private static List<TileService.RegionUnit> regions(
        final int minX, final int maxX, final int minZ, final int maxZ
    ) {
        final List<TileService.RegionUnit> regions = new ArrayList<>();
        for (int regionZ = minZ; regionZ < maxZ; regionZ++) {
            for (int regionX = minX; regionX < maxX; regionX++) {
                regions.add(new TileService.RegionUnit(regionX, regionZ));
            }
        }
        return regions;
    }

    /**
     * Keeps offering the viewport the way a rendered frame would - the bounded disk queue
     * refuses while its pending reads are full - until every region has merged into the
     * world's store, or the deadline passes.
     */
    private static boolean awaitStored(
        final MapWorld world,
        final List<TileService.RegionUnit> expected,
        final ViewportRegionPrefetch prefetch,
        final ViewportRegionPrefetch.LayerViewportRect viewport
    ) throws InterruptedException {
        final long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (allStored(world, expected)) {
                return true;
            }
            prefetch.offer(viewport);
            Thread.sleep(10L);
        }
        return false;
    }

    private static boolean allStored(final MapWorld world, final List<TileService.RegionUnit> regions) {
        for (final TileService.RegionUnit region : regions) {
            if (world.store(MapLayer.SURFACE).region(region.x(), region.z()) == null) {
                return false;
            }
        }
        return true;
    }

    private static List<TileService.RegionUnit> missing(
        final MapWorld world, final List<TileService.RegionUnit> regions
    ) {
        final List<TileService.RegionUnit> gap = new ArrayList<>();
        for (final TileService.RegionUnit region : regions) {
            if (world.store(MapLayer.SURFACE).region(region.x(), region.z()) == null) {
                gap.add(region);
            }
        }
        return gap;
    }

    private static void writeRegion(
        final Path root,
        final SessionGuard.Session session,
        final int regionX,
        final int regionZ
    ) throws IOException {
        final byte[] source = new byte[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        source[0] = (byte) SampleSource.REAL_CACHED.ordinal();
        final short[] surfaceY = new short[RegionFileCodec.COLUMN_COUNT];
        final byte[] fluidDepth = new byte[RegionFileCodec.COLUMN_COUNT];
        final byte[] kind = new byte[RegionFileCodec.COLUMN_COUNT];
        java.util.Arrays.fill(kind, (byte) SurfaceKind.LAND.ordinal());
        final RegionFileCodec.RegionData data = new RegionFileCodec.RegionData(
            regionX,
            regionZ,
            1L,
            source,
            new int[RegionFileCodec.CHUNK_TABLE_ENTRIES],
            surfaceY,
            fluidDepth,
            kind,
            new String[RegionFileCodec.COLUMN_COUNT],
            new int[RegionFileCodec.COLUMN_COUNT],
            new int[RegionFileCodec.COLUMN_COUNT],
            new int[RegionFileCodec.COLUMN_COUNT],
            new byte[RegionFileCodec.COLUMN_COUNT]
        );
        final Path file = WorldStorageMigration.directory(
            root, session.world(), LogManager.getLogger("ViewportRegionPrefetchTest")
        ).resolve(session.dimension().fileName()).resolve(MapLayer.SURFACE.cacheId())
            .resolve("r." + regionX + "." + regionZ + ".cfr");
        Files.createDirectories(file.getParent());
        try (OutputStream out = Files.newOutputStream(file)) {
            RegionFileCodec.encode(out, MapLayer.Type.SURFACE.ordinal(), data);
        }
    }

    /** Session, live world, and the disk cache over a temp dir, sharing one executor pool. */
    private static final class CacheFixture {
        final SessionGuard.Session session;
        final MapWorldService mapWorlds;
        final MapExecutors executors;
        final TileService tiles;
        final RegionDiskCache cache;

        CacheFixture(final Path tempDir, final String worldId) {
            session = new SessionGuard.Session(
                1L, new WorldIdentity("local", worldId), DimensionId.OVERWORLD
            );
            mapWorlds = new MapWorldService();
            mapWorlds.switchSession(session);
            executors = new MapExecutors();
            tiles = new TileService(mapWorlds, executors, new ConfluxConfig(), new DaylightModel());
            cache = new RegionDiskCache(
                tempDir, session, mapWorlds, executors, tiles,
                LogManager.getLogger("ViewportRegionPrefetchTest")
            );
        }

        void close() {
            executors.shutdown(1_000L);
        }
    }
}
