package cn.net.rms.confluxmap.core.backfill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.ShellShape;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.net.SummaryCodec;
import cn.net.rms.confluxmap.server.DecodedChunkColumn;
import java.util.List;
import org.junit.jupiter.api.Test;

class McaChunkShellExtractorTest {
    private static final int GRASS_TOP = 0xFF4CAF50;
    private static final int GRASS_SIDE = 0xFF8B5A2B;
    private static final int LOG_ARGB = 0xFF554319;
    private static final int LEAVES_ARGB = 0xFF1D7006;
    private static final int STONE_ARGB = 0xFF888888;
    private static final int WATER_ARGB = 0xFF3F76E4;
    // WATER_ARGB as the extractor emits it: the water alpha is forced to 0xA8.
    private static final int WATER_SURFACE_ARGB = 0xA83F76E4;
    private static final int KELP_ARGB = 0xFF0B6B3A;
    private static final int SEA_PICKLE_ARGB = 0xFF8FE3B4;

    private static final McaColumnBaker TEST_BAKER = new McaColumnBaker() {
        @Override
        public Baked bake(
            final SummaryCodec.Column column, final int worldX, final int worldZ, final int cubiomesBiomeId
        ) {
            return Baked.empty();
        }

        @Override
        public ShellBlock bakeShellBlock(
            final String blockId, final SurfaceKind fluidKind, final int cubiomesBiomeId
        ) {
            return switch (blockId) {
                case "minecraft:grass_block" -> new ShellBlock(
                    false, true, GRASS_TOP, GRASS_SIDE, ShellShape.FULL_CUBE, (short) 0, (byte) 0, 0
                );
                case "minecraft:oak_log" -> new ShellBlock(
                    false, true, LOG_ARGB, LOG_ARGB, ShellShape.FULL_CUBE, (short) 0, (byte) 0, 0
                );
                case "minecraft:oak_leaves" -> new ShellBlock(
                    false, false, LEAVES_ARGB, LEAVES_ARGB, ShellShape.FULL_CUBE, (short) 0,
                    ChunkShell.FLAG_TRANSLUCENT, 0
                );
                case "minecraft:stone" -> new ShellBlock(
                    false, true, STONE_ARGB, STONE_ARGB, ShellShape.FULL_CUBE, (short) 0, (byte) 0, 0
                );
                case "minecraft:water" -> new ShellBlock(
                    false, false, WATER_ARGB, WATER_ARGB, ShellShape.FLUID_SURFACE, (short) 0,
                    (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT), 0
                );
                case "minecraft:lava" -> new ShellBlock(
                    false, false, 0x00FF5500, 0x00FF5500, ShellShape.FLUID_SURFACE, (short) 0,
                    (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT), 0
                );
                case "minecraft:water_cauldron" -> new ShellBlock(
                    false, false, 0xFF444444, 0xFF444444, ShellShape.FULL_CUBE, (short) 0, (byte) 0, 0
                );
                case "minecraft:oak_stairs" -> new ShellBlock(
                    false, false, LOG_ARGB, LOG_ARGB, ShellShape.STAIRS, (short) 0, (byte) 0, 0
                );
                default -> ShellBlock.AIR;
            };
        }
    };

    // Mirrors the production baker for underwater greenery, which the live shape classifier has no
    // case for: each bakes as a non-air, non-opaque FULL_CUBE solid rather than as air.
    private static final McaColumnBaker PLANT_SOLID_BAKER = new McaColumnBaker() {
        @Override
        public Baked bake(
            final SummaryCodec.Column column, final int worldX, final int worldZ, final int cubiomesBiomeId
        ) {
            return Baked.empty();
        }

        @Override
        public ShellBlock bakeShellBlock(
            final String blockId, final SurfaceKind fluidKind, final int cubiomesBiomeId
        ) {
            return switch (blockId) {
                case "minecraft:kelp", "minecraft:kelp_plant", "minecraft:seagrass",
                     "minecraft:tall_seagrass", "minecraft:bubble_column" -> new ShellBlock(
                    false, false, KELP_ARGB, KELP_ARGB, ShellShape.FULL_CUBE, (short) 0, (byte) 0, 0
                );
                case "minecraft:sea_pickle" -> new ShellBlock(
                    false, false, SEA_PICKLE_ARGB, SEA_PICKLE_ARGB, ShellShape.FULL_CUBE, (short) 0,
                    (byte) 0, 0
                );
                default -> TEST_BAKER.bakeShellBlock(blockId, fluidKind, cubiomesBiomeId);
            };
        }
    };

