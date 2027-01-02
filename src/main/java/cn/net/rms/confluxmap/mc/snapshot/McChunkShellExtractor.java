package cn.net.rms.confluxmap.mc.snapshot;

import cn.net.rms.confluxmap.compat.Regs;
import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.ShellShape;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.mc.color.BiomeTintResolver;
import cn.net.rms.confluxmap.mc.color.SpriteColorSampler;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.LeavesBlock;
import net.minecraft.block.SnowBlock;
import net.minecraft.block.VineBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.fluid.FluidState;
import net.minecraft.state.property.Properties;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.LightType;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.ChunkStatus;
import net.minecraft.world.chunk.WorldChunk;
//#if MC>=12111
//$$ import net.minecraft.world.attribute.EnvironmentAttributes;
//#endif

/**
 * Live main-thread extractor converting a loaded Minecraft {@link WorldChunk} into a
 * sparse multi-layer {@link ChunkShell} (Section 2.2, 2.3, 4).
 *
 * <p>Uses {@code ChunkSection.isEmpty()} fast skips, exposes all 11 {@link ShellShape} categories,
 * invokes live 3D {@link ChunkTintSampler#resolve} + {@link SpriteColorSampler#resolveTopSide}
 * only on exposed shell blocks, collapses vertical fluid columns into one {@code FLUID_SURFACE}
 * node, and supports {@code <= 0.5 ms/tick} column-sliced capture via {@link SlicedCapture}.
 */
public final class McChunkShellExtractor {
    private static final int SURFACE_DARK_DEPTH_FALLBACK = 16;
    /** Cap conservative unloaded-border exposure below the first opaque terrain surface. */
    private static final int UNLOADED_BORDER_EXPOSURE_DEPTH = 8;

    private final MinecraftClient client;
    private final SpriteColorSampler sampler;
    private final ChunkTintSampler tints;

    public McChunkShellExtractor(
        final MinecraftClient client,
        final SpriteColorSampler sampler,
        final BiomeTintResolver tintResolver
    ) {
        this.client = client;
        this.sampler = sampler;
        this.tints = new ChunkTintSampler(client, tintResolver);
    }

    /** Extracts one complete loaded chunk synchronously on the client main thread. */
    public ChunkShell extractChunk(
        final int chunkX,
        final int chunkZ,
        final ChunkShell.QualityTier tier
    ) {
        final SlicedCapture slice = beginSliced(chunkX, chunkZ, tier);
        if (slice == null) {
            return null;
        }
        while (!slice.stepWithinBudget(Long.MAX_VALUE)) {
            // runs to completion
        }
        return slice.finish();
    }

    /**
     * Begins a column-sliced extraction that can yield whenever a tick's {@code <= 0.5 ms}
     * main-thread time budget is reached (Section 2.3).
     */
    public SlicedCapture beginSliced(
        final int chunkX,
        final int chunkZ,
        final ChunkShell.QualityTier tier
    ) {
        final ClientWorld world = client.world;
        if (world == null) {
            return null;
        }
        final WorldChunk chunk = (WorldChunk) world.getChunkManager().getChunk(
            chunkX, chunkZ, ChunkStatus.FULL, false
        );
        if (chunk == null) {
            return null;
        }
        tints.beginChunk(world, chunkX, chunkZ);
        final WorldChunk northChunk = (WorldChunk) world.getChunkManager().getChunk(chunkX, chunkZ - 1, ChunkStatus.FULL, false);
        final WorldChunk southChunk = (WorldChunk) world.getChunkManager().getChunk(chunkX, chunkZ + 1, ChunkStatus.FULL, false);
        final WorldChunk westChunk = (WorldChunk) world.getChunkManager().getChunk(chunkX - 1, chunkZ, ChunkStatus.FULL, false);
        final WorldChunk eastChunk = (WorldChunk) world.getChunkManager().getChunk(chunkX + 1, chunkZ, ChunkStatus.FULL, false);
        final boolean provisionalBorder = northChunk == null || southChunk == null || westChunk == null || eastChunk == null;
        return new SlicedCapture(
            world, chunk, northChunk, southChunk, westChunk, eastChunk,
            chunkX, chunkZ, tier, provisionalBorder
        );
    }

