package cn.net.rms.confluxmap.core.portal;

import cn.net.rms.confluxmap.core.model.DimensionId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PortalChunkScannerTest {
    private static final DimensionId OVERWORLD = DimensionId.OVERWORLD;

    private record Cell(PortalKind kind, PortalAxis axis) {
    }

    /** Sparse block world spanning arbitrary chunks and Y range for deterministic testing. */
    private static final class SyntheticWorld {
        private final int bottomY;
        private final int sectionCount;
        private final Map<Long, Cell> blocks = new HashMap<>();

        SyntheticWorld(final int bottomY, final int sectionCount) {
            this.bottomY = bottomY;
            this.sectionCount = sectionCount;
        }

        void fillNetherPortalX(
            final int minX, final int maxX, final int minY, final int maxY, final int z
        ) {
            for (int x = minX; x <= maxX; x++) {
                for (int y = minY; y <= maxY; y++) {
                    blocks.put(pack(x, y, z), new Cell(PortalKind.NETHER_PORTAL, PortalAxis.X));
                }
            }
        }

        void fillNetherPortalZ(
            final int x, final int minY, final int maxY, final int minZ, final int maxZ
        ) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int y = minY; y <= maxY; y++) {
                    blocks.put(pack(x, y, z), new Cell(PortalKind.NETHER_PORTAL, PortalAxis.Z));
                }
            }
        }

        void fillEndPortal(final int minX, final int maxX, final int y, final int minZ, final int maxZ) {
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    blocks.put(pack(x, y, z), new Cell(PortalKind.END_PORTAL, PortalAxis.ANY));
                }
            }
        }

        void clearBox(
            final int minX, final int maxX, final int minY, final int maxY, final int minZ, final int maxZ
        ) {
            for (int x = minX; x <= maxX; x++) {
                for (int y = minY; y <= maxY; y++) {
                    for (int z = minZ; z <= maxZ; z++) {
                        blocks.remove(pack(x, y, z));
                    }
                }
            }
        }

        List<PortalMarker> scanChunk(final DimensionId dim, final int chunkX, final int chunkZ) {
            final int baseX = chunkX << 4;
            final int baseZ = chunkZ << 4;
            final boolean[] hasSection = new boolean[sectionCount];
            for (final long packed : blocks.keySet()) {
                final int wx = unpackX(packed);
                final int wy = unpackY(packed);
                final int wz = unpackZ(packed);
                if ((wx >> 4) == chunkX && (wz >> 4) == chunkZ) {
                    final int sec = (wy - bottomY) >> 4;
                    if (sec >= 0 && sec < sectionCount) {
                        hasSection[sec] = true;
                    }
                }
            }
            return PortalChunkScanner.scan(dim, chunkX, chunkZ, new PortalChunkScanner.ChunkBlockView() {
                @Override
                public int sectionCount() {
                    return sectionCount;
                }

                @Override
                public int bottomY() {
                    return bottomY;
                }

                @Override
                public boolean sectionMayContainPortal(final int sectionIndex) {
                    return hasSection[sectionIndex];
                }

                @Override
                public PortalKind kindAt(
                    final int sectionIndex, final int localX, final int localY, final int localZ
                ) {
                    final Cell cell = blocks.get(pack(
                        baseX + localX, bottomY + (sectionIndex << 4) + localY, baseZ + localZ
                    ));
                    return cell == null ? null : cell.kind();
                }

                @Override
                public PortalAxis axisAt(
                    final int sectionIndex, final int localX, final int localY, final int localZ
                ) {
                    final Cell cell = blocks.get(pack(
                        baseX + localX, bottomY + (sectionIndex << 4) + localY, baseZ + localZ
                    ));
                    return cell == null ? PortalAxis.ANY : cell.axis();
                }
            });
        }

        boolean applyChunk(
            final PortalRegistry registry, final DimensionId dim, final int chunkX, final int chunkZ
        ) {
            return registry.applyChunkScan(dim, chunkX, chunkZ, scanChunk(dim, chunkX, chunkZ));
        }

        private static long pack(final int x, final int y, final int z) {
            return (((long) x & 0x3FFFFFFL) << 38)
                | (((long) z & 0x3FFFFFFL) << 12)
                | ((long) y & 0xFFFL);
        }

        private static int unpackX(final long packed) {
            return (int) (packed >> 38);
        }

        private static int unpackZ(final long packed) {
            return (int) ((packed << 26) >> 38);
        }

        private static int unpackY(final long packed) {
            return (int) ((packed << 52) >> 52);
        }
    }

    @Test
    void netherPortalSpanningXBorderMergesIntoSingleIcon() {
        final SyntheticWorld world = new SyntheticWorld(-64, 24);
        // 4-wide portal spanning chunks (0, 0) and (1, 0): x = 14..17, y = 64..66, z = 5
        world.fillNetherPortalX(14, 17, 64, 66, 5);

        final PortalRegistry registry = new PortalRegistry();
        world.applyChunk(registry, OVERWORLD, 0, 0);
        world.applyChunk(registry, OVERWORLD, 1, 0);

        assertEquals(2, registry.list(OVERWORLD).size(), "both chunks stay tracked for highlights & rescan");
        final List<PortalIcon> icons = registry.icons(OVERWORLD);
        assertEquals(1, icons.size());
        final PortalIcon icon = icons.get(0);
        assertEquals(PortalKind.NETHER_PORTAL, icon.kind());
        assertEquals(16.0, icon.centerX());
        assertEquals(5.5, icon.centerZ());
        assertEquals(14, icon.minX());
        assertEquals(17, icon.maxX());
        assertEquals(64, icon.minY());
        assertEquals(66, icon.maxY());
    }

    @Test
    void netherPortalSpanningNegativeXBorderAndNegativeYMergesIntoSingleIcon() {
        final SyntheticWorld world = new SyntheticWorld(-64, 24);
        world.fillNetherPortalX(-1, 0, -60, -58, -10);

        final PortalRegistry registry = new PortalRegistry();
        world.applyChunk(registry, OVERWORLD, 0, -1);
        world.applyChunk(registry, OVERWORLD, -1, -1);

        final List<PortalIcon> icons = registry.icons(OVERWORLD);
        assertEquals(1, icons.size());
        assertEquals(0.0, icons.get(0).centerX());
        assertEquals(-9.5, icons.get(0).centerZ());
        assertEquals(-60, icons.get(0).minY());
        assertEquals(-58, icons.get(0).maxY());
    }

    @Test
    void netherPortalSpanningZBorderMergesIntoSingleIcon() {
        final SyntheticWorld world = new SyntheticWorld(-64, 24);
        world.fillNetherPortalZ(5, 64, 66, 14, 17);

        final PortalRegistry registry = new PortalRegistry();
        world.applyChunk(registry, OVERWORLD, 0, 1);
        world.applyChunk(registry, OVERWORLD, 0, 0);

        assertEquals(2, registry.list(OVERWORLD).size());
        final List<PortalIcon> icons = registry.icons(OVERWORLD);
        assertEquals(1, icons.size());
        assertEquals(5.5, icons.get(0).centerX());
        assertEquals(16.0, icons.get(0).centerZ());
    }

    @Test
    void wideNetherPortalSpanningThreeChunksAndMultipleSectionsMergesInAnyOrder() {
        final SyntheticWorld world = new SyntheticWorld(0, 16);
        // 21-wide portal spanning chunks (-1, 0), (0, 0), (1, 0) and crossing Y section boundary 15/16
        world.fillNetherPortalX(-1, 19, 14, 19, 7);

        final PortalRegistry registry = new PortalRegistry();
        // Load outer chunks before the bridging middle chunk.
        world.applyChunk(registry, OVERWORLD, 1, 0);
        world.applyChunk(registry, OVERWORLD, -1, 0);
        assertEquals(2, registry.icons(OVERWORLD).size(), "disconnected before bridge chunk loads");

        world.applyChunk(registry, OVERWORLD, 0, 0);
        final List<PortalIcon> icons = registry.icons(OVERWORLD);
        assertEquals(1, icons.size());
        assertEquals(9.5, icons.get(0).centerX());
        assertEquals(7.5, icons.get(0).centerZ());
        assertEquals(-1, icons.get(0).minX());
        assertEquals(19, icons.get(0).maxX());
        assertEquals(14, icons.get(0).minY());
        assertEquals(19, icons.get(0).maxY());
    }

    @Test
    void endPortalSpanningTwoAndFourChunksMergesRegardlessOfScanOrder() {
        final SyntheticWorld twoChunkWorld = new SyntheticWorld(-64, 24);
        twoChunkWorld.fillEndPortal(14, 16, 32, 5, 7);
        final PortalRegistry twoChunkRegistry = new PortalRegistry();
        twoChunkWorld.applyChunk(twoChunkRegistry, OVERWORLD, 1, 0);
        twoChunkWorld.applyChunk(twoChunkRegistry, OVERWORLD, 0, 0);
        assertEquals(1, twoChunkRegistry.icons(OVERWORLD).size());
        assertEquals(15.5, twoChunkRegistry.icons(OVERWORLD).get(0).centerX());
        assertEquals(6.5, twoChunkRegistry.icons(OVERWORLD).get(0).centerZ());

        // 3x3 End portal straddling a 4-chunk corner: x = 14..16, z = 14..16
        final SyntheticWorld fourChunkWorld = new SyntheticWorld(-64, 24);
        fourChunkWorld.fillEndPortal(14, 16, 32, 14, 16);

        final int[][][] orders = {
            {{0, 0}, {1, 0}, {0, 1}, {1, 1}},
            {{1, 1}, {0, 1}, {1, 0}, {0, 0}},
            {{0, 0}, {1, 1}, {1, 0}, {0, 1}},
            {{1, 0}, {0, 1}, {1, 1}, {0, 0}}
        };
        for (final int[][] order : orders) {
            final PortalRegistry registry = new PortalRegistry();
            for (final int[] chunk : order) {
                fourChunkWorld.applyChunk(registry, OVERWORLD, chunk[0], chunk[1]);
            }
            assertEquals(4, registry.list(OVERWORLD).size());
            final List<PortalIcon> icons = registry.icons(OVERWORLD);
            assertEquals(1, icons.size());
            assertEquals(PortalKind.END_PORTAL, icons.get(0).kind());
            assertEquals(15.5, icons.get(0).centerX());
            assertEquals(15.5, icons.get(0).centerZ());
            assertEquals(14, icons.get(0).minX());
            assertEquals(16, icons.get(0).maxX());
            assertEquals(14, icons.get(0).minZ());
            assertEquals(16, icons.get(0).maxZ());
        }
    }

    @Test
    void separateNearbyPortalsAcrossChunkBorderStayDistinct() {
        // Case 1: Two X-axis Nether portals sharing a 1-block obsidian frame at x = 15.
        final SyntheticWorld gapWorld = new SyntheticWorld(-64, 24);
        gapWorld.fillNetherPortalX(13, 14, 64, 66, 5);
        gapWorld.fillNetherPortalX(16, 17, 64, 66, 5);
        final PortalRegistry gapRegistry = new PortalRegistry();
        gapWorld.applyChunk(gapRegistry, OVERWORLD, 0, 0);
        gapWorld.applyChunk(gapRegistry, OVERWORLD, 1, 0);
        assertEquals(2, gapRegistry.icons(OVERWORLD).size());

        // Case 2: Adjacent in XZ across border, but separated in Y (e.g., Nether floor vs roof).
        final SyntheticWorld verticalWorld = new SyntheticWorld(0, 16);
        verticalWorld.fillNetherPortalX(14, 15, 64, 66, 5);
        verticalWorld.fillNetherPortalX(16, 17, 120, 122, 5);
        final PortalRegistry verticalRegistry = new PortalRegistry();
        verticalWorld.applyChunk(verticalRegistry, DimensionId.NETHER, 0, 0);
        verticalWorld.applyChunk(verticalRegistry, DimensionId.NETHER, 1, 0);
        assertEquals(2, verticalRegistry.icons(DimensionId.NETHER).size());

        // Case 3: Two parallel Z-axis Nether portals back-to-back across X chunk border.
        final SyntheticWorld parallelWorld = new SyntheticWorld(-64, 24);
        parallelWorld.fillNetherPortalZ(15, 64, 66, 5, 6);
        parallelWorld.fillNetherPortalZ(16, 64, 66, 5, 6);
        final PortalRegistry parallelRegistry = new PortalRegistry();
        parallelWorld.applyChunk(parallelRegistry, OVERWORLD, 0, 0);
        parallelWorld.applyChunk(parallelRegistry, OVERWORLD, 1, 0);
        assertEquals(2, parallelRegistry.icons(OVERWORLD).size());

        // Case 4: Perpendicular X-axis and Z-axis Nether portals touching at border.
        final SyntheticWorld perpendicularWorld = new SyntheticWorld(-64, 24);
        perpendicularWorld.fillNetherPortalX(14, 15, 64, 66, 5);
        perpendicularWorld.fillNetherPortalZ(16, 64, 66, 5, 6);
        final PortalRegistry perpendicularRegistry = new PortalRegistry();
        perpendicularWorld.applyChunk(perpendicularRegistry, OVERWORLD, 0, 0);
        perpendicularWorld.applyChunk(perpendicularRegistry, OVERWORLD, 1, 0);
        assertEquals(2, perpendicularRegistry.icons(OVERWORLD).size());

        // Case 5: Different kinds touching across border at same Y.
        final SyntheticWorld mixedKindWorld = new SyntheticWorld(-64, 24);
        mixedKindWorld.fillNetherPortalX(14, 15, 32, 34, 5);
        mixedKindWorld.fillEndPortal(16, 18, 32, 5, 7);
        final PortalRegistry mixedKindRegistry = new PortalRegistry();
        mixedKindWorld.applyChunk(mixedKindRegistry, OVERWORLD, 0, 0);
        mixedKindWorld.applyChunk(mixedKindRegistry, OVERWORLD, 1, 0);
        assertEquals(2, mixedKindRegistry.icons(OVERWORLD).size());
    }

    @Test
    void partialReloadAndDestructionCleanlyUpdateAndRemoveIcons() {
        final SyntheticWorld world = new SyntheticWorld(-64, 24);
        world.fillEndPortal(14, 16, 32, 14, 16);

        final PortalRegistry registry = new PortalRegistry();
        world.applyChunk(registry, OVERWORLD, 0, 0);
        world.applyChunk(registry, OVERWORLD, 1, 0);
        world.applyChunk(registry, OVERWORLD, 0, 1);
        world.applyChunk(registry, OVERWORLD, 1, 1);
        assertEquals(1, registry.icons(OVERWORLD).size());

        // Re-scanning an unchanged chunk is a no-op and keeps the merged icon intact.
        assertFalse(world.applyChunk(registry, OVERWORLD, 0, 0));
        assertEquals(1, registry.icons(OVERWORLD).size());

        // Breaking the northern half leaves the southern two chunks still merged into one icon.
        world.clearBox(14, 16, 32, 32, 14, 15);
        assertTrue(world.applyChunk(registry, OVERWORLD, 0, 0));
        assertTrue(world.applyChunk(registry, OVERWORLD, 1, 0));
        assertFalse(registry.hasMarkersInChunk(OVERWORLD, 0, 0));
        assertFalse(registry.hasMarkersInChunk(OVERWORLD, 1, 0));
        assertEquals(1, registry.icons(OVERWORLD).size());
        assertEquals(15.5, registry.icons(OVERWORLD).get(0).centerX());
        assertEquals(16.5, registry.icons(OVERWORLD).get(0).centerZ());

        // Breaking the remaining blocks removes the icon completely.
        world.clearBox(14, 16, 32, 32, 16, 16);
        assertTrue(world.applyChunk(registry, OVERWORLD, 0, 1));
        assertTrue(world.applyChunk(registry, OVERWORLD, 1, 1));
        assertTrue(registry.icons(OVERWORLD).isEmpty());
        assertTrue(registry.list(OVERWORLD).isEmpty());
    }

    @Test
    void largeSingleChunkPortalGrowsBfsQueueAndCapturesFullBounds() {
        final SyntheticWorld world = new SyntheticWorld(0, 16);
        // 16x21 Nether portal inside one chunk = 336 blocks, exceeding initial queue capacity (32).
        world.fillNetherPortalX(0, 15, 64, 84, 5);
        final List<PortalMarker> found = world.scanChunk(OVERWORLD, 0, 0);
        assertEquals(1, found.size());
        final PortalMarker marker = found.get(0);
        assertEquals(0, marker.minX());
        assertEquals(15, marker.maxX());
        assertEquals(64, marker.minY());
        assertEquals(84, marker.maxY());
        assertEquals(5, marker.minZ());
        assertEquals(5, marker.maxZ());
        assertEquals(PortalAxis.X, marker.axis());
    }

    @Test
    void emptyChunkSkipsSectionReadsEntirely() {
        final AtomicInteger kindReads = new AtomicInteger();
        final List<PortalMarker> found = PortalChunkScanner.scan(
            OVERWORLD, 0, 0,
            new PortalChunkScanner.ChunkBlockView() {
                @Override
                public int sectionCount() {
                    return 24;
                }

                @Override
                public int bottomY() {
                    return -64;
                }

                @Override
                public boolean sectionMayContainPortal(final int sectionIndex) {
                    return false;
                }

                @Override
                public PortalKind kindAt(
                    final int sectionIndex, final int localX, final int localY, final int localZ
                ) {
                    kindReads.incrementAndGet();
                    return null;
                }

                @Override
                public PortalAxis axisAt(
                    final int sectionIndex, final int localX, final int localY, final int localZ
                ) {
                    return PortalAxis.ANY;
                }
            }
        );
        assertTrue(found.isEmpty());
        assertEquals(0, kindReads.get());
    }
}
