package cn.net.rms.confluxmap.core.oblique;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.ShellShape;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import org.junit.jupiter.api.Test;

/**
 * Targeted regression and complex-scenario verification for coarse-LOD (LOD 2–6) 2.5D oblique
 * rasterization with resident {@link ChunkShell}s and K=1 void boundaries.
 *
 * <p>Covers single-layer overhanging domes/arches over dark caverns or void, multi-tier floating
 * bridges, curved floating roofs, steep solid slopes and stratified cliffs across LOD 2–4,
 * terraced islands in void pits, re-grounding back walls/pillars, underground caves, shallow water
 * shorelines, K=1 void island borders, Shell/K=1 chunk boundaries, and all 4 {@link CardinalYaw}
 * orientations.
 */
class ObliqueCoarseShellRasterizerTest {
    private static final WorldIdentity WORLD = new WorldIdentity("local", "coarse-shell-test");
    private static final int VOID_ARGB = 0xFF141822;

    // Distinct, non-overlapping color families for unambiguous pixel classification
    private static final int ARCH_TOP = 0xFFE6DEC8;    // warm cream/beige (arch / dome / roof)
    private static final int ARCH_SIDE = 0xFFB8AF96;
    private static final int GRASS_TOP = 0xFF4CAF50;   // bright green (foreground / background grass)
    private static final int GRASS_SIDE = 0xFF388E3C;
    private static final int ISLAND_TOP = 0xFFE53935;  // vivid red (interior island / terrace)
    private static final int ISLAND_SIDE = 0xFFB71C1C;
    private static final int BALCONY_TOP = 0xFFD81B90; // vivid magenta (second floating tier)
    private static final int BALCONY_SIDE = 0xFFA0146B;
    private static final int CLIFF_TOP = 0xFFFB8C00;   // bright orange (solid cliff / slope / wall)
    private static final int CLIFF_SIDE = 0xFFE65100;
    private static final int WATER_TOP = 0xFF2058B8;   // deep blue (water)
    private static final int WATER_SIDE = 0xFF1A4898;

    private static CompositeColumnView.K1Column solidK1(final int y, final int top, final int side) {
        return new CompositeColumnView.K1Column(
            true, false, (short) y, top, side, false, 0, y, side, 0
        );
    }

    private static CompositeColumnView.K1Column waterK1(final int surfY, final int floorY, final int floorArgb) {
        return new CompositeColumnView.K1Column(
            true, false, (short) surfY, WATER_TOP, WATER_SIDE, true, Math.max(1, surfY - floorY),
            floorY, floorArgb, 0
        );
    }

    private static ObliqueTileRasterizer.BaseTileResult rasterize(
        final CompositeColumnView view,
        final CardinalYaw yaw,
        final int lod,
        final int uTile,
        final int vTile
    ) {
        final ObliqueTileKey key = new ObliqueTileKey(
            WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, yaw, lod, uTile, vTile
        );
        return ObliqueTileRasterizer.rasterizeBaseTile(
            key, ObliqueProjection.liteDefault(yaw), view, new ObliqueTileRasterizer.Scratch()
        );
    }

    private static int[] pixelColumn(final ObliqueTileRasterizer.BaseTileResult res, final int px) {
        final int[] col = new int[ObliqueTileRasterizer.BASE_SIZE];
        for (int py = 0; py < col.length; py++) {
            col[py] = res.basePixels256()[py * ObliqueTileRasterizer.BASE_SIZE + px];
        }
        return col;
    }

    /**
     * Classifies each pixel into a single letter for readable structural assertions:
     * {@code V} void, {@code A} beige arch/roof, {@code G} green grass, {@code I} red island,
     * {@code B} magenta second floating tier, {@code C} orange cliff/back wall, {@code W} water.
     */
    private static char pixelKind(final int argb) {
        if (argb == VOID_ARGB) {
            return 'V';
        }
        final int r = (argb >>> 16) & 0xFF;
        final int g = (argb >>> 8) & 0xFF;
        final int b = argb & 0xFF;
        if (g > r + 20 && g > b + 20) {
            return 'G';
        }
        if (b > r + 25 && b > g) {
            return 'W';
        }
        if (r > g + 40 && b > g + 25) {
            return 'B';
        }
        if (r > g + 50 && g <= b + 25) {
            return 'I';
        }
        if (r > g + 25 && g > b + 20) {
            return 'C';
        }
        if (Math.abs(r - g) <= 22 && r > b + 8) {
            return 'A';
        }
        return '?';
    }

    private static String columnRuns(final ObliqueTileRasterizer.BaseTileResult res, final int px) {
        final int[] col = pixelColumn(res, px);
        final StringBuilder sb = new StringBuilder();
        char cur = 0;
        int start = 0;
        for (int py = 0; py <= col.length; py++) {
            final char next = py == col.length ? 0 : pixelKind(col[py]);
            if (next != cur) {
                if (cur != 0) {
                    sb.append(cur).append(':').append(start).append('-').append(py).append(' ');
                }
                cur = next;
                start = py;
            }
        }
        return sb.toString().trim();
    }

    private static int countKind(final int[] col, final char kind) {
        int count = 0;
        for (final int argb : col) {
            if (pixelKind(argb) == kind) {
                count++;
            }
        }
        return count;
    }

    private static int firstKind(final int[] col, final char kind) {
        for (int py = 0; py < col.length; py++) {
            if (pixelKind(col[py]) == kind) {
                return py;
            }
        }
        return -1;
    }

    private static int lastKind(final int[] col, final char kind) {
        for (int py = col.length - 1; py >= 0; py--) {
            if (pixelKind(col[py]) == kind) {
                return py;
            }
        }
        return -1;
    }