    /** Stateful column-by-column chunk shell extractor obeying a strict per-tick nanosecond budget. */
    public final class SlicedCapture {
        private final ClientWorld world;
        private final WorldChunk chunk;
        private final ChunkSection[] sections;
        private final ChunkSection[] northSections;
        private final ChunkSection[] southSections;
        private final ChunkSection[] westSections;
        private final ChunkSection[] eastSections;
        private final int chunkX;
        private final int chunkZ;
        private final int baseX;
        private final int baseZ;
        private final int bottomY;
        private final int topY;
        private final int highestNonEmptyY;
        private final ChunkShell.QualityTier tier;
        private final boolean provisionalBorder;
        private final long resourcePackGeneration;
        private final ChunkShell.Builder builder;
        private final BlockPos.Mutable pos = new BlockPos.Mutable();
        private final BlockPos.Mutable neighborPos = new BlockPos.Mutable();
        private int nextCol;
        private int exposedBlocksSampled;

        SlicedCapture(
            final ClientWorld world,
            final WorldChunk chunk,
            final WorldChunk northChunk,
            final WorldChunk southChunk,
            final WorldChunk westChunk,
            final WorldChunk eastChunk,
            final int chunkX,
            final int chunkZ,
            final ChunkShell.QualityTier tier,
            final boolean provisionalBorder
        ) {
            this.world = world;
            this.chunk = chunk;
            this.sections = chunk.getSectionArray();
            this.northSections = northChunk != null ? northChunk.getSectionArray() : null;
            this.southSections = southChunk != null ? southChunk.getSectionArray() : null;
            this.westSections = westChunk != null ? westChunk.getSectionArray() : null;
            this.eastSections = eastChunk != null ? eastChunk.getSectionArray() : null;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.baseX = chunkX << 4;
            this.baseZ = chunkZ << 4;
            this.bottomY = world.getBottomY();
            this.topY = world.getTopY();
            this.tier = tier;
            this.provisionalBorder = provisionalBorder;
            this.resourcePackGeneration = sampler.resourcePackGeneration();
            this.builder = new ChunkShell.Builder(tier, SampleSource.REAL_LIVE, world.getTime());
            this.builder.provisionalBorder(provisionalBorder);
            this.highestNonEmptyY = findHighestNonEmptyY(chunk, bottomY, topY);
            // Sample representative chunk water biome tint near surface (clamped to valid world Y)
            final int waterSampleY = Math.max(bottomY, Math.min(topY - 1, highestNonEmptyY >= bottomY ? highestNonEmptyY : 62));
            final int waterTint = tints.resolve(Blocks.WATER.getDefaultState(), world, baseX + 8, waterSampleY, baseZ + 8);
            final int waterBase = sampler.baseColorFor(Blocks.WATER.getDefaultState(), world, pos.set(baseX + 8, waterSampleY, baseZ + 8));
            this.builder.chunkWaterArgb((0xA8 << 24) | (Argb.multiply(waterBase, waterTint) & 0x00FFFFFF));
        }

        /** Advances extraction within {@code budgetNanos}. Returns true when all 256 columns are complete. */
        public boolean stepWithinBudget(final long budgetNanos) {
            if (highestNonEmptyY < bottomY) {
                nextCol = 256;
                return true;
            }
            final long deadline = budgetNanos == Long.MAX_VALUE
                ? Long.MAX_VALUE
                : System.nanoTime() + budgetNanos;
            while (nextCol < 256) {
                final int lx = nextCol & 15;
                final int lz = nextCol >>> 4;
                scanColumn(lx, lz);
                nextCol++;
                // Check budget every 4 columns to amortize System.nanoTime() overhead
                if ((nextCol & 3) == 0 && System.nanoTime() >= deadline) {
                    break;
                }
            }
            return nextCol >= 256;
        }

        public int chunkX() {
            return chunkX;
        }

        public int chunkZ() {
            return chunkZ;
        }

        public boolean isProvisionalBorder() {
            return provisionalBorder;
        }

        /** True if the world changed or a resource-pack reload invalidated cached sprite colors mid-slice. */
        public boolean isStale() {
            return client.world != world || sampler.resourcePackGeneration() != resourcePackGeneration;
        }

        public int columnsCompleted() {
            return nextCol;
        }

        public int exposedBlocksSampled() {
            return exposedBlocksSampled;
        }

        public ChunkShell finish() {
            return builder.build();
        }

