package cn.net.rms.confluxmap.core.oblique;

import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.ShellShape;
import cn.net.rms.confluxmap.core.model.SampleSource;

/**
 * Rich synthetic multi-layer voxel worlds and edge-case fixtures covering every Step 1 requirement
 * of {@code confluxmap_0_2_0_2_5d_architecture_14.md}:
 * <ul>
 *   <li>All 11 {@link ShellShape} categories (double-deck arch bridge, natural side-open cliff arch,
 *       multi-material stratified cliff, separated floating platform + aqueduct waterfall, 1-8 layer
 *       snow terrace + carpets, 9-bit walls, waterlogged stairs, volumetric multi-layer trees,
 *       double-sided cutout {@code CROSS_PLANT} flowers/ferns, torches/lanterns/chests, rails/vines).</li>
 *   <li>Sparse 384-block spire fixture + demolition shadow-invalidation test.</li>
 *   <li>Worst-case 256-chunk {@code DEEP (K=16)} {@code 18.07 MiB} region for two-phase fair trimming.</li>
 * </ul>
 */
public final class ObliqueDemoScenes {
    // Rich authentic Minecraft-inspired palette (topArgb, sideArgb)
    public static final int GRASS_TOP = 0xFF79B84C;
    public static final int GRASS_MEADOW_TOP = 0xFF83C252;
    public static final int GRASS_SHADE_TOP = 0xFF68A241;
    public static final int DIRT_SIDE = 0xFF866043;
    public static final int STONE_TOP = 0xFF858585;
    public static final int STONE_SIDE = 0xFF7A7A7A;
    public static final int DEEPSLATE_TOP = 0xFF54545A;
    public static final int DEEPSLATE_SIDE = 0xFF494950;
    public static final int SAND_TOP = 0xFFDFD59B;
    public static final int SAND_SIDE = 0xFFD2C68A;
    public static final int SANDSTONE_TOP = 0xFFE2D8A2;
    public static final int SANDSTONE_SIDE = 0xFFD6C98E;
    public static final int TERRACOTTA_TOP = 0xFFBA6848;
    public static final int TERRACOTTA_SIDE = 0xFFA8593B;
    public static final int GRAVEL_TOP = 0xFF8E8A86;
    public static final int STONE_BRICK_TOP = 0xFF8F8F92;
    public static final int STONE_BRICK_SIDE = 0xFF7D7E82;
    public static final int COBBLE_TOP = 0xFF7D7D7D;
    public static final int COBBLE_SIDE = 0xFF6F6F6F;
    public static final int MOSS_TOP = 0xFF5B8434;
    public static final int OAK_PLANKS_TOP = 0xFFB8945F;
    public static final int OAK_PLANKS_SIDE = 0xFFA6834F;
    public static final int SPRUCE_PLANKS_TOP = 0xFF735531;
    public static final int SPRUCE_PLANKS_SIDE = 0xFF614626;
    public static final int OAK_LOG_TOP = 0xFF9F8150;
    public static final int OAK_LOG_SIDE = 0xFF6C5434;
    public static final int BIRCH_LOG_SIDE = 0xFFDCD8CC;
    public static final int OAK_LEAVES = 0xFF4B8E2E;
    public static final int BIRCH_LEAVES = 0xFF6FA041;
    public static final int SPRUCE_LEAVES = 0xFF3A6943;
    public static final int WATER_RIVER = 0xA83A84D8;
    public static final int WATER_AQUEDUCT = 0xA84AA2EC;
    public static final int SNOW_TOP = 0xFFF2F8FA;
    public static final int SNOW_SIDE = 0xFFDCE8EE;
    public static final int CARPET_RED = 0xFFC0342C;
    public static final int CARPET_GOLD = 0xFFE8B93A;
    public static final int GLASS_PANE = 0x90A8DCF0;
    public static final int IRON_BARS = 0xFF6E757C;
    public static final int TORCH_TOP = 0xFFFFDF6A;
    public static final int TORCH_SIDE = 0xFF9E6E35;
    public static final int LANTERN_TOP = 0xFFFFCA55;
    public static final int LANTERN_SIDE = 0xFF4D5259;
    public static final int LAVA_TOP = 0xFFFF6D1F;
    public static final int CHEST_TOP = 0xFFB4813B;
    public static final int CHEST_SIDE = 0xFF96682B;
    public static final int RAIL_TOP = 0xFF8C7B65;
    public static final int VINE_COLOR = 0xFF3E7827;
    public static final int POPPY_COLOR = 0xFFE0342A;
    public static final int DANDELION_COLOR = 0xFFF4D032;
    public static final int CORNFLOWER_COLOR = 0xFF4A7AF0;
    public static final int FERN_COLOR = 0xFF4E8E36;

    private ObliqueDemoScenes() {
    }

    /** Voxel cell helper for building realistic 3D synthetic scenes before ChunkShell extraction. */
    public static final class VoxelWorld {
        final int minX, maxX, minY, maxY, minZ, maxZ;
        final int sizeX, sizeY, sizeZ;
        final byte[] shape;      // 0 = air, else shapeId + 1
        final short[] meta;
        final byte[] flags;
        final int[] topArgb;
        final int[] sideArgb;
        final byte[] blockLight;
        final byte[] skyLight;

        public VoxelWorld(final int minX, final int maxX, final int minY, final int maxY, final int minZ, final int maxZ) {
            this.minX = minX; this.maxX = maxX;
            this.minY = minY; this.maxY = maxY;
            this.minZ = minZ; this.maxZ = maxZ;
            this.sizeX = maxX - minX + 1;
            this.sizeY = maxY - minY + 1;
            this.sizeZ = maxZ - minZ + 1;
            final int total = sizeX * sizeY * sizeZ;
            this.shape = new byte[total];
            this.meta = new short[total];
            this.flags = new byte[total];
            this.topArgb = new int[total];
            this.sideArgb = new int[total];
            this.blockLight = new byte[total];
            this.skyLight = new byte[total];
        }

        private boolean inBounds(final int x, final int y, final int z) {
            return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
        }

        private int idx(final int x, final int y, final int z) {
            return ((y - minY) * sizeZ + (z - minZ)) * sizeX + (x - minX);
        }