    private static final class SyntheticChunk extends DecodedChunkColumn {
        SyntheticChunk(final List<Section> sections) {
            super(true, 100L, 0, new long[37], new long[0], new int[0], sections);
        }

        static SurfaceKind classifyFluid(final String name, final boolean waterlogged) {
            return DecodedChunkColumn.fluidKind(name, waterlogged);
        }
    }

    private static long[] pack4Bit(final int[] indices4096) {
        final long[] words = new long[256];
        for (int i = 0; i < 4096; i++) {
            words[i >>> 4] |= ((long) (indices4096[i] & 0xF)) << ((i & 15) * 4);
        }
        return words;
    }

    private static int localIdx(final int x, final int y, final int z) {
        return ((y & 15) << 8) | (z << 4) | x;
    }

    private static SurfaceKind[] classifyFluids(final String[] names) {
        final SurfaceKind[] fluids = new SurfaceKind[names.length];
        for (int i = 0; i < names.length; i++) {
            fluids[i] = SyntheticChunk.classifyFluid(names[i], false);
        }
        return fluids;
    }

    // Asserts column (lx, lz) holds exactly one FLUID_SURFACE at topY with the given depth bucket,
    // colored by the water block, directly above the stone floor at y=0 with no node in between.
    private static void assertSingleFluidNodeOverFloor(
        final ChunkShell shell, final int lx, final int lz, final int topY, final int depthBucket
    ) {
        final int col = ChunkShell.colIndex(lx, lz);
        final int fluid = shell.columnStart(col);
        final String at = "Column (" + lx + ", " + lz + ") ";
        assertEquals(fluid + 2, shell.columnEnd(col),
            at + "must hold only the fluid node and the floor");
        assertEquals(ShellShape.FLUID_SURFACE.id(), shell.nodeShapeId(fluid));
        assertEquals(topY, shell.nodeYTop(fluid));
        assertEquals(depthBucket, ShellShape.fluidDepthBucket(shell.nodeMeta(fluid)),
            at + "must count its underwater plants toward the fluid run depth");
        assertEquals(WATER_SURFACE_ARGB, shell.nodeTopArgb(fluid),
            at + "must take its color from the water block, not from an underwater plant");
        assertEquals(0, shell.nodeYTop(fluid + 1), at + "must have the floor directly under the fluid");
        assertEquals(STONE_ARGB, shell.nodeTopArgb(fluid + 1));
    }