        private void scanColumn(final int lx, final int lz) {
            final int wx = baseX + lx;
            final int wz = baseZ + lz;
            final int maxLightY = topY - 1;
            int topSurfaceY = Integer.MIN_VALUE;
            int topOpaqueY = Integer.MIN_VALUE;
            int airAbove = 255;

            boolean inFluidRun = false;
            int fluidTopY = 0;
            int fluidHeight16 = 14;
            boolean fluidFalling = false;
            int fluidArgb = 0;
            int fluidSky = 15;
            int fluidBlockLight = 0;
            int fluidAirGap = 0;
            int fluidDepthCount = 0;

            int y = highestNonEmptyY;
            while (y >= bottomY) {
                final int secIdx = (y - bottomY) >> 4;
                if (secIdx < 0 || secIdx >= sections.length) {
                    if (inFluidRun) {
                        emitFluid(lx, lz, fluidTopY, fluidHeight16, fluidFalling, fluidDepthCount,
                            fluidArgb, fluidSky, fluidBlockLight, fluidAirGap);
                        inFluidRun = false;
                    }
                    y -= 16;
                    continue;
                }
                final ChunkSection section = sections[secIdx];
                if (isSectionEmpty(section)) {
                    if (inFluidRun) {
                        emitFluid(lx, lz, fluidTopY, fluidHeight16, fluidFalling, fluidDepthCount,
                            fluidArgb, fluidSky, fluidBlockLight, fluidAirGap);
                        inFluidRun = false;
                    }
                    final int secBottomY = bottomY + secIdx * 16;
                    airAbove = Math.min(255, airAbove + (y - secBottomY + 1));
                    y = secBottomY - 1;
                    continue;
                }

                final BlockState state = section.getBlockState(lx, (y - bottomY) & 15, lz);
                if (state.isAir()) {
                    if (inFluidRun) {
                        emitFluid(lx, lz, fluidTopY, fluidHeight16, fluidFalling, fluidDepthCount,
                            fluidArgb, fluidSky, fluidBlockLight, fluidAirGap);
                        inFluidRun = false;
                    }
                    airAbove = Math.min(255, airAbove + 1);
                    y--;
                    continue;
                }

                if (topSurfaceY == Integer.MIN_VALUE) {
                    topSurfaceY = y;
                }
                final boolean depthExceeded = topOpaqueY != Integer.MIN_VALUE
                    ? (topOpaqueY - y) > tier.maxScanDepth()
                    : (topSurfaceY - y) > tier.maxScanDepth() + 64;
                if (depthExceeded) {
                    builder.markColumnDepthTruncated(lx, lz);
                    break;
                }

                final FluidState fluid = state.getFluidState();
                final boolean pureFluid = !fluid.isEmpty() && isPureFluidBlock(state);
                if (pureFluid) {
                    if (!inFluidRun) {
                        inFluidRun = true;
                        fluidTopY = y;
                        fluidHeight16 = Math.max(1, Math.min(16, Math.round(fluid.getHeight() * 16.0f)));
                        fluidFalling = isFluidFalling(fluid);
                        final boolean isLava = state.isOf(Blocks.LAVA);
                        final BlockState fluidSampleState = isLava
                            ? Blocks.LAVA.getDefaultState()
                            : Blocks.WATER.getDefaultState();
                        pos.set(wx, y, wz);
                        final int tint = tints.resolve(fluidSampleState, world, wx, y, wz);
                        final long packed = sampler.resolveTopSide(fluidSampleState, world, pos, tint);
                        final int rawTop = (int) (packed >>> 32);
                        fluidArgb = isLava ? (0xFF000000 | (rawTop & 0x00FFFFFF)) : ((0xA8 << 24) | (rawTop & 0x00FFFFFF));
                        fluidSky = skyLightAt(world, pos.set(wx, Math.min(y + 1, maxLightY), wz));
                        fluidBlockLight = isLava ? 15 : blockLightAt(world, pos);
                        fluidAirGap = airAbove;
                        fluidDepthCount = 1;
                        exposedBlocksSampled++;
                    } else {
                        fluidDepthCount++;
                    }
                    airAbove = 0;
                    y--;
                    continue;
                }

                final boolean justExitedFluid = inFluidRun;
                if (inFluidRun) {
                    emitFluid(lx, lz, fluidTopY, fluidHeight16, fluidFalling, fluidDepthCount,
                        fluidArgb, fluidSky, fluidBlockLight, fluidAirGap);
                    inFluidRun = false;
                }

                final boolean fullOpaque = isFullOpaqueBlock(state, world, pos.set(wx, y, wz));
                if (fullOpaque && topOpaqueY == Integer.MIN_VALUE) {
                    topOpaqueY = y;
                }

                // Check 6-neighbor exposure first, then sample max sky light across exposed faces
                // so vertical cliffs and tall walls (>16 blocks high, where y+1 is solid) are
                // neither culled nor rendered pitch dark while deep dark caves remain skipped.
                // Measure dark-depth fallback from topOpaqueY (not tree-canopy topSurfaceY) and
                // always retain the seafloor immediately beneath water so forests and deep oceans
                // never punch transparent holes through to the sky background.
                final int exposedMask = exposedFaceMask(wx, y, wz, topOpaqueY);
                if (exposedMask != 0) {
                    final int aboveY = Math.min(y + 1, maxLightY);
                    int sky = (exposedMask & 1) != 0 ? skyLightAt(world, pos.set(wx, aboveY, wz)) : 0;
                    if (sky == 0) {
                        if ((exposedMask & 4) != 0) sky = Math.max(sky, skyLightAt(world, pos.set(wx + 1, y, wz)));
                        if ((exposedMask & 8) != 0) sky = Math.max(sky, skyLightAt(world, pos.set(wx - 1, y, wz)));
                        if ((exposedMask & 16) != 0) sky = Math.max(sky, skyLightAt(world, pos.set(wx, y, wz + 1)));
                        if ((exposedMask & 32) != 0) sky = Math.max(sky, skyLightAt(world, pos.set(wx, y, wz - 1)));
                    }
                    final boolean withinGroundFallback = topOpaqueY == Integer.MIN_VALUE
                        || (topOpaqueY - y) <= SURFACE_DARK_DEPTH_FALLBACK;
                    if (sky > 0 || justExitedFluid || withinGroundFallback) {
                        final int blAbove = blockLightAt(world, pos.set(wx, aboveY, wz));
                        final int blAt = blockLightAt(world, pos.set(wx, y, wz));
                        final int lum = blockLuminance(state);
                        final int effectiveBl = Math.max(Math.max(blAt, blAbove), lum);
                        final int tint = tints.resolve(state, world, wx, y, wz);
                        final SpriteColorSampler.TopSideSample sample = sampler.resolveTopSideSample(state, world, pos);
                        final long topSide = SpriteColorSampler.applyTopSideTint(sample, tint);
                        final int topArgb = (int) (topSide >>> 32);
                        final int sideArgb = (int) topSide;
                        final int topTint = sample.topTinted() ? (0xFF000000 | (tint & 0x00FFFFFF)) : 0xFFFFFFFF;
                        final int sideTint = sample.hasSideTinted() ? (0xFF000000 | (tint & 0x00FFFFFF)) : 0xFFFFFFFF;
                        final ClassifiedShape cs = classifyBlockState(state);
                        byte flags = cs.flags;
                        final boolean isUntexturedDecor = cs.shape == ShellShape.DECOR_SMALL
                            || (cs.shape == ShellShape.FENCE_POST
                                && ((cs.meta >>> 4) & 0x7) == ShellShape.FENCE_CHAIN);
                        // Invariant: an opaque occluder (whose neighbor faces were culled as buried)
                        // must never be marked FLAG_CUTOUT and discarded in the fragment shader.
                        if (!fullOpaque
                            && sample.cutoutAlpha()
                            && !(state.getBlock() instanceof LeavesBlock)
                            && cs.shape != ShellShape.CROSS_PLANT
                            && !isUntexturedDecor) {
                            flags |= ChunkShell.FLAG_CUTOUT;
                            if (((topArgb >>> 24) & 0xFF) >= 250) {
                                flags &= (byte) ~ChunkShell.FLAG_TRANSLUCENT;
                            }
                        }
                        if (lum >= 8) {
                            flags |= ChunkShell.FLAG_EMISSIVE;
                        }
                        if (!fluid.isEmpty()) {
                            flags |= ChunkShell.FLAG_WATERLOGGED;
                        }
                        builder.addSegment(
                            lx, lz, y, 1,
                            cs.shape, cs.meta, flags,
                            topArgb, sideArgb,
                            sky, effectiveBl, airAbove,
                            sample.topTexSlot(), sample.sideTexSlot(),
                            topTint, sideTint
                        );
                        exposedBlocksSampled++;
                    }
                }

                if (fullOpaque) {
                    airAbove = 0;
                } else {
                    airAbove = Math.max(airAbove, 1);
                }
                y--;
            }

            if (inFluidRun) {
                emitFluid(lx, lz, fluidTopY, fluidHeight16, fluidFalling, fluidDepthCount,
                    fluidArgb, fluidSky, fluidBlockLight, fluidAirGap);
            }
        }

