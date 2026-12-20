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
                default -> ShellBlock.AIR;
            };
        }
    };

    private static final class SyntheticChunk extends DecodedChunkColumn {
        SyntheticChunk(final List<Section> sections) {
            super(true, 100L, 0, new long[37], new long[0], new int[0], sections);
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
}