    @Test
    void extractsTreeCanopyTrunkAndGroundAndCollapsesFluidColumn() {
        // Palette: 0=air, 1=stone, 2=grass_block, 3=oak_log, 4=oak_leaves, 5=water
        final String[] names = {
            "minecraft:air",
            "minecraft:stone",
            "minecraft:grass_block",
            "minecraft:oak_log",
            "minecraft:oak_leaves",
            "minecraft:water"
        };
        final SurfaceKind[] fluids = {
            SurfaceKind.UNKNOWN,
            SurfaceKind.UNKNOWN,
            SurfaceKind.UNKNOWN,
            SurfaceKind.UNKNOWN,
            SurfaceKind.UNKNOWN,
            SurfaceKind.WATER
        };
        final int[] blocks = new int[4096];
        // Solid stone floor y=0..3, grass at y=4 across entire chunk
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y <= 3; y++) {
                    blocks[localIdx(x, y, z)] = 1;
                }
                blocks[localIdx(x, 4, z)] = 2;
            }
        }
        // Tree at (8, 8): oak_log trunk y=5..9, oak_leaves canopy at y=10..11 in 3x3
        for (int y = 5; y <= 9; y++) {
            blocks[localIdx(8, y, 8)] = 3;
        }
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                blocks[localIdx(8 + dx, 10, 8 + dz)] = 4;
                blocks[localIdx(8 + dx, 11, 8 + dz)] = 4;
            }
        }
        // Water column at (4, 4): water y=5..8 above grass y=4
        for (int y = 5; y <= 8; y++) {
            blocks[localIdx(4, y, 4)] = 5;
        }

        final DecodedChunkColumn.Section sec = new DecodedChunkColumn.Section(
            0, names, fluids, pack4Bit(blocks), 4,
            new int[]{1}, new long[0], 1, new byte[0]
        );
        final ChunkShell shell = McaChunkShellExtractor.extractSingle(
            new SyntheticChunk(List.of(sec)), 12345L, TEST_BAKER
        );
        assertNotNull(shell);
        assertEquals(SampleSource.REAL_SCAN, shell.shellSource());
        assertEquals(12345L, shell.shellRevision());

        // Under canopy edge (7, 8): must contain BOTH canopy leaves (y=10..11) AND grass ground (y=4)
        final int edgeCol = (8 << 4) | 7;
        boolean sawLeaves = false;
        boolean sawGrass = false;
        for (int i = shell.columnStart(edgeCol); i < shell.columnEnd(edgeCol); i++) {
            final int top = shell.nodeTopArgb(i);
            if (top == LEAVES_ARGB) sawLeaves = true;
            if (top == GRASS_TOP) sawGrass = true;
        }
        assertTrue(sawLeaves, "Canopy edge column must emit leaves");
        assertTrue(sawGrass, "Canopy edge column must emit ground under leaves");

        // Trunk column (8, 8): must contain leaves AND log trunk
        final int trunkCol = (8 << 4) | 8;
        boolean sawTrunk = false;
        for (int i = shell.columnStart(trunkCol); i < shell.columnEnd(trunkCol); i++) {
            if (shell.nodeSideArgb(i) == LOG_ARGB) {
                sawTrunk = true;
            }
        }
        assertTrue(sawTrunk, "Tree center column must emit exposed log trunk below canopy");

        // Water column (4, 4): 4 vertical water blocks collapse into ONE FLUID_SURFACE node at y=8
        final int waterCol = (4 << 4) | 4;
        int fluidNodes = 0;
        for (int i = shell.columnStart(waterCol); i < shell.columnEnd(waterCol); i++) {
            if (shell.nodeShapeId(i) == ShellShape.FLUID_SURFACE.id()) {
                fluidNodes++;
                assertEquals(8, shell.nodeYTop(i));
            }
        }
        assertEquals(1, fluidNodes, "Vertical water column must collapse into a single FLUID_SURFACE node");

        // Buried stone at interior column (2, 2) y=0..2 must NOT be emitted
        final int interiorCol = (2 << 4) | 2;
        for (int i = shell.columnStart(interiorCol); i < shell.columnEnd(interiorCol); i++) {
            assertTrue(shell.nodeYBottom(i) >= 4, "Buried interior stone below grass must be culled");
        }
    }

    @Test
    void fluidAlphaLightChunkWaterAirAboveAndDepthTruncationMatchLive() {
        final int customWaterRgb = 0x2266CC;
        final McaColumnBaker baker = new McaColumnBaker() {
            @Override
            public Baked bake(
                final SummaryCodec.Column column, final int worldX, final int worldZ, final int cubiomesBiomeId
            ) {
                return Baked.empty();
            }

            @Override
            public ShellBlock bakeShellBlock(
                final String blockId, final SurfaceKind fluidKind, final int cubiomesBiomeId
            ) {
                if ("minecraft:water".equals(blockId)) {
                    return new ShellBlock(
                        false, false, 0xFF000000 | customWaterRgb, 0xFF000000 | customWaterRgb,
                        ShellShape.FLUID_SURFACE, (short) 0,
                        (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT), 0
                    );
                }
                return TEST_BAKER.bakeShellBlock(blockId, fluidKind, cubiomesBiomeId);
            }
        };

        final String[] names = {
            "minecraft:air",
            "minecraft:stone",
            "minecraft:water",
            "minecraft:lava",
            "minecraft:oak_leaves",
            "minecraft:oak_log"
        };
        final SurfaceKind[] fluids = {
            SurfaceKind.UNKNOWN,
            SurfaceKind.UNKNOWN,
            SurfaceKind.WATER,
            SurfaceKind.LAVA,
            SurfaceKind.UNKNOWN,
            SurfaceKind.UNKNOWN
        };
        final int[][] secBlocks = {new int[4096], new int[4096], new int[4096], new int[4096]};

        // Water column at (2, 2): water y=58..60 over stone y=57, block light 7 at y=61
        for (int y = 58; y <= 60; y++) {
            secBlocks[y >>> 4][localIdx(2, y, 2)] = 2;
        }
        secBlocks[57 >>> 4][localIdx(2, 57, 2)] = 1;
        final byte[] sec3Light = new byte[2048];
        final int aboveWaterIdx = localIdx(2, 61, 2);
        sec3Light[aboveWaterIdx >>> 1] = 0x07;

        // Lava column at (4, 4): lava y=58..60 over stone y=57 (baker returns alpha=0, lum=0)
        for (int y = 58; y <= 60; y++) {
            secBlocks[y >>> 4][localIdx(4, y, 4)] = 3;
        }
        secBlocks[57 >>> 4][localIdx(4, 57, 4)] = 1;

        // Column (6, 6) tests airAbove=0 after a fluid run under STANDARD maxLayers=8:
        // pinned: y=60 water (highest + highest fluid), y=59 stone (immediate seafloor)
        // unpinned: y=57 water (gap=1), y=56 oak_leaves (gap=0 after fluid),
        //           y=54,52,50,48,46 oak_log (each has air above, gap>=1).
        // With airAbove=0 after fluid, oak_leaves at y=56 is evicted instead of oak_log at y=46.
        secBlocks[60 >>> 4][localIdx(6, 60, 6)] = 2;
        secBlocks[59 >>> 4][localIdx(6, 59, 6)] = 1;
        secBlocks[57 >>> 4][localIdx(6, 57, 6)] = 2;
        secBlocks[56 >>> 4][localIdx(6, 56, 6)] = 4;
        for (final int logY : new int[]{54, 52, 50, 48, 46}) {
            secBlocks[logY >>> 4][localIdx(6, logY, 6)] = 5;
        }

        // Deep solid column at (10, 10) spanning y=0..60 (exceeds MAX_SURFACE_SCAN_DEPTH=48)
        for (int y = 0; y <= 60; y++) {
            secBlocks[y >>> 4][localIdx(10, y, 10)] = 1;
        }

        final List<DecodedChunkColumn.Section> sections = List.of(
            new DecodedChunkColumn.Section(0, names, fluids, pack4Bit(secBlocks[0]), 4, new int[]{1}, new long[0], 1, new byte[0]),
            new DecodedChunkColumn.Section(1, names, fluids, pack4Bit(secBlocks[1]), 4, new int[]{1}, new long[0], 1, new byte[0]),
            new DecodedChunkColumn.Section(2, names, fluids, pack4Bit(secBlocks[2]), 4, new int[]{1}, new long[0], 1, new byte[0]),
            new DecodedChunkColumn.Section(3, names, fluids, pack4Bit(secBlocks[3]), 4, new int[]{1}, new long[0], 1, sec3Light)
        );
        final ChunkShell shell = McaChunkShellExtractor.extractSingle(new SyntheticChunk(sections), 77L, baker);
        assertNotNull(shell);

        // Water alpha forced to 0xA8, chunkWaterArgb populated, block light read from y+1
        assertEquals(0xA8000000 | customWaterRgb, shell.chunkWaterArgb());
        final int waterCol = ChunkShell.colIndex(2, 2);
        final int wIdx = shell.columnStart(waterCol);
        assertEquals(ShellShape.FLUID_SURFACE.id(), shell.nodeShapeId(wIdx));
        assertEquals(0xA8000000 | customWaterRgb, shell.nodeTopArgb(wIdx));
        assertEquals(7, shell.nodeBlockLight(wIdx));

        // Lava alpha forced to 0xFF and block light forced to 15
        final int lavaCol = ChunkShell.colIndex(4, 4);
        final int lIdx = shell.columnStart(lavaCol);
        assertEquals(ShellShape.FLUID_SURFACE.id(), shell.nodeShapeId(lIdx));
        assertEquals(0xFFFF5500, shell.nodeTopArgb(lIdx));
        assertEquals(15, shell.nodeBlockLight(lIdx));

        // airAbove=0 after fluid evicts y=56 oak_leaves in favor of y=46 oak_log
        final int airGapCol = ChunkShell.colIndex(6, 6);
        boolean sawLeavesAt56 = false;
        boolean sawLogAt46 = false;
        for (int i = shell.columnStart(airGapCol); i < shell.columnEnd(airGapCol); i++) {
            if (shell.nodeYTop(i) == 56) {
                sawLeavesAt56 = true;
            }
            if (shell.nodeYTop(i) == 46) {
                sawLogAt46 = true;
            }
        }
        assertTrue(!sawLeavesAt56, "Leaves directly under fluid must have airAbove=0 and lose to aired layers below");
        assertTrue(sawLogAt46, "Aired log layer at y=46 must be retained when y=56 leaves has airAbove=0");

        // Depth truncation flag recorded on chunk and deepest node of column (10, 10)
        assertTrue(shell.hasDepthTruncation(), "Column deeper than MAX_SURFACE_SCAN_DEPTH must mark chunk depth-truncated");
        final int deepCol = ChunkShell.colIndex(10, 10);
        final int lastDeepNode = shell.columnEnd(deepCol) - 1;
        assertTrue(
            (shell.nodeFlags(lastDeepNode) & ChunkShell.FLAG_TRUNCATED_BY_SCAN_DEPTH) != 0,
            "Lowest node of depth-truncated column must carry FLAG_TRUNCATED_BY_SCAN_DEPTH"
        );
    }

    @Test
    void waterCauldronIsNotWaterloggedWhileWaterloggedStairsAre() {
        assertEquals(SurfaceKind.UNKNOWN, SyntheticChunk.classifyFluid("minecraft:water_cauldron", false));
        assertEquals(SurfaceKind.UNKNOWN, SyntheticChunk.classifyFluid("minecraft:lava_cauldron", false));
        assertEquals(SurfaceKind.WATER, SyntheticChunk.classifyFluid("minecraft:water", false));
        assertEquals(SurfaceKind.WATER, SyntheticChunk.classifyFluid("minecraft:flowing_water", false));
        assertEquals(SurfaceKind.LAVA, SyntheticChunk.classifyFluid("minecraft:lava", false));
        assertEquals(SurfaceKind.LAVA, SyntheticChunk.classifyFluid("minecraft:flowing_lava", false));
        assertEquals(SurfaceKind.WATER, SyntheticChunk.classifyFluid("minecraft:kelp", false));
        assertEquals(SurfaceKind.WATER, SyntheticChunk.classifyFluid("minecraft:oak_stairs", true));

        final String[] names = {
            "minecraft:air",
            "minecraft:stone",
            "minecraft:water_cauldron",
            "minecraft:oak_stairs"
        };
        final SurfaceKind[] fluids = {
            SyntheticChunk.classifyFluid("minecraft:air", false),
            SyntheticChunk.classifyFluid("minecraft:stone", false),
            SyntheticChunk.classifyFluid("minecraft:water_cauldron", false),
            SyntheticChunk.classifyFluid("minecraft:oak_stairs", true)
        };
        final int[] blocks = new int[4096];
        blocks[localIdx(3, 4, 3)] = 1;
        blocks[localIdx(3, 5, 3)] = 2; // water_cauldron (non-waterlogged)
        blocks[localIdx(5, 4, 5)] = 1;
        blocks[localIdx(5, 5, 5)] = 3; // waterlogged oak_stairs

        final DecodedChunkColumn.Section sec = new DecodedChunkColumn.Section(
            0, names, fluids, pack4Bit(blocks), 4,
            new int[]{1}, new long[0], 1, new byte[0]
        );
        final ChunkShell shell = McaChunkShellExtractor.extractSingle(new SyntheticChunk(List.of(sec)), 9L, TEST_BAKER);
        assertNotNull(shell);

        final int cauldronIdx = shell.columnStart(ChunkShell.colIndex(3, 3));
        assertEquals(5, shell.nodeYTop(cauldronIdx));
        assertEquals(0, shell.nodeFlags(cauldronIdx) & ChunkShell.FLAG_WATERLOGGED,
            "minecraft:water_cauldron must not receive FLAG_WATERLOGGED");

        final int stairsIdx = shell.columnStart(ChunkShell.colIndex(5, 5));
        assertEquals(5, shell.nodeYTop(stairsIdx));
        assertTrue((shell.nodeFlags(stairsIdx) & ChunkShell.FLAG_WATERLOGGED) != 0,
            "Waterlogged stairs must still receive FLAG_WATERLOGGED");
    }

    @Test
    void underwaterPlantsJoinTheFluidColumnAndTakeTheWaterColor() {
        // Palette: 0=air, 1=stone, 2=water, 3=kelp, 4=kelp_plant, 5=seagrass,
        //          6=tall_seagrass, 7=bubble_column
        final String[] names = {
            "minecraft:air",
            "minecraft:stone",
            "minecraft:water",
            "minecraft:kelp",
            "minecraft:kelp_plant",
            "minecraft:seagrass",
            "minecraft:tall_seagrass",
            "minecraft:bubble_column"
        };
        final int[] blocks = new int[4096];
        // (2, 2): one block of water whose only wet block is seagrass on stone
        blocks[localIdx(2, 0, 2)] = 1;
        blocks[localIdx(2, 1, 2)] = 5;
        // (4, 4): water y=6..8 over a kelp stalk y=3..5 (kelp above kelp_plant) over water
        //         y=1..2 over stone
        blocks[localIdx(4, 0, 4)] = 1;
        for (int y = 1; y <= 2; y++) {
            blocks[localIdx(4, y, 4)] = 2;
        }
        for (int y = 3; y <= 4; y++) {
            blocks[localIdx(4, y, 4)] = 4;
        }
        blocks[localIdx(4, 5, 4)] = 3;
        for (int y = 6; y <= 8; y++) {
            blocks[localIdx(4, y, 4)] = 2;
        }
        // (6, 6): seagrass y=1 on stone under water y=2..3. Stone also fills the floor block's
        //         four horizontal neighbors, so the floor is exposed only through the plant.
        blocks[localIdx(6, 0, 6)] = 1;
        blocks[localIdx(5, 0, 6)] = 1;
        blocks[localIdx(7, 0, 6)] = 1;
        blocks[localIdx(6, 0, 5)] = 1;
        blocks[localIdx(6, 0, 7)] = 1;
        blocks[localIdx(6, 1, 6)] = 5;
        blocks[localIdx(6, 2, 6)] = 2;
        blocks[localIdx(6, 3, 6)] = 2;
        // (8, 8): tall_seagrass y=1..2 on stone under water y=3..4
        blocks[localIdx(8, 0, 8)] = 1;
        blocks[localIdx(8, 1, 8)] = 6;
        blocks[localIdx(8, 2, 8)] = 6;
        blocks[localIdx(8, 3, 8)] = 2;
        blocks[localIdx(8, 4, 8)] = 2;
        // (10, 10): water y=6..7 over bubble_column y=3..5 over water y=1..2 over stone
        blocks[localIdx(10, 0, 10)] = 1;
        for (int y = 1; y <= 2; y++) {
            blocks[localIdx(10, y, 10)] = 2;
        }
        for (int y = 3; y <= 5; y++) {
            blocks[localIdx(10, y, 10)] = 7;
        }
        for (int y = 6; y <= 7; y++) {
            blocks[localIdx(10, y, 10)] = 2;
        }

        final DecodedChunkColumn.Section sec = new DecodedChunkColumn.Section(
            0, names, classifyFluids(names), pack4Bit(blocks), 4,
            new int[]{1}, new long[0], 1, new byte[0]
        );
        final ChunkShell shell = McaChunkShellExtractor.extractSingle(
            new SyntheticChunk(List.of(sec)), 11L, PLANT_SOLID_BAKER
        );
        assertNotNull(shell);

        // (2, 2) is the first wet column scanned: the chunk water color comes from a run that
        // starts on a plant and must still be the water block's color
        assertEquals(WATER_SURFACE_ARGB, shell.chunkWaterArgb(),
            "Chunk water color must be sampled from the water block, not from an underwater plant");

        assertSingleFluidNodeOverFloor(shell, 2, 2, 1, 0);
        assertSingleFluidNodeOverFloor(shell, 4, 4, 8, 4);
        assertSingleFluidNodeOverFloor(shell, 6, 6, 3, 1);
        assertSingleFluidNodeOverFloor(shell, 8, 8, 4, 2);
        assertSingleFluidNodeOverFloor(shell, 10, 10, 7, 3);
    }

    @Test
    void seaPickleStaysASolidNodeThatSplitsTheFluidColumn() {
        // Palette: 0=air, 1=stone, 2=water, 3=sea_pickle. Its fluid kind is WATER, but live keeps
        // it out of the pure-fluid set, so offline must emit it as a node of its own.
        final String[] names = {
            "minecraft:air",
            "minecraft:stone",
            "minecraft:water",
            "minecraft:sea_pickle"
        };
        final SurfaceKind[] fluids = classifyFluids(names);
        assertEquals(SurfaceKind.WATER, fluids[3]);
        final int[] blocks = new int[4096];
        // (3, 3): water y=4..5 over sea_pickle y=3 over water y=1..2 over stone
        blocks[localIdx(3, 0, 3)] = 1;
        for (int y = 1; y <= 2; y++) {
            blocks[localIdx(3, y, 3)] = 2;
        }
        blocks[localIdx(3, 3, 3)] = 3;
        for (int y = 4; y <= 5; y++) {
            blocks[localIdx(3, y, 3)] = 2;
        }

        final DecodedChunkColumn.Section sec = new DecodedChunkColumn.Section(
            0, names, fluids, pack4Bit(blocks), 4,
            new int[]{1}, new long[0], 1, new byte[0]
        );
        final ChunkShell shell = McaChunkShellExtractor.extractSingle(
            new SyntheticChunk(List.of(sec)), 12L, PLANT_SOLID_BAKER
        );
        assertNotNull(shell);

        final int pickleCol = ChunkShell.colIndex(3, 3);
        final int top = shell.columnStart(pickleCol);
        assertEquals(top + 4, shell.columnEnd(pickleCol),
            "sea_pickle must split the column into upper fluid, pickle, lower fluid and floor");
        assertEquals(ShellShape.FLUID_SURFACE.id(), shell.nodeShapeId(top));
        assertEquals(5, shell.nodeYTop(top));
        assertEquals(WATER_SURFACE_ARGB, shell.nodeTopArgb(top));
        assertEquals(ShellShape.FULL_CUBE.id(), shell.nodeShapeId(top + 1),
            "sea_pickle must be emitted as a solid node, as live does");
        assertEquals(3, shell.nodeYTop(top + 1));
        assertEquals(SEA_PICKLE_ARGB, shell.nodeTopArgb(top + 1));
        assertEquals(0, shell.nodeFlags(top + 1) & ChunkShell.FLAG_FLUID,
            "sea_pickle must not be emitted as a fluid node");
        assertEquals(ShellShape.FLUID_SURFACE.id(), shell.nodeShapeId(top + 2));
        assertEquals(2, shell.nodeYTop(top + 2));
        assertEquals(WATER_SURFACE_ARGB, shell.nodeTopArgb(top + 2));
        assertEquals(STONE_ARGB, shell.nodeTopArgb(top + 3));
        assertEquals(0, shell.nodeYTop(top + 3));
    }

    @Test
    void sectionHoldingOnlyAnUnderwaterPlantIsStillScanned() {
        // Section 1 holds nothing but air and one kelp: it must not read as all-air, or the plant
        // is skipped and the scan starts one section lower without emitting its fluid surface.
        final String[] floorNames = {"minecraft:air", "minecraft:stone"};
        final String[] plantNames = {"minecraft:air", "minecraft:kelp"};
        final int[] floorBlocks = new int[4096];
        final int[] plantBlocks = new int[4096];
        floorBlocks[localIdx(2, 0, 2)] = 1;
        plantBlocks[localIdx(2, 0, 2)] = 1;
        final List<DecodedChunkColumn.Section> sections = List.of(
            new DecodedChunkColumn.Section(
                0, floorNames, classifyFluids(floorNames), pack4Bit(floorBlocks), 4,
                new int[]{1}, new long[0], 1, new byte[0]
            ),
            new DecodedChunkColumn.Section(
                1, plantNames, classifyFluids(plantNames), pack4Bit(plantBlocks), 4,
                new int[]{1}, new long[0], 1, new byte[0]
            )
        );
        final ChunkShell shell = McaChunkShellExtractor.extractSingle(
            new SyntheticChunk(sections), 13L, PLANT_SOLID_BAKER
        );
        assertNotNull(shell);

        final int plant = shell.columnStart(ChunkShell.colIndex(2, 2));
        assertEquals(ShellShape.FLUID_SURFACE.id(), shell.nodeShapeId(plant),
            "Kelp in an otherwise empty section must open a fluid run at its own Y");
        assertEquals(16, shell.nodeYTop(plant));
        assertEquals(0, ShellShape.fluidDepthBucket(shell.nodeMeta(plant)));
        assertEquals(WATER_SURFACE_ARGB, shell.nodeTopArgb(plant));
        assertEquals(WATER_SURFACE_ARGB, shell.chunkWaterArgb());
        assertEquals(STONE_ARGB, shell.nodeTopArgb(plant + 1));
        assertEquals(0, shell.nodeYTop(plant + 1));
    }
}