        private void emitFluid(
            final int lx, final int lz,
            final int topY, final int height16, final boolean falling, final int depthBlocks,
            final int argb, final int sky, final int bl, final int airGap
        ) {
            final int bucket = Math.max(0, Math.min(15, depthBlocks / 2));
            builder.addSegment(
                lx, lz, topY, 1,
                ShellShape.FLUID_SURFACE,
                ShellShape.fluidSurfaceMeta(height16, falling, bucket),
                (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT),
                argb, argb, sky, bl, airGap
            );
        }

        private int exposedFaceMask(final int wx, final int y, final int wz, final int topOpaqueY) {
            int mask = 0;
            if (isNonOpaqueNeighbor(wx, y + 1, wz, topOpaqueY)) mask |= 1;
            if (isNonOpaqueNeighbor(wx, y - 1, wz, topOpaqueY)) mask |= 2;
            if (isNonOpaqueNeighbor(wx + 1, y, wz, topOpaqueY)) mask |= 4;
            if (isNonOpaqueNeighbor(wx - 1, y, wz, topOpaqueY)) mask |= 8;
            if (isNonOpaqueNeighbor(wx, y, wz + 1, topOpaqueY)) mask |= 16;
            if (isNonOpaqueNeighbor(wx, y, wz - 1, topOpaqueY)) mask |= 32;
            return mask;
        }

