package cn.net.rms.confluxmap.core.pyramid;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.color.BiomeColorPalette;
import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.color.MapColorStyle;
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
import cn.net.rms.confluxmap.core.tile.BiomeTileKeys;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The seams {@link RealTileSource} adds for the pyramid (serves/isCurrent/admission), the
 * demand-free direct compose path, and which payload the pyramid-driven compose picks; the
 * pixel-level behavior behind {@code composeDirect} stays pinned by the
 * {@code TileService*Test} classes through the facade.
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
            assertTrue(fx.source.isCurrent(new TileNode<TileKey>(fx.key(MapLayer.SURFACE.cacheId()))));
            assertFalse(
                fx.source.isCurrent(new TileNode<TileKey>(fx.keyOfOtherWorld(MapLayer.SURFACE.cacheId()))),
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

    @Test
    void composeWithoutATextureComposesFullAndLeavesNoParkedPayload() {
        final Fixture fx = new Fixture();
        try {
            fx.world.put(MapLayer.SURFACE, fx.snapshot(0, 0), SampleSource.REAL_LIVE);
            final TileNode<TileKey> node = new TileNode<TileKey>(fx.key(MapLayer.SURFACE.cacheId()));
            node.gpu = false;
            fx.source.parkIncremental(
                node.key, DirtyWork.chunk(fx.session.token(), 0, 0, 0, 0)
            );
            final TileUpdate update = fx.source.compose(node);
            assertNull(
                update.payloadBounds(),
                "a textureless node accepts only a full compose, never a patch"
            );
            assertEquals(
                List.of(new TileUpdate.Rect(0, 0, RegionColumns.SIZE, RegionColumns.SIZE)),
                update.changed(),
                "the full tile is claimed"
            );
            assertNull(node.pendingWork, "the node must not reach commit as an incremental one");
            node.gpu = true;
            assertNull(
                fx.source.compose(node).payloadBounds(),
                "no parked payload survives the full compose for the next pass"
            );
        } finally {
            fx.shutdown();
        }
    }

    @Test
    void composeWithAResidentTextureStillUsesTheParkedPayload() {
        final Fixture fx = new Fixture();
        try {
            fx.world.put(MapLayer.SURFACE, fx.snapshot(0, 0), SampleSource.REAL_LIVE);
            final TileNode<TileKey> node = new TileNode<TileKey>(fx.key(MapLayer.SURFACE.cacheId()));
            node.gpu = true;
            final DirtyWork parked = DirtyWork.chunk(fx.session.token(), 0, 0, 0, 0);
            fx.source.parkIncremental(node.key, parked);
            final TileUpdate update = fx.source.compose(node);
            assertNotNull(
                update.payloadBounds(), "a resident texture composes the parked patch"
            );
            assertEquals(
                List.of(new TileUpdate.Rect(0, 0, 17, 17)),
                update.changed(),
                "the parked chunk claim drives the composed rect"
            );
            assertEquals(17 * 17, update.argbPixels().length, "the patch plane is packed");
            assertSame(parked, node.pendingWork, "the payload rides the node into commit");
        } finally {
            fx.shutdown();
        }
    }

    @Test
    void packedEdgePatchesMatchFullTilesAcrossStyleAndBiomeSwitches() {
        final Fixture fx = new Fixture();
        try {
            final ChunkSnapshot chunk = fx.snapshot(15, 7);
            final int[] xaeroBase = new int[ChunkSnapshot.COLUMNS];
            Arrays.fill(xaeroBase, 0xFF1349C2);
            for (int i = 0; i < ChunkSnapshot.COLUMNS; i++) {
                chunk.light[i] = (byte) (i % 16);
                chunk.biomeId[i] = i < 128 ? "minecraft:plains" : "minecraft:snowy_plains";
            }
            fx.world.put(MapLayer.SURFACE, new ChunkSnapshot(
                15, 7, 1L, 1L, chunk.surfaceY, chunk.biomeId, chunk.fluidDepth, chunk.baseArgb,
                xaeroBase, chunk.tintArgb, chunk.overlayArgb, chunk.overlayArgb, chunk.kind, chunk.light
            ), SampleSource.REAL_LIVE);
            final TileKey terrain = fx.key(MapLayer.SURFACE.cacheId());
            final DirtyWork patch = DirtyWork.chunk(1L, 15, 7, 0, 0);
            final ConfluxConfig config = new ConfluxConfig();
            final RealTileSource source = new RealTileSource(fx.mapWorlds, config, new DaylightModel());
            for (final MapColorStyle style : MapColorStyle.values()) {
                config.mapColorStyle = style;
                final TileUpdate full = source.composeDirect(terrain, DirtyWork.full(1L), true, 0.4f, 0.2f);
                final TileUpdate biomes = source.composeDirect(BiomeTileKeys.toBiome(terrain), patch, true, 0.4f, 0.2f);
                assertNull(biomes.relight());
                assertEquals(BiomeColorPalette.color("minecraft:snowy_plains"), biomes.pixelAt(255, 127));
                final TileUpdate partial = source.composeDirect(terrain, patch, true, 0.4f, 0.2f);
                assertEquals(new TileUpdate.Rect(239, 111, 17, 18), partial.payloadBounds());
                for (int y = 111; y < 129; y++) {
                    for (int x = 239; x < 256; x++) {
                        assertEquals(full.pixelAt(x, y), partial.pixelAt(x, y));
                        assertEquals(full.lightLevelAt(x, y), partial.lightLevelAt(x, y));
                    }
                }
            }
        } finally {
            fx.shutdown();
        }
    }

    @Test
    void negativeCornerPatchesMatchInteriorTerrainAcrossLightingChanges() {
        final Fixture fx = new Fixture();
        try {
            final ConfluxConfig config = new ConfluxConfig();
            final RealTileSource source = new RealTileSource(fx.mapWorlds, config, new DaylightModel());
            for (final MapLayer layer : List.of(
                MapLayer.SURFACE, MapLayer.CAVE_AUTO, MapLayer.caveSlice(-42), MapLayer.NETHER_CURRENT,
                MapLayer.NETHER_CEILING, MapLayer.netherSlice(-15), MapLayer.END_SURFACE
            )) {
                // Place identical terrain at a four-region junction and inside a single region.
                for (final int origin : new int[] {-16, 4}) {
                    for (int dz = -1; dz <= 0; dz++) {
                        for (int dx = -1; dx <= 0; dx++) {
                            final ChunkSnapshot chunk = fx.snapshot(origin + dx, origin + dz);
                            for (int i = 0; i < ChunkSnapshot.COLUMNS; i++) {
                                chunk.surfaceY[i] = (short) (-32 + dx - dz + i % 3);
                                chunk.light[i] = (byte) (i % 16);
                                if (i % 4 == 0) {
                                    chunk.kind[i] = (byte) SurfaceKind.WATER.ordinal();
                                    chunk.baseArgb[i] = 0x804080D0;
                                    chunk.overlayArgb[i] = 0xFFAA8888;
                                    chunk.fluidDepth[i] = (byte) (1 + i % 7);
                                }
                            }
                            fx.world.put(layer, chunk, SampleSource.REAL_LIVE);
                        }
                    }
                }
                final TileKey interior = fx.key(layer.cacheId());
                final TileKey edge = new TileKey(interior.world(), interior.dimension(), layer.cacheId(), 0, -1, -1);
                final DirtyWork work = DirtyWork.chunk(1L, -16, -16, -1, -1);
                for (final MapColorStyle style : MapColorStyle.values()) {
                    config.mapColorStyle = style;
                    // A small patch with changed settings takes the direct lighting path.
                    final TileUpdate patch = source.composeDirect(edge, work, true, 0.3f, 0.65f);
                    final TileUpdate full = source.composeDirect(interior, DirtyWork.full(1L), true, 0.3f, 0.65f);
                    assertFalse(patch.fullComposition());
                    assertTrue(full.fullComposition());
                    assertEquals(new TileUpdate.Rect(0, 0, 17, 17), patch.payloadBounds());
                    assertEquals(List.of(patch.payloadBounds()), patch.changed());
                    assertEquals(layer == MapLayer.SURFACE, patch.relight() != null);
                    for (int z = 0; z < 17; z++) {
                        for (int x = 0; x < 17; x++) {
                            assertEquals(full.pixelAt(64 + x, 64 + z), patch.pixelAt(x, z));
                            if (patch.relight() != null) {
                                assertEquals(full.lightLevelAt(64 + x, 64 + z), patch.lightLevelAt(x, z));
                            }
                        }
                    }
                }
            }
        } finally {
            fx.shutdown();
        }
    }

    @Test
    void cachedTerrainTracksNeighborReplacementAndOwnsItsPlanes() {
        final Fixture fx = new Fixture();
        try {
            final MapLayer layer = MapLayer.SURFACE;
            final TileKey key = fx.key(layer.cacheId());
            final DirtyWork full = DirtyWork.full(1L);
            final ChunkSnapshot center = fx.snapshot(0, 0);
            center.light[0] = 8;
            fx.world.put(layer, center, SampleSource.REAL_LIVE);
            final TileUpdate initial = fx.source.composeTile(key, full);
            final int flat = initial.pixelAt(0, 0);
            initial.argbPixels()[0] = 0;
            initial.relight().lightLevels()[0] = 0;
            final TileUpdate cached = fx.source.composeTile(key, full);
            assertEquals(flat, cached.pixelAt(0, 0));
            assertEquals(8, cached.lightLevelAt(0, 0));

            final ChunkSnapshot west = fx.snapshot(-1, 0);
            Arrays.fill(west.surfaceY, (short) 80);
            fx.world.put(layer, west, SampleSource.REAL_LIVE);
            final TileUpdate raised = fx.source.composeTile(key, full);
            assertTrue(raised.pixelAt(0, 0) != flat);
            assertTrue(fx.world.store(layer).remove(-1, 0));
            // Replacing a neighbor with the same version must still invalidate the seam.
            fx.world.put(layer, fx.snapshot(-1, 0), SampleSource.REAL_LIVE);
            assertArrayEquals(cached.argbPixels(), fx.source.composeTile(key, full).argbPixels());
            fx.world.put(layer, west, SampleSource.REAL_LIVE);
            assertArrayEquals(raised.argbPixels(), fx.source.composeTile(key, full).argbPixels());
            assertTrue(fx.world.store(layer).remove(-1, 0));
            assertArrayEquals(cached.argbPixels(), fx.source.composeTile(key, full).argbPixels());
        } finally {
            fx.shutdown();
        }
    }

    @Test
    void cachedShadingRelightsBeforeDownsamplingAndSkipsVoidColumns() {
        final Fixture fx = new Fixture();
        try {
            final ConfluxConfig config = new ConfluxConfig();
            final RealTileSource source = new RealTileSource(fx.mapWorlds, config, new DaylightModel());
            final ChunkSnapshot chunk = fx.snapshot(-1, -1);
            chunk.kind[0] = (byte) SurfaceKind.VOID.ordinal();
            for (int i = 1; i < chunk.kind.length; i++) {
                chunk.light[i] = (byte) (i % 16);
                chunk.surfaceY[i] = (short) (i - 128);
            }
            fx.world.put(MapLayer.SURFACE, chunk, SampleSource.REAL_LIVE);
            final DirtyWork full = DirtyWork.full(1L);
            for (final MapColorStyle style : MapColorStyle.values()) {
                config.mapColorStyle = style;
                for (int lod = 0; lod <= 4; lod++) {
                    final TileKey key = new TileKey(fx.session.world(), fx.session.dimension(), "surface", lod, -1, -1);
                    source.composeDirect(key, full, false, 1f, 0f);
                    final TileUpdate relit = source.composeDirect(key, full, true, 0.25f, 0.7f);
                    final TileUpdate cold = new RealTileSource(fx.mapWorlds, config, new DaylightModel())
                        .composeDirect(key, full, true, 0.25f, 0.7f);
                    assertArrayEquals(cold.argbPixels(), relit.argbPixels());
                    assertArrayEquals(cold.relight().lightLevels(), relit.relight().lightLevels());
                    if (lod == 0) {
                        assertEquals(config.voidColumnColor.argb(), relit.pixelAt(240, 240));
                    }
                }
            }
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
            source = new RealTileSource(mapWorlds, new ConfluxConfig(), new DaylightModel());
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

    @Test
    void regionShadeCacheSeparatesLayersAtSameRegionCoordinates() {
        final Fixture fx = new Fixture();
        try {
            final ChunkSnapshot surface = fx.snapshot(0, 0);
            final ChunkSnapshot roof = fx.snapshot(0, 0);
            Arrays.fill(surface.surfaceY, (short) 120);
            Arrays.fill(roof.surfaceY, (short) 120);
            Arrays.fill(surface.baseArgb, 0xFF4080C0);
            Arrays.fill(roof.baseArgb, 0xFF4080C0);
            fx.world.put(MapLayer.SURFACE, surface, SampleSource.REAL_LIVE);
            fx.world.put(MapLayer.NETHER_CEILING, roof, SampleSource.REAL_LIVE);

            final ConfluxConfig config = new ConfluxConfig();
            final RealTileSource source = new RealTileSource(fx.mapWorlds, config, new DaylightModel());
            final TileKey surfaceKey = fx.key(MapLayer.SURFACE.cacheId());
            final TileKey roofKey = fx.key(MapLayer.NETHER_CEILING.cacheId());
            final TileUpdate surfaceTile = source.composeDirect(surfaceKey, DirtyWork.full(1L), false, 1f, 0f);
            final TileUpdate roofTile = source.composeDirect(roofKey, DirtyWork.full(1L), false, 1f, 0f);
            final TileUpdate surfaceAgain = source.composeDirect(surfaceKey, DirtyWork.full(1L), false, 1f, 0f);
            assertEquals(surfaceTile.pixelAt(0, 0), surfaceAgain.pixelAt(0, 0));
            // SURFACE applies absolute height shade at Y=120 while NETHER_CEILING uses REFERENCE_HEIGHT.
            assertTrue(surfaceTile.pixelAt(0, 0) != roofTile.pixelAt(0, 0));
        } finally {
            fx.shutdown();
        }
    }
}