        public void setAir(final int x, final int y, final int z) {
            if (!inBounds(x, y, z)) return;
            final int i = idx(x, y, z);
            shape[i] = 0;
            meta[i] = 0;
            flags[i] = 0;
            topArgb[i] = 0;
            sideArgb[i] = 0;
        }

        public void setFull(final int x, final int y, final int z, final int top, final int side) {
            setBlock(x, y, z, ShellShape.FULL_CUBE, (short) 0, (byte) 0, top, side);
        }

        public void setBlock(
            final int x, final int y, final int z,
            final ShellShape s, final short m, final byte f,
            final int top, final int side
        ) {
            if (!inBounds(x, y, z)) return;
            final int i = idx(x, y, z);
            shape[i] = (byte) (s.id() + 1);
            meta[i] = m;
            flags[i] = f;
            topArgb[i] = top;
            sideArgb[i] = side;
        }

        public void fillFull(final int x0, final int y0, final int z0, final int x1, final int y1, final int z1, final int top, final int side) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    for (int x = x0; x <= x1; x++) {
                        setFull(x, y, z, top, side);
                    }
                }
            }
        }

        public void fillAir(final int x0, final int y0, final int z0, final int x1, final int y1, final int z1) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    for (int x = x0; x <= x1; x++) {
                        setAir(x, y, z);
                    }
                }
            }
        }

        public void addPointLight(final int lx, final int ly, final int lz, final int level) {
            final int r = level;
            for (int y = Math.max(minY, ly - r); y <= Math.min(maxY, ly + r); y++) {
                for (int z = Math.max(minZ, lz - r); z <= Math.min(maxZ, lz + r); z++) {
                    for (int x = Math.max(minX, lx - r); x <= Math.min(maxX, lx + r); x++) {
                        final int dist = Math.abs(x - lx) + Math.abs(y - ly) + Math.abs(z - lz);
                        final int val = level - dist;
                        if (val > 0) {
                            final int i = idx(x, y, z);
                            if (val > (blockLight[i] & 0xFF)) {
                                blockLight[i] = (byte) Math.min(15, val);
                            }
                        }
                    }
                }
            }
        }

        /** Computes realistic 3D BFS skyLight + extracts all chunks into {@link CompositeColumnView}. */
        public CompositeColumnView extractToView(final ChunkShell.QualityTier tier) {
            // 1. Direct top-down skyLight column seed
            final int total = sizeX * sizeY * sizeZ;
            final int[] queue = new int[total];
            int qHead = 0, qTail = 0;

            for (int z = minZ; z <= maxZ; z++) {
                for (int x = minX; x <= maxX; x++) {
                    int sky = 15;
                    for (int y = maxY; y >= minY; y--) {
                        final int i = idx(x, y, z);
                        final int s = shape[i] & 0xFF;
                        if (s == 0) {
                            skyLight[i] = (byte) sky;
                            if (sky > 1) {
                                queue[qTail++] = i;
                            }
                        } else {
                            final ShellShape sh = ShellShape.byId(s - 1);
                            skyLight[i] = (byte) sky;
                            if (sh == ShellShape.FULL_CUBE && (flags[i] & ChunkShell.FLAG_TRANSLUCENT) == 0) {
                                sky = 0;
                            } else if (sh == ShellShape.FLUID_SURFACE) {
                                sky = Math.max(0, sky - 2);
                            }
                        }
                    }
                }
            }
            // 2. Horizontal/vertical BFS flood-fill (mirrors vanilla Minecraft skyLight propagation under overhangs!)
            final int strideZ = sizeX;
            final int strideY = sizeX * sizeZ;
            while (qHead < qTail) {
                final int cur = queue[qHead++];
                final int curSky = skyLight[cur] & 0xFF;
                if (curSky <= 1) continue;
                final int nextSky = curSky - 1;
                final int remY = cur / strideY;
                final int remZ = (cur - remY * strideY) / strideZ;
                final int remX = cur - remY * strideY - remZ * strideZ;
                final int[] neighbors = {
                    remX > 0 ? cur - 1 : -1,
                    remX + 1 < sizeX ? cur + 1 : -1,
                    remZ > 0 ? cur - strideZ : -1,
                    remZ + 1 < sizeZ ? cur + strideZ : -1,
                    remY > 0 ? cur - strideY : -1,
                    remY + 1 < sizeY ? cur + strideY : -1
                };
                for (final int ni : neighbors) {
                    if (ni < 0) continue;
                    final int sCode = shape[ni] & 0xFF;
                    final boolean passable = sCode == 0
                        || ShellShape.byId(sCode - 1) != ShellShape.FULL_CUBE
                        || (flags[ni] & (ChunkShell.FLAG_TRANSLUCENT | ChunkShell.FLAG_FLUID)) != 0;
                    if (!passable) continue;
                    if ((skyLight[ni] & 0xFF) < nextSky) {
                        skyLight[ni] = (byte) nextSky;
                        if (nextSky > 1) {
                            queue[qTail++] = ni;
                        }
                    }
                }
            }

            final CompositeColumnView view = new CompositeColumnView();
            final int minCx = Math.floorDiv(minX, 16);
            final int maxCx = Math.floorDiv(maxX, 16);
            final int minCz = Math.floorDiv(minZ, 16);
            final int maxCz = Math.floorDiv(maxZ, 16);

            for (int cz = minCz; cz <= maxCz; cz++) {
                for (int cx = minCx; cx <= maxCx; cx++) {
                    view.putChunkShell(cx, cz, extractChunk(cx, cz, tier));
                }
            }
            return view;
        }

        public ChunkShell extractChunk(final int cx, final int cz, final ChunkShell.QualityTier tier) {
            final ChunkShell.Builder b = new ChunkShell.Builder(tier, SampleSource.REAL_LIVE, 1L);
            b.chunkWaterArgb(WATER_RIVER);
            final int baseX = cx << 4;
            final int baseZ = cz << 4;

            for (int lz = 0; lz < 16; lz++) {
                final int wz = baseZ + lz;
                for (int lx = 0; lx < 16; lx++) {
                    final int wx = baseX + lx;
                    if (wx < minX || wx > maxX || wz < minZ || wz > maxZ) continue;

                    int topSurfaceY = Integer.MIN_VALUE;
                    int airAboveCount = 255;
                    boolean inFluidRun = false;
                    int fluidTopY = 0;
                    int fluidTopArgb = 0;
                    int fluidTopSky = 15;
                    int fluidTopBlock = 0;
                    int fluidTopAirGap = 0;
                    int fluidDepthCount = 0;

                    for (int y = maxY; y >= minY; y--) {
                        final int i = idx(wx, y, wz);
                        final int sCode = shape[i] & 0xFF;
                        if (sCode == 0) {
                            if (inFluidRun) {
                                emitFluidNode(b, lx, lz, fluidTopY, fluidDepthCount, fluidTopArgb, fluidTopSky, fluidTopBlock, fluidTopAirGap);
                                inFluidRun = false;
                            }
                            airAboveCount = Math.min(255, airAboveCount + 1);
                            continue;
                        }

                        final ShellShape sh = ShellShape.byId(sCode - 1);
                        if (topSurfaceY == Integer.MIN_VALUE) {
                            topSurfaceY = y;
                        }
                        if (topSurfaceY - y > tier.maxScanDepth()) {
                            b.markColumnDepthTruncated(lx, lz);
                            break;
                        }

                        // Collapse contiguous vertical FLUID_SURFACE column into ONE node (Section 2.2)
                        if (sh == ShellShape.FLUID_SURFACE) {
                            if (!inFluidRun) {
                                inFluidRun = true;
                                fluidTopY = y;
                                fluidTopArgb = topArgb[i];
                                fluidTopSky = skyLight[i] & 0xF;
                                fluidTopBlock = blockLight[i] & 0xF;
                                fluidTopAirGap = airAboveCount;
                                fluidDepthCount = 1;
                            } else {
                                fluidDepthCount++;
                            }
                            airAboveCount = 0;
                            continue;
                        }
                        if (inFluidRun) {
                            emitFluidNode(b, lx, lz, fluidTopY, fluidDepthCount, fluidTopArgb, fluidTopSky, fluidTopBlock, fluidTopAirGap);
                            inFluidRun = false;
                        }

                        // Exposure classification: exposed if any 6-neighbor is air, fluid, non-full, or translucent
                        if (isExposed(wx, y, wz)) {
                            final int skyAbove = y + 1 <= maxY ? (skyLight[idx(wx, y + 1, wz)] & 0xF) : 15;
                            final int blAbove = Math.max(
                                blockLight[i] & 0xF,
                                y + 1 <= maxY ? (blockLight[idx(wx, y + 1, wz)] & 0xF) : 0
                            );
                            // SURFACE deep-cave filter (Section 2.3)
                            if (skyAbove > 0 || (topSurfaceY - y) <= 16 || blAbove >= 4) {
                                b.addSegment(
                                    lx, lz, y, 1,
                                    sh, meta[i], flags[i],
                                    topArgb[i], sideArgb[i],
                                    skyAbove, blAbove, airAboveCount
                                );
                            }
                        }

                        // Non-full / translucent / cross-plant blocks do not reset air visibility behind them
                        if (sh == ShellShape.FULL_CUBE && (flags[i] & ChunkShell.FLAG_TRANSLUCENT) == 0) {
                            airAboveCount = 0;
                        } else {
                            airAboveCount = Math.max(airAboveCount, 1);
                        }
                    }
                    if (inFluidRun) {
                        emitFluidNode(b, lx, lz, fluidTopY, fluidDepthCount, fluidTopArgb, fluidTopSky, fluidTopBlock, fluidTopAirGap);
                    }
                }
            }
            return b.build();
        }

        private void emitFluidNode(
            final ChunkShell.Builder b,
            final int lx, final int lz,
            final int topY, final int depthBlocks,
            final int argb, final int sky, final int bl, final int airGap
        ) {
            final int depthBucket = Math.max(0, Math.min(15, depthBlocks / 2));
            b.addSegment(
                lx, lz, topY, 1,
                ShellShape.FLUID_SURFACE,
                ShellShape.fluidSurfaceMeta(14, false, depthBucket),
                (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT),
                argb, argb, sky, bl, airGap
            );
        }

        private boolean isExposed(final int x, final int y, final int z) {
            return isTransparentOrEdge(x, y + 1, z)
                || isTransparentOrEdge(x, y - 1, z)
                || isTransparentOrEdge(x + 1, y, z)
                || isTransparentOrEdge(x - 1, y, z)
                || isTransparentOrEdge(x, y, z + 1)
                || isTransparentOrEdge(x, y, z - 1);
        }

        private boolean isTransparentOrEdge(final int x, final int y, final int z) {
            if (!inBounds(x, y, z)) return true;
            final int i = idx(x, y, z);
            final int sCode = shape[i] & 0xFF;
            if (sCode == 0) return true;
            final ShellShape sh = ShellShape.byId(sCode - 1);
            return sh != ShellShape.FULL_CUBE || (flags[i] & (ChunkShell.FLAG_TRANSLUCENT | ChunkShell.FLAG_FLUID)) != 0;
        }
    }

    /**
     * Builds the 128x128 Conflux Valley Architectural Showcase exercising all 11 {@link ShellShape}s,
     * overhangs, double-deck arch bridge, natural cliff arch, floating aqueduct island, volumetric
     * multi-layer trees, waterlogged stairs, snow terrace, 9-bit walls, cutout flowers, and night lights.
     */
    public static CompositeColumnView buildArchitecturalShowcase() {
        final VoxelWorld w = new VoxelWorld(-64, 63, 46, 100, -64, 63);

        // 1. Sculpt rolling terrain + winding river + North stratified cliff
        for (int z = -64; z <= 63; z++) {
            final double riverCenterZ = -2.0 + Math.sin(z * 0.0) * 0.0; // replaced per x below
            for (int x = -64; x <= 63; x++) {
                // Authoritative void chasm in far SW corner (tests void vs explored boundary)
                if (x <= -54 && z >= 52) {
                    continue;
                }
                final double rCenter = -2.0 + 4.5 * Math.sin(x * 0.065);
                final double distRiver = Math.abs(z - rCenter);

                // Base rolling meadow height
                double h = 64.0 + 2.5 * Math.sin(x * 0.05) + 2.0 * Math.cos(z * 0.055);
                // South village terrace flattens neatly around Y=66
                if (z >= 14 && z <= 46 && x >= -48 && x <= 48) {
                    h = 66.0 + 0.6 * Math.sin(x * 0.08);
                }
                // North dramatic multi-material stratified cliff (z <= -36)
                if (z <= -36) {
                    final double cliffT = Math.min(1.0, (-36.0 - z) / 10.0);
                    final double ridge = 18.0 * smoothstep(cliffT) + 4.0 * Math.sin(x * 0.11);
                    h += ridge;
                }

                int surfY = (int) Math.round(h);

                // Carve river channel (surface water at Y=62)
                if (distRiver < 10.5) {
                    final double bankT = distRiver / 10.5;
                    final int bedY = (int) Math.round(54.0 + 9.0 * smoothstep(bankT));
                    surfY = Math.min(surfY, bedY);
                }

                // Fill vertical geology strata
                for (int y = 48; y <= surfY; y++) {
                    if (y < 52) {
                        w.setFull(x, y, z, DEEPSLATE_TOP, DEEPSLATE_SIDE);
                    } else if (y < surfY - 3) {
                        if (z <= -36 && y >= 72 && y <= 76) {
                            w.setFull(x, y, z, TERRACOTTA_TOP, TERRACOTTA_SIDE);
                        } else if (z <= -36 && y >= 77 && y <= 80) {
                            w.setFull(x, y, z, SANDSTONE_TOP, SANDSTONE_SIDE);
                        } else {
                            w.setFull(x, y, z, STONE_TOP, STONE_SIDE);
                        }
                    } else if (y < surfY) {
                        if (distRiver < 11.5 && surfY <= 63) {
                            w.setFull(x, y, z, SAND_TOP, SAND_SIDE);
                        } else {
                            w.setFull(x, y, z, DIRT_SIDE, DIRT_SIDE);
                        }
                    } else {
                        if (distRiver < 11.0 && surfY <= 62) {
                            w.setFull(x, y, z, ((x * 5 + z * 11) & 3) == 0 ? GRAVEL_TOP : SAND_TOP, SAND_SIDE);
                        } else if (distRiver < 12.2 && surfY <= 63) {
                            w.setFull(x, y, z, SAND_TOP, SAND_SIDE);
                        } else {
                            final int grass = ((x * 7 + z * 13) & 3) == 0 ? GRASS_MEADOW_TOP : GRASS_TOP;
                            w.setFull(x, y, z, grass, DIRT_SIDE);
                        }
                    }
                }
                // Fill river water up to Y=62
                if (surfY < 62 && distRiver < 11.0) {
                    for (int y = surfY + 1; y <= 62; y++) {
                        w.setBlock(x, y, z, ShellShape.FLUID_SURFACE, ShellShape.fluidSurfaceMeta(14, false, 4),
                            (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT), WATER_RIVER, WATER_RIVER);
                    }
                }
            }
        }

        // 2. Side-open Natural Stone Arch carved into the North stratified cliff (x in [-22..-6], z in [-52..-38])
        for (int x = -22; x <= -6; x++) {
            final double dx = (x + 14.0) / 7.5;
            final int archTop = (int) Math.round(77.0 - 9.0 * dx * dx);
            if (archTop > 66) {
                for (int z = -54; z <= -36; z++) {
                    for (int y = 66; y <= archTop; y++) {
                        w.setAir(x, y, z);
                    }
                    // Mossy floor inside arch
                    w.setFull(x, 65, z, MOSS_TOP, STONE_SIDE);
                }
            }
        }
        // Vines (THIN_COVER) draping off the front of the natural cliff arch
        for (int x = -20; x <= -8; x += 3) {
            for (int y = 76; y <= 82; y++) {
                if (w.shape[w.idx(x, y, -37)] == 0) {
                    w.setBlock(x, y, -37, ShellShape.THIN_COVER,
                        ShellShape.thinCoverMeta(ShellShape.COVER_NORTH, 1),
                        ChunkShell.FLAG_TRANSLUCENT, VINE_COLOR, VINE_COLOR);
                }
            }
        }

        // 3. Double-Deck Stone-Brick Arch Bridge across the river (x in [-8..5], z in [-16..14])
        for (int z = -16; z <= 14; z++) {
            // Underwater stone piers at z = -11, 0, +10
            if (z == -11 || z == -10 || z == -1 || z == 0 || z == 9 || z == 10) {
                for (int x : new int[]{-8, -7, 4, 5}) {
                    for (int y = 52; y <= 73; y++) {
                        w.setFull(x, y, z, STONE_BRICK_TOP, STONE_BRICK_SIDE);
                    }
                }
            }
            // Lower pedestrian arched deck (Y=67) with central open river arches!
            for (int x = -7; x <= 4; x++) {
                w.setFull(x, 67, z, OAK_PLANKS_TOP, STONE_BRICK_SIDE);
            }
            // Hanging lanterns underneath lower deck
            if (z == -5 || z == 5) {
                w.setBlock(-2, 66, z, ShellShape.DECOR_SMALL,
                    ShellShape.decorSmallMeta(ShellShape.DECOR_HANGING_LANTERN, false, 0, 9),
                    ChunkShell.FLAG_EMISSIVE, LANTERN_TOP, LANTERN_SIDE);
                w.addPointLight(-2, 66, z, 13);
            }
            // Upper grand roadway deck (Y=74) with 9-bit cobblestone parapet walls + glowing lanterns
            for (int x = -8; x <= 5; x++) {
                final boolean road = x >= -6 && x <= 3;
                w.setFull(x, 74, z, road ? STONE_BRICK_TOP : COBBLE_TOP, STONE_BRICK_SIDE);
            }
            final boolean isPost = (z % 6 == 0);
            final short wallNS = ShellShape.wallMeta(ShellShape.WALL_LOW, 0, ShellShape.WALL_LOW, 0, isPost);
            w.setBlock(-8, 75, z, ShellShape.WALL, wallNS, (byte) 0, COBBLE_TOP, COBBLE_SIDE);
            w.setBlock(5, 75, z, ShellShape.WALL, wallNS, (byte) 0, COBBLE_TOP, COBBLE_SIDE);
            if (isPost) {
                w.setBlock(-8, 76, z, ShellShape.DECOR_SMALL,
                    ShellShape.decorSmallMeta(ShellShape.DECOR_STANDING_LANTERN, false, 0, 9),
                    ChunkShell.FLAG_EMISSIVE, LANTERN_TOP, LANTERN_SIDE);
                w.setBlock(5, 76, z, ShellShape.DECOR_SMALL,
                    ShellShape.decorSmallMeta(ShellShape.DECOR_STANDING_LANTERN, false, 0, 9),
                    ChunkShell.FLAG_EMISSIVE, LANTERN_TOP, LANTERN_SIDE);
                w.addPointLight(-8, 76, z, 14);
                w.addPointLight(5, 76, z, 14);
            }
        }
        // Grand stone-brick stairs descending from upper bridge deck at North & South approaches
        for (int step = 0; step < 8; step++) {
            final int y = 74 - step;
            final int zS = 15 + step;
            final int zN = -17 - step;
            for (int x = -6; x <= 3; x++) {
                w.fillFull(x, 65, zS, x, y - 1, zS, STONE_BRICK_TOP, STONE_BRICK_SIDE);
                w.setBlock(x, y, zS, ShellShape.STAIRS,
                    ShellShape.stairsMeta(ShellShape.FACE_NORTH, false, ShellShape.STAIR_STRAIGHT),
                    (byte) 0, STONE_BRICK_TOP, STONE_BRICK_SIDE);
                w.fillFull(x, 65, zN, x, y - 1, zN, STONE_BRICK_TOP, STONE_BRICK_SIDE);
                w.setBlock(x, y, zN, ShellShape.STAIRS,
                    ShellShape.stairsMeta(ShellShape.FACE_SOUTH, false, ShellShape.STAIR_STRAIGHT),
                    (byte) 0, STONE_BRICK_TOP, STONE_BRICK_SIDE);
            }
        }

        // 4. Riverfront Oak Pier + Waterlogged Stairs (x in [12..24], z in [6..14])
        for (int z = 7; z <= 14; z++) {
            for (int x = 13; x <= 22; x++) {
                w.setBlock(x, 63, z, ShellShape.SLAB_TOP, ShellShape.slabTopMeta(8), (byte) 0, OAK_PLANKS_TOP, OAK_PLANKS_SIDE);
            }
        }
        for (int x : new int[]{13, 22}) {
            for (int z : new int[]{7, 13}) {
                for (int y = 55; y <= 63; y++) w.setFull(x, y, z, OAK_LOG_TOP, OAK_LOG_SIDE);
            }
        }
        // Waterlogged stone-brick stairs descending into river at x=14..18, z=6
        for (int x = 14; x <= 19; x++) {
            w.setBlock(x, 62, 6, ShellShape.STAIRS,
                ShellShape.stairsMeta(ShellShape.FACE_SOUTH, false, ShellShape.STAIR_STRAIGHT),
                ChunkShell.FLAG_WATERLOGGED, STONE_BRICK_TOP, STONE_BRICK_SIDE);
        }
        // Wooden fences + dock lantern + chest
        for (int x = 13; x <= 22; x++) {
            w.setBlock(x, 64, 14, ShellShape.FENCE_POST,
                ShellShape.fenceMeta(false, x < 22, false, x > 13, ShellShape.FENCE_WOOD),
                (byte) 0, OAK_PLANKS_TOP, OAK_PLANKS_SIDE);
        }
        w.setBlock(20, 64, 12, ShellShape.DECOR_SMALL,
            ShellShape.decorSmallMeta(ShellShape.DECOR_CHEST, false, 0, 14),
            (byte) 0, CHEST_TOP, CHEST_SIDE);
        w.setBlock(13, 64, 7, ShellShape.DECOR_SMALL,
            ShellShape.decorSmallMeta(ShellShape.DECOR_STANDING_LANTERN, false, 0, 9),
            ChunkShell.FLAG_EMISSIVE, LANTERN_TOP, LANTERN_SIDE);
        w.addPointLight(13, 64, 7, 13);

        // 5. Medieval Timber Villa & Glowing Lava Forge (x in [-44..-18], z in [18..38])
        buildMedievalVilla(w, -42, 66, 20);

        // 6. Separated Floating Sky Platform + Cascading Aqueduct Waterfall (x in [20..36], z in [-34..-20], Y=85)
        for (int z = -34; z <= -20; z++) {
            for (int x = 20; x <= 36; x++) {
                final double dx = (x - 28.0) / 8.5;
                final double dz = (z + 27.0) / 7.5;
                final double r2 = dx * dx + dz * dz;
                if (r2 <= 1.0) {
                    w.setFull(x, 85, z, GRASS_MEADOW_TOP, DIRT_SIDE);
                    w.setFull(x, 84, z, STONE_TOP, STONE_SIDE);
                    if (r2 < 0.55) {
                        w.setFull(x, 83, z, DEEPSLATE_TOP, DEEPSLATE_SIDE);
                    }
                }
            }
        }
        // Sky pool + aqueduct waterfall (multi-fluid column over ground pool)
        for (int z = -29; z <= -25; z++) {
            for (int x = 26; x <= 30; x++) {
                w.setBlock(x, 85, z, ShellShape.FLUID_SURFACE, ShellShape.fluidSurfaceMeta(14, false, 2),
                    (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT), WATER_AQUEDUCT, WATER_AQUEDUCT);
            }
        }
        // Waterfall curtain descending at x=28, z=-20 from Y=85 down to ground pool Y=64
        for (int y = 65; y <= 85; y++) {
            w.setBlock(28, y, -20, ShellShape.FLUID_SURFACE, ShellShape.fluidSurfaceMeta(16, true, 10),
                (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT), WATER_AQUEDUCT, WATER_AQUEDUCT);
        }
        // Lantern beacon on floating island
        w.setBlock(28, 86, -27, ShellShape.FENCE_POST,
            ShellShape.fenceMeta(false, false, false, false, ShellShape.FENCE_WOOD),
            (byte) 0, OAK_PLANKS_TOP, OAK_PLANKS_SIDE);
        w.setBlock(28, 87, -27, ShellShape.DECOR_SMALL,
            ShellShape.decorSmallMeta(ShellShape.DECOR_STANDING_LANTERN, false, 0, 9),
            ChunkShell.FLAG_EMISSIVE, LANTERN_TOP, LANTERN_SIDE);
        w.addPointLight(28, 87, -27, 14);

        // 7. Snow Layers (1..8 layers) & Carpet Courtyard Terrace (x in [18..42], z in [20..38])
        for (int z = 20; z <= 36; z++) {
            for (int x = 18; x <= 42; x++) {
                w.setFull(x, 66, z, STONE_BRICK_TOP, STONE_BRICK_SIDE);
            }
        }
        // Stepped snow drift: 1 to 8 layers (2/16 to 16/16)
        for (int step = 0; step < 8; step++) {
            final int h16 = (step + 1) * 2;
            for (int z = 22; z <= 28; z++) {
                w.setBlock(20 + step * 2, 67, z, ShellShape.SNOW_LAYER, ShellShape.snowLayerMeta(h16), (byte) 0, SNOW_TOP, SNOW_SIDE);
                w.setBlock(21 + step * 2, 67, z, ShellShape.SNOW_LAYER, ShellShape.snowLayerMeta(h16), (byte) 0, SNOW_TOP, SNOW_SIDE);
            }
        }
        // Decorative red & gold carpets (1/16 SNOW_LAYER)
        for (int z = 31; z <= 34; z++) {
            for (int x = 22; x <= 38; x++) {
                final boolean border = (x == 22 || x == 38 || z == 31 || z == 34);
                w.setBlock(x, 67, z, ShellShape.SNOW_LAYER, ShellShape.snowLayerMeta(1), (byte) 0,
                    border ? CARPET_GOLD : CARPET_RED, border ? CARPET_GOLD : CARPET_RED);
            }
        }

        // 8. Dark Torch-Lit Colonnade Tunnel (x in [-50..-30], z in [-28..-18]) — tests 4-level light bucketing!
        for (int x = -50; x <= -30; x++) {
            for (int z = -28; z <= -18; z++) {
                w.setFull(x, 65, z, STONE_BRICK_TOP, STONE_BRICK_SIDE);
                w.fillAir(x, 66, z, x, 70, z);
                w.setFull(x, 71, z, STONE_BRICK_TOP, STONE_BRICK_SIDE);
            }
            if ((x & 3) == 0) {
                for (int y = 66; y <= 70; y++) {
                    w.setFull(x, y, -28, COBBLE_TOP, COBBLE_SIDE);
                    w.setFull(x, y, -18, COBBLE_TOP, COBBLE_SIDE);
                }
            }
            if (x == -46 || x == -38 || x == -32) {
                w.setBlock(x, 68, -27, ShellShape.DECOR_SMALL,
                    ShellShape.decorSmallMeta(ShellShape.DECOR_TORCH, true, ShellShape.FACE_SOUTH, 10),
                    ChunkShell.FLAG_EMISSIVE, TORCH_TOP, TORCH_SIDE);
                w.addPointLight(x, 68, -26, 14);
            }
        }

        // 9. Minecart Rails (THIN_COVER) curving from Villa Forge toward Bridge South approach
        for (int x = -17; x <= -2; x++) {
            w.setBlock(x, 67, 26, ShellShape.THIN_COVER, ShellShape.thinCoverMeta(ShellShape.COVER_DOWN, 2),
                (byte) 0, RAIL_TOP, RAIL_TOP);
        }

        // 10. Volumetric Multi-Layer Trees (trunks under overhanging canopies!)
        plantTree(w, -54, 65, 6, OAK_LOG_SIDE, OAK_LEAVES, 7, 3);
        plantTree(w, -48, 65, -8, BIRCH_LOG_SIDE, BIRCH_LEAVES, 8, 3);
        plantTree(w, -34, 66, 44, OAK_LOG_SIDE, OAK_LEAVES, 7, 3);
        plantTree(w, -16, 66, 46, OAK_LOG_SIDE, OAK_LEAVES, 8, 3);
        plantTree(w, 8, 66, 36, BIRCH_LOG_SIDE, BIRCH_LEAVES, 7, 3);
        plantTree(w, 48, 66, 24, OAK_LOG_SIDE, OAK_LEAVES, 8, 3);
        plantTree(w, 46, 65, -8, OAK_LOG_SIDE, SPRUCE_LEAVES, 10, 3);
        plantTree(w, 12, 65, -34, OAK_LOG_SIDE, OAK_LEAVES, 8, 3);
        plantTree(w, 42, 65, -36, BIRCH_LOG_SIDE, BIRCH_LEAVES, 8, 3);
        plantTree(w, -36, 80, -48, OAK_LOG_SIDE, SPRUCE_LEAVES, 9, 3);
        plantTree(w, 6, 82, -52, OAK_LOG_SIDE, SPRUCE_LEAVES, 10, 3);

        // 11. CROSS_PLANT Meadow Flowers & Ferns (double-sided cutout quads + ray-pick targets!)
        final int[][] flowers = {
            {-12, 24, POPPY_COLOR}, {-10, 26, DANDELION_COLOR}, {-8, 29, CORNFLOWER_COLOR},
            {-14, 32, FERN_COLOR}, {-6, 34, POPPY_COLOR}, {2, 24, DANDELION_COLOR},
            {4, 27, POPPY_COLOR}, {6, 25, CORNFLOWER_COLOR}, {10, 28, FERN_COLOR},
            {12, 22, POPPY_COLOR}, {14, 30, DANDELION_COLOR}, {-26, -10, FERN_COLOR},
            {-22, -12, POPPY_COLOR}, {34, 10, CORNFLOWER_COLOR}, {38, 12, DANDELION_COLOR},
            {24, -27, POPPY_COLOR}, {32, -27, CORNFLOWER_COLOR} // on top of floating island!
        };
        for (final int[] f : flowers) {
            final int fx = f[0], fz = f[1], fCol = f[2];
            int fy = (fx >= 20 && fx <= 36 && fz >= -34 && fz <= -20) ? 86 : 67;
            // Find surface top
            for (int y = 92; y >= 55; y--) {
                if (w.shape[w.idx(fx, y, fz)] != 0) {
                    fy = y + 1;
                    break;
                }
            }
            w.setBlock(fx, fy, fz, ShellShape.CROSS_PLANT, ShellShape.crossPlantMeta(12, false),
                ChunkShell.FLAG_TRANSLUCENT, fCol, fCol);
        }

        return w.extractToView(ChunkShell.QualityTier.STANDARD);
    }

    private static void buildMedievalVilla(final VoxelWorld w, final int x0, final int y0, final int z0) {
        final int wX = 18;
        final int wZ = 14;
        // Stone foundation
        w.fillFull(x0, y0, z0, x0 + wX, y0, z0 + wZ, STONE_BRICK_TOP, STONE_BRICK_SIDE);
        // Oak plank floor & walls
        for (int z = z0 + 1; z <= z0 + wZ - 1; z++) {
            for (int x = x0 + 1; x <= x0 + wX - 1; x++) {
                w.setFull(x, y0, z, OAK_PLANKS_TOP, OAK_PLANKS_SIDE);
            }
        }
        // Timber corner pillars & walls (height 6)
        for (int y = y0 + 1; y <= y0 + 6; y++) {
            for (int x = x0 + 1; x <= x0 + wX - 1; x++) {
                w.setFull(x, y, z0 + 1, OAK_PLANKS_TOP, OAK_PLANKS_SIDE);
                w.setFull(x, y, z0 + wZ - 1, OAK_PLANKS_TOP, OAK_PLANKS_SIDE);
            }
            for (int z = z0 + 1; z <= z0 + wZ - 1; z++) {
                w.setFull(x0 + 1, y, z, OAK_PLANKS_TOP, OAK_PLANKS_SIDE);
                w.setFull(x0 + wX - 1, y, z, OAK_PLANKS_TOP, OAK_PLANKS_SIDE);
            }
            // Corner oak logs
            w.setFull(x0 + 1, y, z0 + 1, OAK_LOG_TOP, OAK_LOG_SIDE);
            w.setFull(x0 + wX - 1, y, z0 + 1, OAK_LOG_TOP, OAK_LOG_SIDE);
            w.setFull(x0 + 1, y, z0 + wZ - 1, OAK_LOG_TOP, OAK_LOG_SIDE);
            w.setFull(x0 + wX - 1, y, z0 + wZ - 1, OAK_LOG_TOP, OAK_LOG_SIDE);
        }
        // Glass pane windows on South & East facades
        for (int wx : new int[]{x0 + 4, x0 + 5, x0 + 12, x0 + 13}) {
            for (int y = y0 + 2; y <= y0 + 4; y++) {
                w.setBlock(wx, y, z0 + wZ - 1, ShellShape.FENCE_POST,
                    ShellShape.fenceMeta(false, true, false, true, ShellShape.FENCE_GLASS_PANE),
                    ChunkShell.FLAG_TRANSLUCENT, GLASS_PANE, GLASS_PANE);
            }
        }
        // Iron bar forge window on East wall + glowing lava hearth
        for (int y = y0 + 2; y <= y0 + 4; y++) {
            w.setBlock(x0 + wX - 1, y, z0 + 6, ShellShape.FENCE_POST,
                ShellShape.fenceMeta(true, false, true, false, ShellShape.FENCE_IRON_BARS),
                (byte) 0, IRON_BARS, IRON_BARS);
            w.setBlock(x0 + wX - 1, y, z0 + 7, ShellShape.FENCE_POST,
                ShellShape.fenceMeta(true, false, true, false, ShellShape.FENCE_IRON_BARS),
                (byte) 0, IRON_BARS, IRON_BARS);
        }
        // Glowing outdoor smithy lava trough beside East wall
        for (int z = z0 + 5; z <= z0 + 8; z++) {
            w.setFull(x0 + wX + 2, y0 + 1, z, COBBLE_TOP, COBBLE_SIDE);
            w.setBlock(x0 + wX + 1, y0 + 1, z, ShellShape.FULL_CUBE, (short) 0,
                ChunkShell.FLAG_EMISSIVE, LAVA_TOP, LAVA_TOP);
            w.addPointLight(x0 + wX + 1, y0 + 2, z, 15);
        }

        // Pitched spruce stair roof with overhanging slab eaves (SLAB_TOP + STAIRS!)
        for (int layer = 0; layer < 7; layer++) {
            final int ry = y0 + 7 + layer;
            final int zNorth = z0 + layer;
            final int zSouth = z0 + wZ - layer;
            if (zNorth > zSouth) break;
            for (int x = x0; x <= x0 + wX; x++) {
                if (zNorth == zSouth) {
                    w.setBlock(x, ry, zNorth, ShellShape.SLAB_BOTTOM, ShellShape.slabBottomMeta(8),
                        (byte) 0, SPRUCE_PLANKS_TOP, SPRUCE_PLANKS_SIDE);
                } else {
                    w.setBlock(x, ry, zNorth, ShellShape.STAIRS,
                        ShellShape.stairsMeta(ShellShape.FACE_SOUTH, false, ShellShape.STAIR_STRAIGHT),
                        (byte) 0, SPRUCE_PLANKS_TOP, SPRUCE_PLANKS_SIDE);
                    w.setBlock(x, ry, zSouth, ShellShape.STAIRS,
                        ShellShape.stairsMeta(ShellShape.FACE_NORTH, false, ShellShape.STAIR_STRAIGHT),
                        (byte) 0, SPRUCE_PLANKS_TOP, SPRUCE_PLANKS_SIDE);
                }
            }
        }
        // Porch doorway torches + cobblestone chimney
        w.setBlock(x0 + 8, y0 + 3, z0 + wZ, ShellShape.DECOR_SMALL,
            ShellShape.decorSmallMeta(ShellShape.DECOR_TORCH, true, ShellShape.FACE_SOUTH, 10),
            ChunkShell.FLAG_EMISSIVE, TORCH_TOP, TORCH_SIDE);
        w.setBlock(x0 + 10, y0 + 3, z0 + wZ, ShellShape.DECOR_SMALL,
            ShellShape.decorSmallMeta(ShellShape.DECOR_TORCH, true, ShellShape.FACE_SOUTH, 10),
            ChunkShell.FLAG_EMISSIVE, TORCH_TOP, TORCH_SIDE);
        w.addPointLight(x0 + 9, y0 + 3, z0 + wZ + 1, 15);

        for (int y = y0 + 1; y <= y0 + 16; y++) {
            w.setFull(x0 + wX - 3, y, z0 + 4, COBBLE_TOP, COBBLE_SIDE);
            w.setFull(x0 + wX - 2, y, z0 + 4, COBBLE_TOP, COBBLE_SIDE);
        }
        // Courtyard 9-bit cobblestone wall enclosing South garden
        for (int x = x0 - 2; x <= x0 + wX + 2; x++) {
            if (x >= x0 + 7 && x <= x0 + 11) continue; // front gate
            final boolean corner = (x == x0 - 2 || x == x0 + wX + 2 || x == x0 + 6 || x == x0 + 12);
            w.setBlock(x, y0 + 1, z0 + wZ + 4, ShellShape.WALL,
                ShellShape.wallMeta(0, x < x0 + wX + 2 ? ShellShape.WALL_LOW : 0, 0, x > x0 - 2 ? ShellShape.WALL_LOW : 0, corner),
                (byte) 0, COBBLE_TOP, COBBLE_SIDE);
            if (x == x0 + 6 || x == x0 + 12) {
                w.setBlock(x, y0 + 2, z0 + wZ + 4, ShellShape.DECOR_SMALL,
                    ShellShape.decorSmallMeta(ShellShape.DECOR_STANDING_LANTERN, false, 0, 9),
                    ChunkShell.FLAG_EMISSIVE, LANTERN_TOP, LANTERN_SIDE);
                w.addPointLight(x, y0 + 2, z0 + wZ + 4, 14);
            }
        }
    }

    private static void plantTree(
        final VoxelWorld w,
        final int tx, final int groundY, final int tz,
        final int logSide, final int leafColor,
        final int height, final int radius
    ) {
        for (int y = groundY; y <= groundY + height - 2; y++) {
            w.setFull(tx, y, tz, OAK_LOG_TOP, logSide);
        }
        final int crownBot = groundY + Math.max(3, height - 4);
        final int crownTop = groundY + height;
        for (int y = crownBot; y <= crownTop; y++) {
            final int r = y == crownTop ? Math.max(1, radius - 2) : (y == crownTop - 1 ? radius - 1 : radius);
            for (int dz = -r; dz <= r; dz++) {
                for (int dx = -r; dx <= r; dx++) {
                    if (dx * dx + dz * dz <= r * r + 1) {
                        if (dx == 0 && dz == 0 && y < crownTop - 1) continue;
                        w.setFull(tx + dx, y, tz + dz, leafColor, CompositeColumnView.darkenSide(leafColor));
                    }
                }
            }
        }
    }

    /**
     * Sparse 384-block spire fixture inside a 16x16 chunk region (256x256 blocks) to measure
     * two-level (region -> chunk) Y-envelope culling efficiency and tower demolition invalidation.
     */
    public static CompositeColumnView buildSparseTallTowerScene(final boolean includeTower) {
        final CompositeColumnView view = new CompositeColumnView();
        for (int cz = 0; cz < 16; cz++) {
            for (int cx = 0; cx < 16; cx++) {
                final ChunkShell.Builder b = new ChunkShell.Builder(ChunkShell.QualityTier.DEEP, SampleSource.REAL_LIVE, 1L);
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        // Flat meadow at Y=64 across entire 256x256 region
                        b.addSegment(lx, lz, 64, 4, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                            GRASS_TOP, DIRT_SIDE, 15, 0, 255);
                        // Single isolated 384-block tall spire in chunk (8, 8) at (lx in 6..9, lz in 6..9)
                        if (includeTower && cx == 8 && cz == 8 && lx >= 6 && lx <= 9 && lz >= 6 && lz <= 9) {
                            // Tests >255-block vertical splitting (319 blocks -> 2 segments: 255 + 64!)
                            b.addSegment(lx, lz, 383, 319, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                                STONE_BRICK_TOP, STONE_BRICK_SIDE, 15, 0, 255);
                        }
                    }
                }
                view.putChunkShell(cx, cz, b.build());
            }
        }
        return view;
    }

    /**
     * Builds a synthetic worst-case 256-chunk {@code DEEP (K=16)} region exceeding 16 MiB
     * (~18.07 MiB raw) to benchmark Section 2.4 two-phase fair trimming.
     */
    public static ChunkShell[] buildWorstCase18MiBRegion() {
        final ChunkShell[] region = new ChunkShell[256];
        for (int c = 0; c < 256; c++) {
            final ChunkShell.Builder b = new ChunkShell.Builder(ChunkShell.QualityTier.DEEP, SampleSource.REAL_LIVE, 1L);
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    for (int layer = 0; layer < 16; layer++) {
                        final int y = 320 - layer * 16;
                        // Rich palette diversity (unique colors per layer + column subset)
                        final int color = 0xFF000000 | (((c * 17 + layer * 31 + lx * 7) & 0xFF) << 16)
                            | (((layer * 53 + lz * 13) & 0xFF) << 8)
                            | ((c * 29 + lx * 11 + lz * 5) & 0xFF);
                        b.addSegment(lx, lz, y, 2, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                            color, color ^ 0x00101010, 15 - layer, layer, 14);
                    }
                }
            }
            region[c] = b.build();
        }
        return region;
    }

    private static double smoothstep(final double t) {
        final double c = Math.max(0.0, Math.min(1.0, t));
        return c * c * (3.0 - 2.0 * c);
    }
}