        private boolean isNonOpaqueNeighbor(final int wx, final int y, final int wz, final int topOpaqueY) {
            if (y < bottomY || y >= topY) {
                return true;
            }
            final int ncx = wx >> 4;
            final int ncz = wz >> 4;
            final ChunkSection[] nSections;
            if (ncx == chunkX && ncz == chunkZ) {
                nSections = sections;
            } else {
                if (ncx == chunkX) {
                    nSections = ncz < chunkZ ? northSections : southSections;
                } else {
                    nSections = ncx < chunkX ? westSections : eastSections;
                }
                if (nSections == null) {
                    // Measure unloaded-border exposure below the first opaque terrain surface so
                    // trees above border chunks never suppress forest-floor slope walls.
                    return topOpaqueY == Integer.MIN_VALUE
                        || (topOpaqueY - y) <= UNLOADED_BORDER_EXPOSURE_DEPTH;
                }
            }
            final int secIdx = (y - bottomY) >> 4;
            if (secIdx < 0 || secIdx >= nSections.length || isSectionEmpty(nSections[secIdx])) {
                return true;
            }
            final BlockState ns = nSections[secIdx].getBlockState(wx & 15, (y - bottomY) & 15, wz & 15);
            if (ns.isAir() || !ns.getFluidState().isEmpty()) {
                return true;
            }
            return !isFullOpaqueBlock(ns, world, neighborPos.set(wx, y, wz));
        }
    }

    record ClassifiedShape(ShellShape shape, short meta, byte flags) {
    }

    private static final java.util.concurrent.ConcurrentHashMap<BlockState, ClassifiedShape> SHAPE_CACHE =
        new java.util.concurrent.ConcurrentHashMap<>(512);

    /**
     * Property- and registry-path-driven classifier mapping live Minecraft {@link BlockState}s
     * to all 11 {@link ShellShape} categories cleanly across MC 1.17.1–26.4.
     * Results are cached by singleton {@link BlockState}.
     */
    static ClassifiedShape classifyBlockState(final BlockState state) {
        return SHAPE_CACHE.computeIfAbsent(state, McChunkShellExtractor::computeClassifyBlockState);
    }

