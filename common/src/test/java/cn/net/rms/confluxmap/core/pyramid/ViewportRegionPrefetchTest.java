package cn.net.rms.confluxmap.core.pyramid;

import static org.junit.jupiter.api.Assertions.assertNotNull;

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
        final MapExecutors executors = new MapExecutors();
        try {
            final SessionGuard.Session session = new SessionGuard.Session(
                1L, new WorldIdentity("local", "prefetch-cursor-test"), DimensionId.OVERWORLD
            );
            final MapWorldService mapWorlds = new MapWorldService();
            mapWorlds.switchSession(session);
            final TileService tiles = new TileService(
                mapWorlds, executors, new ConfluxConfig(), new DaylightModel()
            );
            final RegionDiskCache cache = new RegionDiskCache(
                tempDir, session, mapWorlds, executors, tiles,
                LogManager.getLogger("ViewportRegionPrefetchTest")
            );
            for (int regionZ = 0; regionZ < 2; regionZ++) {
                for (int regionX = 2; regionX < 4; regionX++) {
                    writeRegion(tempDir, session, regionX, regionZ);
                }
            }
            final ViewportRegionPrefetch prefetch = new ViewportRegionPrefetch(() -> cache);

            // One offer covers the whole first viewport (4 regions against the 128-offer cap).
            prefetch.offer(new ViewportRegionPrefetch.ViewportRect(MapLayer.Type.SURFACE, 0, 0, 1, 0, 1));
            prefetch.offer(new ViewportRegionPrefetch.ViewportRect(MapLayer.Type.SURFACE, 0, 2, 3, 0, 1));

            awaitPannedRegions(mapWorlds.current());
        } finally {
            executors.shutdown(1_000L);
        }
    }

    private static void awaitPannedRegions(final MapWorld world) throws InterruptedException {
        final long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            boolean complete = true;
            for (int regionZ = 0; regionZ < 2; regionZ++) {
                for (int regionX = 2; regionX < 4; regionX++) {
                    complete &= world.store(MapLayer.SURFACE).region(regionX, regionZ) != null;
                }
            }
            if (complete) {
                return;
            }
            Thread.sleep(10L);
        }
        throw new AssertionError(
            "translated viewport's regions were never offered: a viewport change must reset the cursor"
        );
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
}