    private static CompositeColumnView buildWorld(
        final int minCx, final int maxCx,
        final int minCz, final int maxCz,
        final boolean withShell,
        final ColumnPopulator populator
    ) {
        final CompositeColumnView view = new CompositeColumnView();
        for (int cz = minCz; cz <= maxCz; cz++) {
            for (int cx = minCx; cx <= maxCx; cx++) {
                final CompositeColumnView.K1Column[] cols = new CompositeColumnView.K1Column[256];
                final ChunkShell.Builder shell = withShell
                    ? new ChunkShell.Builder(ChunkShell.QualityTier.STANDARD, SampleSource.REAL_LIVE, 1L)
                    : null;
                if (shell != null) {
                    shell.chunkWaterArgb(WATER_TOP);
                }
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        final int wx = (cx << 4) + lx;
                        final int wz = (cz << 4) + lz;
                        cols[(lz << 4) | lx] = populator.populate(wx, wz, lx, lz, shell);
                    }
                }
                view.putK1Chunk(cx, cz, cols);
                if (shell != null) {
                    view.putChunkShell(cx, cz, shell.build());
                }
            }
        }
        return view;
    }

    @FunctionalInterface
    private interface ColumnPopulator {
        CompositeColumnView.K1Column populate(
            int wx, int wz, int lx, int lz, ChunkShell.Builder shell
        );
    }

    /**
     * Scenario 1 (direct repro of the reported domed-archway bug):
     * Foreground grass -> single-layer overhanging arch (16-block front lip, 1-block roof interior
     * because buried/dark blocks beneath are absent from ChunkShell) -> hollow dark cavern ->
     * skylight interior island & vertical pillar -> verified across LOD 2, LOD 3, and LOD 4.
     */
    @Test
    void singleLayerFloatingArchRevealsInteriorIslandAndPillarAcrossCoarseLods() {
        // Coordinates chosen so all five bands (A -> V -> I -> V -> G) project inside vTile=-1
        // for LOD 2, LOD 3, and LOD 4.
        final CompositeColumnView view = buildWorld(0, 3, -6, 12, true, (wx, wz, lx, lz, shell) -> {
            // Foreground grass south of the arch (wz >= 36 -> v >= -21.75)
            if (wz >= 36) {
                shell.addSegment(lx, lz, 64, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    GRASS_TOP, GRASS_SIDE, 15, 0, 16);
                return solidK1(64, GRASS_TOP, GRASS_SIDE);
            }
            // Overhanging dome arch spanning wz in [15..35]: single-layer shell!
            if (wz >= 15) {
                final boolean isPillarCol = (wx >= 18 && wx <= 21) && (wz == 32);
                if (isPillarCol) {
                    shell.addSegment(lx, lz, 160, 97, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                        ARCH_TOP, ARCH_SIDE, 15, 0, 16);
                    return solidK1(160, ARCH_TOP, ARCH_SIDE);
                }
                // Front lip at wz=35 has 16-block exposed vertical face [145..160]; interior rows
                // [15..34] have only the 1-block top surface [160..160] (matching live extractor).
                final int thickness = (wz == 35) ? 16 : 1;
                shell.addSegment(lx, lz, 160, thickness, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    ARCH_TOP, ARCH_SIDE, 15, 0, 16);
                return solidK1(160, ARCH_TOP, ARCH_SIDE);
            }
            // Interior island under skylight opening (wz in [-4..10])
            if (wz >= -4 && wz <= 10) {
                final int thickness = (wz == 10) ? 10 : 1;
                shell.addSegment(lx, lz, 85, thickness, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    ISLAND_TOP, ISLAND_SIDE, 15, 0, 16);
                return solidK1(85, ISLAND_TOP, ISLAND_SIDE);
            }
            return CompositeColumnView.K1Column.VOID;
        });

        for (final int lod : new int[] {2, 3, 4}) {
            final int step = 1 << (lod - 2);
            final ObliqueTileRasterizer.BaseTileResult res = rasterize(view, CardinalYaw.NORTH, lod, 0, -1);

            // Open archway column (wx = 32 -> px = 32 / step):
            // Must show arch (A), open void (V), interior red island (I), open void (V), foreground grass (G).
            final int openPx = 32 / step;
            final int[] openCol = pixelColumn(res, openPx);
            final String openRuns = columnRuns(res, openPx);
            final int archLast = lastKind(openCol, 'A');
            final int islandFirst = firstKind(openCol, 'I');
            final int islandLast = lastKind(openCol, 'I');
            final int grassFirst = firstKind(openCol, 'G');

            assertTrue(archLast >= 0, "LOD " + lod + " must render the arch roof (" + openRuns + ")");
            assertTrue(islandFirst > archLast + 1,
                "LOD " + lod + " must leave an open archway below the arch revealing the interior island (" + openRuns + ")");
            assertTrue(grassFirst > islandLast + 1,
                "LOD " + lod + " must keep the pit open between the island and foreground grass (" + openRuns + ")");
            assertTrue(countKind(openCol, 'A') < (grassFirst - firstKind(openCol, 'A')) / 2,
                "LOD " + lod + " arch must not extrude into a solid wall (" + openRuns + ")");

            // Pillar column (wx = 19 -> px = 19 / step) at LOD 2 & LOD 3:
            // Supporting pillar at wz=32 reaches all the way down to y=64 (leaving only the 3-block
            // pit trench wz=33..35 between pillar base and foreground grass at wz=36).
            if (lod <= 3) {
                final int pillarPx = 19 / step;
                final int[] pillarCol = pixelColumn(res, pillarPx);
                final String pillarRuns = columnRuns(res, pillarPx);
                final int pArchFirst = firstKind(pillarCol, 'A');
                final int pArchLast = lastKind(pillarCol, 'A');
                final int pGrassFirst = firstKind(pillarCol, 'G');
                assertTrue(pArchFirst >= 0 && pGrassFirst > pArchFirst,
                    "LOD " + lod + " pillar column must show arch and grass (" + pillarRuns + ")");
                // Pillar must be a single unbroken solid column reaching almost to the grass line
                for (int py = pArchFirst; py <= pArchLast; py++) {
                    assertEquals('A', pixelKind(pillarCol[py]),
                        "LOD " + lod + " supporting pillar must stay solid at py=" + py + " (" + pillarRuns + ")");
                }
                assertTrue(pArchLast >= pGrassFirst - (4 / step) - 1,
                    "LOD " + lod + " supporting pillar must descend to y=64 base (" + pillarRuns + ")");
            }
        }
    }

    /**
     * Scenario 2: Curved rising & descending single-layer floating dome roof over foreground grass
     * and void. At LOD 2, LOD 3, and LOD 4 the curved dome surface must have zero internal holes
     * while keeping the archway completely open below it.
     */
    @Test
    void curvedFloatingDomeRoofStaysWatertightWithoutDownwardExtrusionAcrossLods() {
        final CompositeColumnView view = buildWorld(0, 3, -6, 12, true, (wx, wz, lx, lz, shell) -> {
            if (wz >= 40) {
                shell.addSegment(lx, lz, 64, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    GRASS_TOP, GRASS_SIDE, 15, 0, 16);
                return solidK1(64, GRASS_TOP, GRASS_SIDE);
            }
            // Curved arch wz in [8..39]: rises 2 blocks/step from y=132 at wz=39 up to y=164 at wz=23,
            // then descends back to y=134 at wz=8.
            if (wz >= 8) {
                final int distFromApex = Math.abs(wz - 23);
                final int topY = 164 - distFromApex * 2;
                final int thickness = (wz == 39) ? 6 : 2;
                shell.addSegment(lx, lz, topY, thickness, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    ARCH_TOP, ARCH_SIDE, 15, 0, 16);
                return solidK1(topY, ARCH_TOP, ARCH_SIDE);
            }
            return CompositeColumnView.K1Column.VOID;
        });

        for (final int lod : new int[] {2, 3, 4}) {
            final int px = 24 / (1 << (lod - 2));
            final ObliqueTileRasterizer.BaseTileResult res = rasterize(view, CardinalYaw.NORTH, lod, 0, -1);
            final int[] col = pixelColumn(res, px);
            final String runs = columnRuns(res, px);
            final int archFirst = firstKind(col, 'A');
            final int archLast = lastKind(col, 'A');
            final int grassFirst = firstKind(col, 'G');

            assertTrue(archFirst >= 0 && archLast > archFirst,
                "LOD " + lod + " curved dome must be visible (" + runs + ")");
            for (int py = archFirst; py <= archLast; py++) {
                assertEquals('A', pixelKind(col[py]),
                    "LOD " + lod + " curved dome must not crack at py=" + py + " (" + runs + ")");
            }
            assertTrue(grassFirst > archLast + 4,
                "LOD " + lod + " curved dome must leave open cavity above foreground grass (" + runs + ")");
            for (int py = archLast + 1; py < grassFirst; py++) {
                assertEquals('V', pixelKind(col[py]),
                    "LOD " + lod + " cavity under curved dome must stay open at py=" + py + " (" + runs + ")");
            }
        }
    }

    /**
     * Scenario 3 (Bug #3 regression): Double-decker floating structure (upper beige bridge + lower
     * magenta balcony, both floating above foreground grass with no ground layer underneath).
     * Neither the upper bridge nor the lower balcony may extrude into a solid wall.
     */
    @Test
    void multiTierStackedFloatingStructuresPreserveBothOpenGaps() {
        final CompositeColumnView view = buildWorld(0, 2, -4, 12, true, (wx, wz, lx, lz, shell) -> {
            if (wz >= 36) {
                shell.addSegment(lx, lz, 64, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    GRASS_TOP, GRASS_SIDE, 15, 0, 16);
                return solidK1(64, GRASS_TOP, GRASS_SIDE);
            }
            if (wz >= 16) {
                // Upper floating bridge [176..180]
                shell.addSegment(lx, lz, 180, 5, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    ARCH_TOP, ARCH_SIDE, 15, 0, 16);
                // Lower floating balcony [116..120] — groundIdx (end - 1), yet still floating!
                shell.addSegment(lx, lz, 120, 5, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    BALCONY_TOP, BALCONY_SIDE, 15, 0, 55);
                return solidK1(180, ARCH_TOP, ARCH_SIDE);
            }
            return CompositeColumnView.K1Column.VOID;
        });

        for (final int lod : new int[] {2, 3}) {
            final int px = 20 / (1 << (lod - 2));
            final ObliqueTileRasterizer.BaseTileResult res = rasterize(view, CardinalYaw.NORTH, lod, 0, -1);
            final int[] col = pixelColumn(res, px);
            final String runs = columnRuns(res, px);
            final int upperLast = lastKind(col, 'A');
            final int lowerFirst = firstKind(col, 'B');
            final int lowerLast = lastKind(col, 'B');
            final int grassFirst = firstKind(col, 'G');

            assertTrue(upperLast >= 0, "LOD " + lod + " upper bridge must be visible (" + runs + ")");
            assertTrue(lowerFirst > upperLast + 4,
                "LOD " + lod + " must keep open gap between upper bridge and lower balcony (" + runs + ")");
            assertTrue(grassFirst > lowerLast + 4,
                "LOD " + lod + " lower floating balcony must NOT extrude down to foreground grass (" + runs + ")");
            for (int py = upperLast + 1; py < lowerFirst; py++) {
                assertEquals('V', pixelKind(col[py]), "Expected open air between decks at py=" + py + " (" + runs + ")");
            }
            for (int py = lowerLast + 1; py < grassFirst; py++) {
                assertEquals('V', pixelKind(col[py]), "Expected open air below lower balcony at py=" + py + " (" + runs + ")");
            }
        }
    }

    /**
     * Scenario 4: Solid steep mountain (3:1 slope) AND a sheer 60-block stratified cliff (grass +
     * dirt + stone) topped by a flat plateau, all with resident {@link ChunkShell}s.
     * Must stay 100% watertight with zero void cracks at LOD 2, LOD 3, and LOD 4.
     */
    @Test
    void solidSteepSlopeAndStratifiedCliffWithResidentShellStayWatertightAcrossLods() {
        // Extend world far enough north (minCz=-80 -> wz=-1280) to cover the full LOD 4 vTile=-1 span.
        final CompositeColumnView view = buildWorld(0, 3, -80, 16, true, (wx, wz, lx, lz, shell) -> {
            if (wz >= 60) {
                shell.addSegment(lx, lz, 64, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    GRASS_TOP, GRASS_SIDE, 15, 0, 16);
                return solidK1(64, GRASS_TOP, GRASS_SIDE);
            }
            // Steep 3:1 solid mountain slope wz in [40..59]: rises from y=67 up to y=124
            if (wz >= 40) {
                final int topY = 64 + (60 - wz) * 3;
                shell.addSegment(lx, lz, topY, 3, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    CLIFF_TOP, CLIFF_SIDE, 15, 0, 16);
                return solidK1(topY, CLIFF_TOP, CLIFF_SIDE);
            }
            // Flat mid-plateau wz in [20..39] at y=124
            if (wz >= 20) {
                shell.addSegment(lx, lz, 124, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    GRASS_TOP, GRASS_SIDE, 15, 0, 16);
                return solidK1(124, GRASS_TOP, GRASS_SIDE);
            }
            // Sheer 60-block stratified cliff at wz=19 rising from y=124 to y=184 in 3 separate nodes
            if (wz == 19) {
                shell.addSegment(lx, lz, 184, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    GRASS_TOP, GRASS_SIDE, 15, 0, 16);
                shell.addSegment(lx, lz, 183, 3, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    CLIFF_TOP, CLIFF_SIDE, 15, 0, 0);
                shell.addSegment(lx, lz, 180, 56, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    ARCH_TOP, ARCH_SIDE, 15, 0, 0);
                return solidK1(184, GRASS_TOP, GRASS_SIDE);
            }
            // High plateau behind the stratified cliff (wz < 19) at y=184 (1-block shell)
            shell.addSegment(lx, lz, 184, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                GRASS_TOP, GRASS_SIDE, 15, 0, 16);
            return solidK1(184, GRASS_TOP, GRASS_SIDE);
        });

        for (final int lod : new int[] {2, 3, 4}) {
            final int px = 24 / (1 << (lod - 2));
            final ObliqueTileRasterizer.BaseTileResult res = rasterize(view, CardinalYaw.NORTH, lod, 0, -1);
            final int[] col = pixelColumn(res, px);
            final String runs = columnRuns(res, px);
            assertEquals(0, countKind(col, 'V'),
                "LOD " + lod + " solid steep slope + stratified cliff must have ZERO void cracks (" + runs + ")");
            assertTrue(countKind(col, 'C') > 0 && countKind(col, 'G') > 0,
                "LOD " + lod + " must show both steep slope and plateau (" + runs + ")");
        }
    }

    /**
     * Scenario 5: Terraced sloped island completely surrounded by void (matching the interior
     * island of Image 2). Must stay watertight across its sloped steps at LOD 2–4 while
     * never extruding downward into the void below its southern edge.
     */
    @Test
    void terracedIslandInVoidStaysWatertightWithoutExtrudingIntoVoid() {
        final CompositeColumnView view = buildWorld(0, 3, -4, 8, true, (wx, wz, lx, lz, shell) -> {
            // South edge wz=24 at y=80 projects to v=(24-81)*0.75 = -42.75 (well above tile bottom v=0!)
            if (wz >= -8 && wz <= 24) {
                final int topY = 80 + (24 - wz) * 2;
                final int thickness = (wz == 24) ? 6 : 2;
                shell.addSegment(lx, lz, topY, thickness, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    ISLAND_TOP, ISLAND_SIDE, 15, 0, 16);
                return solidK1(topY, ISLAND_TOP, ISLAND_SIDE);
            }
            return CompositeColumnView.K1Column.VOID;
        });

        for (final int lod : new int[] {2, 3, 4}) {
            final int px = 24 / (1 << (lod - 2));
            final ObliqueTileRasterizer.BaseTileResult res = rasterize(view, CardinalYaw.NORTH, lod, 0, -1);
            final int[] col = pixelColumn(res, px);
            final String runs = columnRuns(res, px);
            final int firstI = firstKind(col, 'I');
            final int lastI = lastKind(col, 'I');

            assertTrue(firstI > 0 && lastI > firstI,
                "LOD " + lod + " terraced island must be visible (" + runs + ")");
            for (int py = firstI; py <= lastI; py++) {
                assertEquals('I', pixelKind(col[py]),
                    "LOD " + lod + " terraced island slope must not crack at py=" + py + " (" + runs + ")");
            }
            assertTrue(lastI < ObliqueTileRasterizer.BASE_SIZE - 8,
                "LOD " + lod + " island must NOT extrude down into the void below it (" + runs + ")");
            for (int py = lastI + 1; py < ObliqueTileRasterizer.BASE_SIZE; py++) {
                assertEquals('V', pixelKind(col[py]),
                    "LOD " + lod + " void below island must remain clean at py=" + py + " (" + runs + ")");
            }
        }
    }

    /**
     * Scenario 6: Solid back wall re-grounding behind a floating arch.
     * Tests both (a) a floating arch over continuous grass floor leading into a solid orange back
     * wall (zero void pixels anywhere), and (b) a single-layer floating arch over a dark void pit
     * leading into a solid orange back wall + plateau (back wall visible inside archway, plateau
     * behind it watertight, pit trench in front of back wall preserved).
     */
    @Test
    void solidBackWallBehindFloatingArchRegroundsWithoutOverwritingFrontArch() {
        // (a) Continuous grass floor underneath the arch -> zero void pixels
        final CompositeColumnView flooredArch = buildWorld(0, 2, -48, 12, true, (wx, wz, lx, lz, shell) -> {
            if (wz >= 36) {
                shell.addSegment(lx, lz, 64, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    GRASS_TOP, GRASS_SIDE, 15, 0, 16);
                return solidK1(64, GRASS_TOP, GRASS_SIDE);
            }
            if (wz >= 20) {
                final int thickness = (wz == 35) ? 10 : 1;
                shell.addSegment(lx, lz, 160, thickness, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    ARCH_TOP, ARCH_SIDE, 15, 0, 16);
                shell.addSegment(lx, lz, 64, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    GRASS_TOP, GRASS_SIDE, 15, 0, 85);
                return solidK1(160, ARCH_TOP, ARCH_SIDE);
            }
            if (wz == 19) {
                shell.addSegment(lx, lz, 160, 97, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    CLIFF_TOP, CLIFF_SIDE, 15, 0, 16);
                return solidK1(160, CLIFF_TOP, CLIFF_SIDE);
            }
            shell.addSegment(lx, lz, 160, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                CLIFF_TOP, CLIFF_SIDE, 15, 0, 16);
            return solidK1(160, CLIFF_TOP, CLIFF_SIDE);
        });

        for (final int lod : new int[] {2, 3}) {
            final int px = 20 / (1 << (lod - 2));
            final ObliqueTileRasterizer.BaseTileResult res = rasterize(flooredArch, CardinalYaw.NORTH, lod, 0, -1);
            final int[] col = pixelColumn(res, px);
            final String runs = columnRuns(res, px);
            assertEquals(0, countKind(col, 'V'),
                "LOD " + lod + " floored arch + back wall + plateau must seal with zero void (" + runs + ")");
            final int archFirst = firstKind(col, 'A');
            final int archLast = lastKind(col, 'A');
            final int grassFirst = firstKind(col, 'G');
            assertTrue(archFirst > 0 && archLast > archFirst,
                "LOD " + lod + " closer front arch must stay visible in front of back wall (" + runs + ")");
            assertTrue(grassFirst > archLast + 10,
                "LOD " + lod + " orange back wall must be visible inside the archway (" + runs + ")");
            for (int py = archLast + 1; py < grassFirst; py++) {
                assertEquals('C', pixelKind(col[py]),
                    "LOD " + lod + " interior archway must show orange back wall at py=" + py + " (" + runs + ")");
            }
        }

        // (b) Single-layer arch over void pit -> back wall re-grounds plateau behind it with zero
        // cracks above the arch while preserving the open pit floor between back wall and grass
        final CompositeColumnView pitArch = buildWorld(0, 2, -48, 12, true, (wx, wz, lx, lz, shell) -> {
            if (wz >= 36) {
                shell.addSegment(lx, lz, 64, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    GRASS_TOP, GRASS_SIDE, 15, 0, 16);
                return solidK1(64, GRASS_TOP, GRASS_SIDE);
            }
            if (wz >= 20) {
                final int thickness = (wz == 35) ? 10 : 1;
                shell.addSegment(lx, lz, 160, thickness, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    ARCH_TOP, ARCH_SIDE, 15, 0, 16);
                return solidK1(160, ARCH_TOP, ARCH_SIDE);
            }
            if (wz == 19) {
                shell.addSegment(lx, lz, 160, 97, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    CLIFF_TOP, CLIFF_SIDE, 15, 0, 16);
                return solidK1(160, CLIFF_TOP, CLIFF_SIDE);
            }
            shell.addSegment(lx, lz, 160, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                CLIFF_TOP, CLIFF_SIDE, 15, 0, 16);
            return solidK1(160, CLIFF_TOP, CLIFF_SIDE);
        });
        final ObliqueTileRasterizer.BaseTileResult pitRes = rasterize(pitArch, CardinalYaw.NORTH, 2, 0, -1);
        final int[] pitCol = pixelColumn(pitRes, 20);
        final String pitRuns = columnRuns(pitRes, 20);
        final int pitArchFirst = firstKind(pitCol, 'A');
        final int pitArchLast = lastKind(pitCol, 'A');
        final int pitGrassFirst = firstKind(pitCol, 'G');
        // Plateau behind back wall (0..pitArchFirst) must be 100% solid orange (re-grounded!)
        for (int py = 0; py < pitArchFirst; py++) {
            assertEquals('C', pixelKind(pitCol[py]),
                "Plateau behind back wall must stay watertight at py=" + py + " (" + pitRuns + ")");
        }
        // Back wall must be visible directly below the front arch lip, above the open pit trench
        assertEquals('C', pixelKind(pitCol[pitArchLast + 1]),
            "Back wall must show inside archway (" + pitRuns + ")");
        assertEquals('V', pixelKind(pitCol[pitGrassFirst - 1]),
            "Unfloored pit trench in front of back wall must remain open (" + pitRuns + ")");
    }

    /**
     * Scenario 7: Ground with an underground lit cave layer (including a high cave right beneath a
     * rising hill) in {@link ChunkShell}. The hidden cave layer must never corrupt
     * {@code prevGroundTopY} or break watertightness on the surface hill behind it.
     */
    @Test
    void undergroundCaveLayerDoesNotBreakSurfaceGrounding() {
        final CompositeColumnView view = buildWorld(0, 3, -80, 16, true, (wx, wz, lx, lz, shell) -> {
            if (wz >= 40) {
                shell.addSegment(lx, lz, 64, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    GRASS_TOP, GRASS_SIDE, 15, 0, 16);
                shell.addSegment(lx, lz, 20, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    ISLAND_TOP, ISLAND_SIDE, 0, 12, 43);
                return solidK1(64, GRASS_TOP, GRASS_SIDE);
            }
            final int topY = Math.min(130, 64 + (40 - wz) * 2);
            shell.addSegment(lx, lz, topY, 2, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                CLIFF_TOP, CLIFF_SIDE, 15, 0, 16);
            // Add a high lit cave inside the rising hill to verify in-loop horizonPy pruning
            if (topY >= 90) {
                shell.addSegment(lx, lz, topY - 12, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    ISLAND_TOP, ISLAND_SIDE, 0, 12, 9);
            }
            return solidK1(topY, CLIFF_TOP, CLIFF_SIDE);
        });

        for (final int lod : new int[] {2, 4}) {
            final int px = 24 / (1 << (lod - 2));
            final ObliqueTileRasterizer.BaseTileResult res = rasterize(view, CardinalYaw.NORTH, lod, 0, -1);
            final int[] col = pixelColumn(res, px);
            final String runs = columnRuns(res, px);
            assertEquals(0, countKind(col, 'V'),
                "LOD " + lod + " surface hill behind cave-underlain grass must have zero void gaps (" + runs + ")");
            assertEquals(0, countKind(col, 'I'),
                "LOD " + lod + " underground cave must remain hidden beneath solid ground (" + runs + ")");
        }
    }

    /**
     * Scenario 8 (direct repro of the bottom-left world-edge curtain in Image 3):
     * A pure K=1 island (no resident {@link ChunkShell}) sitting above void in the middle of a tile,
     * with a rising hill on top of it. The south edge must keep its bounded skirt without extruding
     * a vertical curtain down to {@code py = 255}, while the hill on the island remains watertight.
     */
    @Test
    void k1IslandOverVoidDoesNotExtrudeCurtainToTileBottom() {
        final CompositeColumnView view = buildWorld(0, 3, -4, 8, false, (wx, wz, lx, lz, shell) -> {
            // South edge wz=30 at y=80 projects to v=(30-81)*0.75 = -38.25 (well inside vTile=-1)
            if (wz >= -6 && wz <= 30) {
                final int topY = (wz >= 22) ? 80 : Math.min(116, 80 + (22 - wz) * 2);
                return solidK1(topY, CLIFF_TOP, CLIFF_SIDE);
            }
            return CompositeColumnView.K1Column.VOID;
        });

        for (final int lod : new int[] {2, 4}) {
            final int px = 24 / (1 << (lod - 2));
            final ObliqueTileRasterizer.BaseTileResult res = rasterize(view, CardinalYaw.NORTH, lod, 0, -1);
            final int[] col = pixelColumn(res, px);
            final String runs = columnRuns(res, px);
            final int firstC = firstKind(col, 'C');
            final int lastC = lastKind(col, 'C');

            assertTrue(firstC > 0 && lastC > firstC,
                "LOD " + lod + " K=1 island must be visible (" + runs + ")");
            for (int py = firstC; py <= lastC; py++) {
                assertEquals('C', pixelKind(col[py]),
                    "LOD " + lod + " K=1 island hill must stay watertight at py=" + py + " (" + runs + ")");
            }
            assertTrue(lastC < ObliqueTileRasterizer.BASE_SIZE - 8,
                "LOD " + lod + " K=1 island over void must NOT extrude to tile bottom (" + runs + ")");
            for (int py = lastC + 1; py < ObliqueTileRasterizer.BASE_SIZE; py++) {
                assertEquals('V', pixelKind(col[py]),
                    "LOD " + lod + " void below K=1 island must remain clean at py=" + py + " (" + runs + ")");
            }
        }
    }

    /**
     * Scenario 9: Mixed resident-shell and K=1-only chunk boundaries:
     * (a) Floating arch starts in a resident-shell chunk (cz=2) and continues into a K=1 chunk (cz=1):
     *     must not drop a phantom wall right at the chunk border.
     * (b) Solid cliff starts in a K=1 chunk (cz>=3) and continues into a resident-shell chunk (cz<=2):
     *     must remain 100% watertight across the chunk border.
     */
    @Test
    void mixedShellAndK1ChunkBoundariesStayCleanAndWatertight() {
        // (a) Shell -> K=1 mid-arch (cz>=2 has shell, cz<=1 is K=1 only)
        final CompositeColumnView archBoundary = new CompositeColumnView();
        for (int cz = -4; cz <= 12; cz++) {
            for (int cx = 0; cx <= 2; cx++) {
                final boolean hasShell = (cz >= 2);
                final CompositeColumnView.K1Column[] cols = new CompositeColumnView.K1Column[256];
                final ChunkShell.Builder shell = hasShell
                    ? new ChunkShell.Builder(ChunkShell.QualityTier.STANDARD, SampleSource.REAL_LIVE, 1L)
                    : null;
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        final int wz = (cz << 4) + lz;
                        if (wz >= 40) {
                            if (shell != null) {
                                shell.addSegment(lx, lz, 64, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                                    GRASS_TOP, GRASS_SIDE, 15, 0, 16);
                            }
                            cols[(lz << 4) | lx] = solidK1(64, GRASS_TOP, GRASS_SIDE);
                        } else if (wz >= 20) {
                            if (shell != null) {
                                final int thickness = (wz == 39) ? 10 : 1;
                                shell.addSegment(lx, lz, 160, thickness, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                                    ARCH_TOP, ARCH_SIDE, 15, 0, 16);
                            }
                            cols[(lz << 4) | lx] = solidK1(160, ARCH_TOP, ARCH_SIDE);
                        } else {
                            cols[(lz << 4) | lx] = CompositeColumnView.K1Column.VOID;
                        }
                    }
                }
                archBoundary.putK1Chunk(cx, cz, cols);
                if (shell != null) {
                    archBoundary.putChunkShell(cx, cz, shell.build());
                }
            }
        }
        final ObliqueTileRasterizer.BaseTileResult archRes = rasterize(archBoundary, CardinalYaw.NORTH, 2, 0, -1);
        final int[] archCol = pixelColumn(archRes, 20);
        final String archRuns = columnRuns(archRes, 20);
        final int archLast = lastKind(archCol, 'A');
        final int grassFirst = firstKind(archCol, 'G');
        assertTrue(archLast >= 0 && grassFirst > archLast + 10,
            "Shell->K=1 mid-arch seam must not drop a wall to foreground grass (" + archRuns + ")");

        // (b) K=1 -> Shell mid-cliff (cz>=3 is K=1, cz<=2 has shell)
        final CompositeColumnView cliffBoundary = new CompositeColumnView();
        for (int cz = -24; cz <= 12; cz++) {
            for (int cx = 0; cx <= 2; cx++) {
                final boolean hasShell = (cz <= 2);
                final CompositeColumnView.K1Column[] cols = new CompositeColumnView.K1Column[256];
                final ChunkShell.Builder shell = hasShell
                    ? new ChunkShell.Builder(ChunkShell.QualityTier.STANDARD, SampleSource.REAL_LIVE, 1L)
                    : null;
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        final int wz = (cz << 4) + lz;
                        if (wz >= 52) {
                            cols[(lz << 4) | lx] = solidK1(64, GRASS_TOP, GRASS_SIDE);
                        } else {
                            final int topY = Math.min(120, 64 + (52 - wz) * 2);
                            if (shell != null) {
                                shell.addSegment(lx, lz, topY, 2, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                                    CLIFF_TOP, CLIFF_SIDE, 15, 0, 16);
                            }
                            cols[(lz << 4) | lx] = solidK1(topY, CLIFF_TOP, CLIFF_SIDE);
                        }
                    }
                }
                cliffBoundary.putK1Chunk(cx, cz, cols);
                if (shell != null) {
                    cliffBoundary.putChunkShell(cx, cz, shell.build());
                }
            }
        }
        final ObliqueTileRasterizer.BaseTileResult cliffRes = rasterize(cliffBoundary, CardinalYaw.NORTH, 2, 0, -1);
        final int[] cliffCol = pixelColumn(cliffRes, 20);
        assertEquals(0, countKind(cliffCol, 'V'),
            "K=1->Shell cliff seam must be 100% watertight (" + columnRuns(cliffRes, 20) + ")");
    }

    /**
     * Scenario 10: Rotation invariance across all 4 {@link CardinalYaw} values (NORTH, EAST,
     * SOUTH, WEST) at both LOD 2 (step=1) and LOD 4 (step=4). Verifies both the single-layer
     * floating arch + interior island AND the step-bridge slope resolution with negated/swapped axes.
     */
    @Test
    void floatingArchAndInteriorIslandWorkIdenticallyAcrossAllFourCardinalYaws() {
        for (final CardinalYaw yaw : CardinalYaw.values()) {
            final CompositeColumnView view = new CompositeColumnView();
            int minCx = Integer.MAX_VALUE;
            int maxCx = Integer.MIN_VALUE;
            int minCz = Integer.MAX_VALUE;
            int maxCz = Integer.MIN_VALUE;
            for (final double[] corner : new double[][] {{-32, -120}, {288, -120}, {-32, 220}, {288, 220}}) {
                final int wx = (int) Math.floor(yaw.viewToWorldX(corner[0], corner[1]));
                final int wz = (int) Math.floor(yaw.viewToWorldZ(corner[0], corner[1]));
                minCx = Math.min(minCx, wx >> 4);
                maxCx = Math.max(maxCx, wx >> 4);
                minCz = Math.min(minCz, wz >> 4);
                maxCz = Math.max(maxCz, wz >> 4);
            }
            for (int cz = minCz; cz <= maxCz; cz++) {
                for (int cx = minCx; cx <= maxCx; cx++) {
                    final CompositeColumnView.K1Column[] cols = new CompositeColumnView.K1Column[256];
                    final ChunkShell.Builder shell = new ChunkShell.Builder(
                        ChunkShell.QualityTier.STANDARD, SampleSource.REAL_LIVE, 1L
                    );
                    for (int lz = 0; lz < 16; lz++) {
                        for (int lx = 0; lx < 16; lx++) {
                            final int wx = (cx << 4) + lx;
                            final int wz = (cz << 4) + lz;
                            final int rz = (int) Math.floor(yaw.worldToRz(wx + 0.5, wz + 0.5));
                            if (rz >= 36) {
                                shell.addSegment(lx, lz, 64, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                                    GRASS_TOP, GRASS_SIDE, 15, 0, 16);
                                cols[(lz << 4) | lx] = solidK1(64, GRASS_TOP, GRASS_SIDE);
                            } else if (rz >= 15) {
                                final int thickness = (rz == 35) ? 14 : 1;
                                shell.addSegment(lx, lz, 160, thickness, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                                    ARCH_TOP, ARCH_SIDE, 15, 0, 16);
                                cols[(lz << 4) | lx] = solidK1(160, ARCH_TOP, ARCH_SIDE);
                            } else if (rz >= -4 && rz <= 10) {
                                final int topY = 75 + (10 - rz);
                                final int thickness = (rz == 10) ? 6 : 2;
                                shell.addSegment(lx, lz, topY, thickness, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                                    ISLAND_TOP, ISLAND_SIDE, 15, 0, 16);
                                cols[(lz << 4) | lx] = solidK1(topY, ISLAND_TOP, ISLAND_SIDE);
                            } else {
                                cols[(lz << 4) | lx] = CompositeColumnView.K1Column.VOID;
                            }
                        }
                    }
                    view.putK1Chunk(cx, cz, cols);
                    view.putChunkShell(cx, cz, shell.build());
                }
            }

            for (final int lod : new int[] {2, 4}) {
                final int px = 32 / (1 << (lod - 2));
                final ObliqueTileRasterizer.BaseTileResult res = rasterize(view, yaw, lod, 0, -1);
                final int[] col = pixelColumn(res, px);
                final String runs = columnRuns(res, px);
                final int archLast = lastKind(col, 'A');
                final int islandFirst = firstKind(col, 'I');
                final int islandLast = lastKind(col, 'I');
                final int grassFirst = firstKind(col, 'G');

                assertTrue(archLast >= 0, yaw + " LOD " + lod + ": arch missing (" + runs + ")");
                assertTrue(islandFirst > archLast + 1,
                    yaw + " LOD " + lod + ": archway below roof must stay open (" + runs + ")");
                assertTrue(grassFirst > islandLast + 1,
                    yaw + " LOD " + lod + ": pit below island must stay open (" + runs + ")");
                for (int py = islandFirst; py <= islandLast; py++) {
                    assertEquals('I', pixelKind(col[py]),
                        yaw + " LOD " + lod + ": sloped interior island must stay watertight at py=" + py + " (" + runs + ")");
                }
            }
        }
    }

    /**
     * Scenario 11: 1-block-deep shallow water shoreline with resident {@link ChunkShell} (fluid
     * node directly resting on seafloor node at {@code yTop - 1}) must stay grounded as water
     * without leaking raw seafloor slivers or void cracks into the shoreline transition.
     */
    @Test
    void shallowOneBlockWaterShorelineStaysGroundedAsWater() {
        // Cover full LOD 3 vTile=-1 north span (minCz=-44 -> wz=-704)
        final CompositeColumnView view = buildWorld(0, 2, -44, 12, true, (wx, wz, lx, lz, shell) -> {
            if (wz >= 30) {
                shell.addSegment(lx, lz, 64, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    GRASS_TOP, GRASS_SIDE, 15, 0, 16);
                return solidK1(64, GRASS_TOP, GRASS_SIDE);
            }
            if (wz >= 0) {
                // 1-block shallow water at y=63 resting directly on red seafloor at y=62
                shell.addSegment(lx, lz, 63, 1, ShellShape.FLUID_SURFACE,
                    ShellShape.fluidSurfaceMeta(14, false, 1),
                    (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT),
                    WATER_TOP, WATER_SIDE, 15, 0, 16);
                shell.addSegment(lx, lz, 62, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    ISLAND_TOP, ISLAND_SIDE, 12, 0, 0);
                return waterK1(63, 62, ISLAND_TOP);
            }
            // Bank rising behind the shallow pond
            shell.addSegment(lx, lz, 70, 8, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                GRASS_TOP, GRASS_SIDE, 15, 0, 16);
            return solidK1(70, GRASS_TOP, GRASS_SIDE);
        });

        for (final int lod : new int[] {2, 3}) {
            final int px = 20 / (1 << (lod - 2));
            final ObliqueTileRasterizer.BaseTileResult res = rasterize(view, CardinalYaw.NORTH, lod, 0, -1);
            final int[] col = pixelColumn(res, px);
            final String runs = columnRuns(res, px);
            assertEquals(0, countKind(col, 'V'),
                "LOD " + lod + " shallow water shoreline must have zero void cracks (" + runs + ")");
            assertEquals(0, countKind(col, 'I'),
                "LOD " + lod + " shallow water must not leak unblended red seafloor slivers (" + runs + ")");
        }
    }

    /**
     * Scenario 12: Highest coarse LODs (LOD 5 step=8 and LOD 6 step=16) with a large single-layer
     * floating dome arch over foreground grass + interior island. Confirms step-bridge resolution
     * scales cleanly up to 16-block stride without extruding overhangs.
     */
    @Test
    void lod5AndLod6PreserveLargeFloatingArchAndOpenCavity() {
        // Large-scale arch spanning wz in [-40..40] at y=280 (lip 24 blocks thick) over grass at y=64
        final CompositeColumnView view = buildWorld(0, 3, -16, 12, true, (wx, wz, lx, lz, shell) -> {
            if (wz >= 41) {
                shell.addSegment(lx, lz, 64, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    GRASS_TOP, GRASS_SIDE, 15, 0, 16);
                return solidK1(64, GRASS_TOP, GRASS_SIDE);
            }
            if (wz >= -40) {
                final int thickness = (wz == 40) ? 24 : 1;
                shell.addSegment(lx, lz, 280, thickness, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    ARCH_TOP, ARCH_SIDE, 15, 0, 16);
                return solidK1(280, ARCH_TOP, ARCH_SIDE);
            }
            if (wz >= -110 && wz <= -60) {
                final int thickness = (wz == -60) ? 20 : 1;
                shell.addSegment(lx, lz, 40, thickness, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    ISLAND_TOP, ISLAND_SIDE, 15, 0, 16);
                return solidK1(40, ISLAND_TOP, ISLAND_SIDE);
            }
            return CompositeColumnView.K1Column.VOID;
        });

        for (final int lod : new int[] {5, 6}) {
            final int step = 1 << (lod - 2);
            final int px = 32 / step;
            final ObliqueTileRasterizer.BaseTileResult res = rasterize(view, CardinalYaw.NORTH, lod, 0, -1);
            final int[] col = pixelColumn(res, px);
            final String runs = columnRuns(res, px);
            final int archLast = lastKind(col, 'A');
            final int islandFirst = firstKind(col, 'I');
            final int islandLast = lastKind(col, 'I');
            final int grassFirst = firstKind(col, 'G');
            assertTrue(archLast >= 0, "LOD " + lod + " arch must be visible (" + runs + ")");
            assertTrue(islandFirst > archLast + 1,
                "LOD " + lod + " must leave open archway between arch and interior island (" + runs + ")");
            assertTrue(grassFirst > islandLast + 1,
                "LOD " + lod + " must leave open pit between interior island and foreground grass (" + runs + ")");
        }
    }
}