    private static ClassifiedShape computeClassifyBlockState(final BlockState state) {
        final Block block = state.getBlock();
        final Identifier id = Regs.blocks().getId(block);
        final String path = id == null ? "" : id.getPath();

        // 1. SNOW_LAYER (snow 1..8 layers & carpets 1/16)
        if (block instanceof SnowBlock && state.contains(Properties.LAYERS)) {
            final int layers = state.get(Properties.LAYERS);
            return new ClassifiedShape(ShellShape.SNOW_LAYER, ShellShape.snowLayerMeta(layers * 2), (byte) 0);
        }
        if (path.endsWith("_carpet") || path.equals("moss_carpet")) {
            return new ClassifiedShape(ShellShape.SNOW_LAYER, ShellShape.snowLayerMeta(1), (byte) 0);
        }

        // 2. SLAB_BOTTOM / SLAB_TOP (plus farmland/dirt_path 15/16 & trapdoors 3/16)
        if (state.contains(Properties.SLAB_TYPE)) {
            final String slabName = state.get(Properties.SLAB_TYPE).toString();
            if ("top".equalsIgnoreCase(slabName)) {
                return new ClassifiedShape(ShellShape.SLAB_TOP, ShellShape.slabTopMeta(8), (byte) 0);
            }
            if ("bottom".equalsIgnoreCase(slabName)) {
                return new ClassifiedShape(ShellShape.SLAB_BOTTOM, ShellShape.slabBottomMeta(8), (byte) 0);
            }
            return new ClassifiedShape(ShellShape.FULL_CUBE, (short) 0, (byte) 0);
        }
        if (path.equals("farmland") || path.equals("dirt_path") || path.equals("grass_path")) {
            return new ClassifiedShape(ShellShape.SLAB_BOTTOM, ShellShape.slabBottomMeta(15), (byte) 0);
        }

        // 3. STAIRS (4 facings x 2 halves x 5 shapes)
        if (state.contains(Properties.STAIR_SHAPE) && state.contains(Properties.HORIZONTAL_FACING) && state.contains(Properties.BLOCK_HALF)) {
            final int facing = horizontalFacingIndex(state.get(Properties.HORIZONTAL_FACING));
            final boolean topHalf = "top".equalsIgnoreCase(state.get(Properties.BLOCK_HALF).toString());
            final String sName = state.get(Properties.STAIR_SHAPE).toString().toLowerCase();
            final int stairShape;
            if (sName.equals("inner_left")) stairShape = ShellShape.STAIR_INNER_LEFT;
            else if (sName.equals("inner_right")) stairShape = ShellShape.STAIR_INNER_RIGHT;
            else if (sName.equals("outer_left")) stairShape = ShellShape.STAIR_OUTER_LEFT;
            else if (sName.equals("outer_right")) stairShape = ShellShape.STAIR_OUTER_RIGHT;
            else stairShape = ShellShape.STAIR_STRAIGHT;
            return new ClassifiedShape(ShellShape.STAIRS, ShellShape.stairsMeta(facing, topHalf, stairShape), (byte) 0);
        }

        // 4. WALL (9-bit N/E/S/W none/low/tall + UP)
        if (state.contains(Properties.NORTH_WALL_SHAPE) && state.contains(Properties.EAST_WALL_SHAPE)
            && state.contains(Properties.SOUTH_WALL_SHAPE) && state.contains(Properties.WEST_WALL_SHAPE)) {
            final int n = wallShapeCode(state.get(Properties.NORTH_WALL_SHAPE).toString());
            final int e = wallShapeCode(state.get(Properties.EAST_WALL_SHAPE).toString());
            final int s = wallShapeCode(state.get(Properties.SOUTH_WALL_SHAPE).toString());
            final int w = wallShapeCode(state.get(Properties.WEST_WALL_SHAPE).toString());
            final boolean up = state.contains(Properties.UP) && state.get(Properties.UP);
            return new ClassifiedShape(ShellShape.WALL, ShellShape.wallMeta(n, e, s, w, up), (byte) 0);
        }

        // 5. FENCE_POST (wood fence, iron bars, glass panes, chains)
        if (path.equals("chain") || path.equals("iron_chain")) {
            return new ClassifiedShape(ShellShape.FENCE_POST,
                ShellShape.fenceMeta(false, false, false, false, ShellShape.FENCE_CHAIN), (byte) 0);
        }
        if ((path.endsWith("_fence") || path.endsWith("_pane") || path.equals("iron_bars"))
            && state.contains(Properties.NORTH) && state.contains(Properties.EAST)
            && state.contains(Properties.SOUTH) && state.contains(Properties.WEST)) {
            final int subtype = path.equals("iron_bars") ? ShellShape.FENCE_IRON_BARS
                : path.endsWith("_pane") ? ShellShape.FENCE_GLASS_PANE
                : ShellShape.FENCE_WOOD;
            final byte f = subtype == ShellShape.FENCE_GLASS_PANE ? ChunkShell.FLAG_TRANSLUCENT : (byte) 0;
            return new ClassifiedShape(
                ShellShape.FENCE_POST,
                ShellShape.fenceMeta(
                    state.get(Properties.NORTH), state.get(Properties.EAST),
                    state.get(Properties.SOUTH), state.get(Properties.WEST), subtype
                ),
                f
            );
        }

        // 6. DECOR_SMALL (torches, lanterns, chests)
        if (path.equals("torch") || path.equals("wall_torch")
            || path.endsWith("_torch") || path.endsWith("_wall_torch")) {
            final boolean wall = path.equals("wall_torch") || path.endsWith("_wall_torch");
            final int facing = wall && state.contains(Properties.HORIZONTAL_FACING)
                ? horizontalFacingIndex(state.get(Properties.HORIZONTAL_FACING)) : 0;
            return new ClassifiedShape(ShellShape.DECOR_SMALL,
                ShellShape.decorSmallMeta(ShellShape.DECOR_TORCH, wall, facing, 10), ChunkShell.FLAG_EMISSIVE);
        }
        if (path.contains("lantern") && state.contains(Properties.HANGING)) {
            final boolean hanging = state.get(Properties.HANGING);
            return new ClassifiedShape(ShellShape.DECOR_SMALL,
                ShellShape.decorSmallMeta(
                    hanging ? ShellShape.DECOR_HANGING_LANTERN : ShellShape.DECOR_STANDING_LANTERN,
                    false, 0, 9
                ),
                ChunkShell.FLAG_EMISSIVE);
        }
        if (path.endsWith("chest")) {
            return new ClassifiedShape(ShellShape.DECOR_SMALL,
                ShellShape.decorSmallMeta(ShellShape.DECOR_CHEST, false, 0, 14), (byte) 0);
        }

        // 7. THIN_COVER (rails, vines, lily pad, glow lichen, pressure plates)
        if (path.endsWith("rail")) {
            return new ClassifiedShape(ShellShape.THIN_COVER, ShellShape.thinCoverMeta(ShellShape.COVER_DOWN, 2), (byte) 0);
        }
        if (block instanceof VineBlock || path.equals("glow_lichen")) {
            int mask = 0;
            if (state.contains(Properties.UP) && state.get(Properties.UP)) mask |= ShellShape.COVER_UP;
            if (state.contains(Properties.DOWN) && state.get(Properties.DOWN)) mask |= ShellShape.COVER_DOWN;
            if (state.contains(Properties.NORTH) && state.get(Properties.NORTH)) mask |= ShellShape.COVER_NORTH;
            if (state.contains(Properties.EAST) && state.get(Properties.EAST)) mask |= ShellShape.COVER_EAST;
            if (state.contains(Properties.SOUTH) && state.get(Properties.SOUTH)) mask |= ShellShape.COVER_SOUTH;
            if (state.contains(Properties.WEST) && state.get(Properties.WEST)) mask |= ShellShape.COVER_WEST;
            if (mask == 0) mask = ShellShape.COVER_NORTH;
            return new ClassifiedShape(ShellShape.THIN_COVER, ShellShape.thinCoverMeta(mask, 1), ChunkShell.FLAG_TRANSLUCENT);
        }
        if (path.equals("lily_pad") || path.endsWith("_pressure_plate")) {
            return new ClassifiedShape(ShellShape.THIN_COVER, ShellShape.thinCoverMeta(ShellShape.COVER_DOWN, 0), (byte) 0);
        }

        // 8. CROSS_PLANT (grass, ferns, flowers, saplings, mushrooms, bushes)
        if (path.equals("short_grass") || path.equals("grass") || path.equals("tall_grass")
            || path.contains("fern") || path.equals("poppy") || path.equals("dandelion")
            || path.equals("cornflower") || path.equals("oxeye_daisy") || path.equals("blue_orchid")
            || path.equals("allium") || path.equals("azure_bluet") || path.endsWith("_tulip")
            || path.equals("lily_of_the_valley") || path.equals("sunflower") || path.equals("lilac")
            || path.equals("rose_bush") || path.equals("peony") || path.endsWith("_sapling")
            || path.equals("dead_bush") || path.equals("sugar_cane") || path.endsWith("_mushroom")
            || path.equals("torchflower") || path.equals("torchflower_crop")) {
            return new ClassifiedShape(ShellShape.CROSS_PLANT,
                ShellShape.crossPlantMeta(12, false), ChunkShell.FLAG_TRANSLUCENT);
        }

        // 9. FULL_CUBE (default solid / leaves / glass / logs with axis meta)
        int axis = 0;
        if (state.contains(Properties.AXIS)) {
            final String a = state.get(Properties.AXIS).toString();
            if ("x".equalsIgnoreCase(a)) axis = 1;
            else if ("z".equalsIgnoreCase(a)) axis = 2;
        }
        byte f = 0;
        if (block instanceof LeavesBlock || path.contains("glass") || path.equals("ice")) {
            f |= ChunkShell.FLAG_TRANSLUCENT;
        }
        return new ClassifiedShape(ShellShape.FULL_CUBE, ShellShape.fullCubeMeta(axis), f);
    }

    private static int horizontalFacingIndex(final Direction dir) {
        switch (dir) {
            case NORTH: return ShellShape.FACE_NORTH;
            case EAST:  return ShellShape.FACE_EAST;
            case SOUTH: return ShellShape.FACE_SOUTH;
            default:    return ShellShape.FACE_WEST;
        }
    }

    private static int wallShapeCode(final String name) {
        if ("tall".equalsIgnoreCase(name)) return ShellShape.WALL_TALL;
        if ("low".equalsIgnoreCase(name)) return ShellShape.WALL_LOW;
        return ShellShape.WALL_NONE;
    }

    private static boolean isPureFluidBlock(final BlockState state) {
        return state.isOf(Blocks.WATER)
            || state.isOf(Blocks.LAVA)
            || state.isOf(Blocks.SEAGRASS)
            || state.isOf(Blocks.TALL_SEAGRASS)
            || state.isOf(Blocks.KELP)
            || state.isOf(Blocks.KELP_PLANT)
            || state.isOf(Blocks.BUBBLE_COLUMN);
    }

    private static boolean isFluidFalling(final FluidState fluid) {
        //#if MC>=260100
        //$$ return !fluid.isSource();
        //#else
        return !fluid.isStill();
        //#endif
    }

    private static int findHighestNonEmptyY(final WorldChunk chunk, final int bottomY, final int topY) {
        final ChunkSection[] sections = chunk.getSectionArray();
        for (int i = sections.length - 1; i >= 0; i--) {
            if (!isSectionEmpty(sections[i])) {
                return Math.min(topY - 1, bottomY + i * 16 + 15);
            }
        }
        return bottomY - 1;
    }

    private static boolean isSectionEmpty(final ChunkSection section) {
        //#if MC>=11800
        //$$ return section == null || section.isEmpty();
        //#else
        return ChunkSection.isEmpty(section);
        //#endif
    }

    private static int skyLightAt(final ClientWorld world, final BlockPos pos) {
        //#if MC>=260100
        //$$ return world.getBrightness(LightLayer.SKY, pos);
        //#else
        return world.getLightLevel(LightType.SKY, pos);
        //#endif
    }

    private static int blockLightAt(final ClientWorld world, final BlockPos pos) {
        //#if MC>=260100
        //$$ return world.getBrightness(LightLayer.BLOCK, pos);
        //#else
        return world.getLightLevel(LightType.BLOCK, pos);
        //#endif
    }

    static int blockLuminance(final BlockState state) {
        //#if MC>=260100
        //$$ return state.getLightEmission();
        //#else
        return state.getLuminance();
        //#endif
    }

    static boolean isFullOpaqueBlock(final BlockState state, final ClientWorld world, final BlockPos pos) {
        if (!state.isOpaque()) {
            return false;
        }
        //#if MC>=260100
        //$$ return state.getLightDampening() > 0 && state.isSolidRender();
        //#elseif MC>=12103
        //$$ return state.getOpacity() > 0 && state.isOpaqueFullCube();
        //#else
        return state.getOpacity(world, pos) > 0 && state.isOpaqueFullCube(world, pos);
        //#endif
    }

    /** Cross-version client tick-rate probe for 14:00 tick-acceleration lock (Section 5.2). */
    public static float currentTickRate(final ClientWorld world) {
        //#if MC>=260100
        //$$ return world.tickRateManager().tickrate();
        //#elseif MC>=12003
        //$$ return world.getTickManager().getTickRate();
        //#else
        return 20.0f;
        //#endif
    }

    /**
     * Client {@code TickManager} only exposes tick-rate and frozen state; server-side
     * {@code /tick sprint} is caught across all 15 MC versions by {@code TickAccelerationLock}'s
     * universal {@code dayTime} sliding-window detector ({@code > 25 ticks/s}).
     */
    public static boolean isTickSprinting(final ClientWorld world) {
        return false;
    }

    /**
     * Cross-version dayTime probe (0 = 06:00 sunrise, 6000 = 12:00 noon, 12000 = 18:00 sunset,
     * 18000 = 00:00 midnight) for 12-step hourly atmosphere selection (Section 5.2).
     * On MC 1.21.11–26.4, {@code ClientLevel.getDayTime()} was replaced by
     * {@code EnvironmentAttributes.SUN_ANGLE_VISUAL} (degrees, 0 = noon, 90 = sunset).
     */
    public static long currentDayTime(final ClientWorld world) {
        //#if MC>=12111
        //$$ final float sunDeg = world.getEnvironmentAttributes().getAttributeValue(
        //$$     EnvironmentAttributes.SUN_ANGLE_VISUAL
        //$$ );
        //$$ final float norm = ((sunDeg + 90.0f) % 360.0f + 360.0f) % 360.0f;
        //$$ return Math.round(norm * (24000.0f / 360.0f));
        //#else
        return world.getTimeOfDay();
        //#endif
    }
}
