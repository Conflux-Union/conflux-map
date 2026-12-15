package cn.net.rms.confluxmap.mc.snapshot;

import cn.net.rms.confluxmap.compat.Regs;
import cn.net.rms.confluxmap.core.color.LightTint;
import cn.net.rms.confluxmap.core.color.OverlaySlotAssignment;
import cn.net.rms.confluxmap.core.color.OverlayVisibility;
import cn.net.rms.confluxmap.core.color.ShadingPipeline;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.ChunkSnapshotArrays;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.core.util.Clamp;
import cn.net.rms.confluxmap.mc.color.BiomeTintResolver;
import cn.net.rms.confluxmap.mc.color.SpriteColorSampler;
import cn.net.rms.confluxmap.core.terrain.CaveChunkResult;
import cn.net.rms.confluxmap.core.terrain.TerrainResult;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.CarpetBlock;
import net.minecraft.block.FlowerBlock;
import net.minecraft.block.PaneBlock;
import net.minecraft.block.PlantBlock;
import net.minecraft.block.LeavesBlock;
import net.minecraft.block.SnowBlock;
import net.minecraft.block.TallFlowerBlock;
import net.minecraft.block.TallPlantBlock;
import net.minecraft.block.TransparentBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.fluid.FluidState;
import net.minecraft.state.property.Properties;
import net.minecraft.tag.BlockTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.Heightmap;
import net.minecraft.world.LightType;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.ChunkStatus;
import net.minecraft.world.chunk.WorldChunk;

/**
 * Builds immutable {@link ChunkSnapshot}s from live client chunks, per
 * surface-color-sampling.md §1-§3 (top-down surface/color/tint) for
 * {@link MapLayer.Type#SURFACE}/{@link MapLayer.Type#END_SURFACE}, and per
 * cave-nether-layers.md §2 (bounded pivot-relative floor scan) for every other
 * layer. Must only be called on the main thread; the produced snapshot is safe
 * to hand to worker threads.
 */
public final class McChunkSnapshotFactory {
    /** Brightness of the solid-rock cross-section drawn where the floor scan finds no opening. */
    private static final float CROSS_SECTION_DARKEN = 0.4f;
    /** cave-nether-layers.md §2.1: the upward branch's fixed search window above the pivot. */
    private static final int UPWARD_SCAN_CAP = 10;

    private final MinecraftClient client;
    private final SpriteColorSampler sampler;
    private final ChunkTintSampler tints;
    private final java.util.function.BooleanSupplier bedrockThicknessShading;

    public McChunkSnapshotFactory(
        final MinecraftClient client,
        final SpriteColorSampler sampler,
        final BiomeTintResolver tintResolver
    ) {
        this(client, sampler, tintResolver, () -> true);
    }

    public McChunkSnapshotFactory(
        final MinecraftClient client,
        final SpriteColorSampler sampler,
        final BiomeTintResolver tintResolver,
        final java.util.function.BooleanSupplier bedrockThicknessShading
    ) {
        this.client = client;
        this.sampler = sampler;
        this.tints = new ChunkTintSampler(client, tintResolver);
        this.bedrockThicknessShading = bedrockThicknessShading;
    }

    /**
     * Null if the chunk is not currently loaded. {@code pivotY} is only consulted for
     * layers using the cave-nether-layers.md §2 floor scan (ignored for SURFACE/END_SURFACE,
     * which keep using the world heightmap); see {@link cn.net.rms.confluxmap.mc.world.LayerSelector}
     * for how callers derive it (debounced viewpoint Y, a slice's fixed Y, or the nether-roof pivot).
     */
    public ChunkSnapshot snapshot(final int chunkX, final int chunkZ, final MapLayer layer, final int pivotY, final long sessionToken) {
        final ClientWorld world = client.world;
        if (world == null) {
            return null;
        }
        final WorldChunk chunk = (WorldChunk) world.getChunkManager().getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
        if (chunk == null) {
            return null;
        }

        final ChunkSnapshotArrays arrays = new ChunkSnapshotArrays();

        final BlockPos.Mutable pos = new BlockPos.Mutable();
        final int baseX = chunkX << 4;
        final int baseZ = chunkZ << 4;
        tints.beginChunk(world, chunkX, chunkZ);

        if (layer.type() == MapLayer.Type.SURFACE || layer.type() == MapLayer.Type.END_SURFACE) {
            final Heightmap heightmap = chunk.getHeightmap(Heightmap.Type.MOTION_BLOCKING);
            final int bottomY = world.getBottomY();
            final int topY = world.getTopY();
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    sampleColumn(
                        chunk, world, pos, baseX, baseZ, x, z, bottomY, topY, heightmap, z * 16 + x,
                        arrays.surfaceY, arrays.fluidDepth, arrays.baseArgb, arrays.tintArgb,
                        arrays.overlayArgb, arrays.kind, arrays.light,
                        arrays.xaeroBaseArgb, arrays.xaeroOverlayArgb
                    );
                }
            }
        } else {
            final boolean netherAmbient = isNetherLayer(layer.type());
            final boolean deferBlockLight = layer.type() == MapLayer.Type.NETHER_CEILING;
            final int worldMinY = world.getBottomY();
            final int worldMaxY = world.getTopY();
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    sampleFloorColumn(
                        chunk, world, pos, baseX, baseZ, x, z, pivotY, worldMinY, worldMaxY,
                        netherAmbient, deferBlockLight, z * 16 + x,
                        arrays.surfaceY, arrays.fluidDepth, arrays.baseArgb, arrays.tintArgb,
                        arrays.overlayArgb, arrays.kind, arrays.light
                    );
                }
            }
            System.arraycopy(arrays.baseArgb, 0, arrays.xaeroBaseArgb, 0, ChunkSnapshot.COLUMNS);
            System.arraycopy(arrays.overlayArgb, 0, arrays.xaeroOverlayArgb, 0, ChunkSnapshot.COLUMNS);
        }
        BiomeIdentityCapture.capture(
            world, chunk, pos, baseX, baseZ, arrays.surfaceY, arrays.biomeId, tints.biomeIdentityWindow()
        );
        return arrays.toSnapshot(chunkX, chunkZ, sessionToken, world.getTime());
    }

    /**
     * Finishes a worker-selected cave chunk without repeating its vertical scan. Only the
     * selected floor and optional overlay positions touch Minecraft state, tint, models and
     * lighting here; a concurrent block change rejects the result so the dirty queue can retry.
     */
    public ChunkSnapshot finishFloorSelection(
        final TerrainResult envelope, final MapLayer layer, final long sessionToken
    ) {
        final ClientWorld world = client.world;
        if (world == null || envelope.sessionToken() != sessionToken) {
            return null;
        }
        final CaveChunkResult selection = envelope.result();
        final WorldChunk chunk = (WorldChunk) world.getChunkManager().getChunk(
            selection.chunkX(), selection.chunkZ(), ChunkStatus.FULL, false
        );
        if (chunk == null) {
            return null;
        }

        final short[] surfaceY = selection.surfaceY().clone();
        final ChunkSnapshotArrays arrays = new ChunkSnapshotArrays();
        java.util.Arrays.fill(arrays.tintArgb, 0xFFFFFFFF);

        final BlockPos.Mutable pos = new BlockPos.Mutable();
        final int baseX = selection.chunkX() << 4;
        final int baseZ = selection.chunkZ() << 4;
        final int worldMaxY = world.getTopY();
        final boolean netherAmbient = isNetherLayer(layer.type());
        tints.beginChunk(world, selection.chunkX(), selection.chunkZ());
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                final int index = z * 16 + x;
                final int expectedFloor = selection.floorStateId()[index];
                if (expectedFloor < 0) {
                    writeVoid(
                        index, selection.pivotY(), surfaceY, arrays.kind, arrays.baseArgb,
                        arrays.tintArgb, arrays.overlayArgb, arrays.fluidDepth, arrays.light
                    );
                    continue;
                }
                final int y = surfaceY[index];
                final int worldX = baseX + x;
                final int worldZ = baseZ + z;
                pos.set(worldX, y, worldZ);
                final BlockState rawFloor = chunk.getBlockState(pos);
                if (Block.getRawIdFromState(rawFloor) != expectedFloor) {
                    return null;
                }
                final BlockState floor = collapse(rawFloor);
                final int floorTint = tints.resolve(floor, world, worldX, y, worldZ);
                int color = Argb.multiply(sampler.colorFor(floor, world, pos), floorTint);
                if (selection.crossSection()[index]) {
                    color = Argb.scale(color, CROSS_SECTION_DARKEN);
                } else {
                    color = applyLight(color, pos, world, floor.getBlock(), netherAmbient);
                }

                int overlayColor = Argb.TRANSPARENT;
                final int expectedOverlay = selection.overlayStateId()[index];
                if (expectedOverlay >= 0 && y + 1 < worldMaxY) {
                    pos.set(worldX, y + 1, worldZ);
                    final BlockState rawOverlay = chunk.getBlockState(pos);
                    if (Block.getRawIdFromState(rawOverlay) != expectedOverlay) {
                        return null;
                    }
                    final BlockState overlay = collapse(rawOverlay);
                    final int overlayTint = tints.resolve(
                        overlay, world, worldX, y + 1, worldZ
                    );
                    overlayColor = applyLight(
                        Argb.multiply(sampler.colorFor(overlay, world, pos), overlayTint),
                        pos, world, overlay.getBlock(), netherAmbient
                    );
                }
                arrays.baseArgb[index] = color;
                arrays.overlayArgb[index] = overlayColor;
                arrays.kind[index] = (byte) classifySurfaceKind(floor.getBlock()).ordinal();
                arrays.light[index] = sampleBlockLightAbove(
                    world, pos, worldX, y, worldZ, worldMaxY
                );
            }
        }
        System.arraycopy(arrays.baseArgb, 0, arrays.xaeroBaseArgb, 0, ChunkSnapshot.COLUMNS);
        System.arraycopy(arrays.overlayArgb, 0, arrays.xaeroOverlayArgb, 0, ChunkSnapshot.COLUMNS);
        BiomeIdentityCapture.capture(
            world, chunk, pos, baseX, baseZ, surfaceY, arrays.biomeId, tints.biomeIdentityWindow()
        );
        return arrays.toSnapshot(
            selection.chunkX(), selection.chunkZ(), sessionToken, selection.revision(), surfaceY
        );
    }

    private void sampleColumn(
        final WorldChunk chunk,
        final ClientWorld world,
        final BlockPos.Mutable pos,
        final int baseX,
        final int baseZ,
        final int localX,
        final int localZ,
        final int bottomY,
        final int topY,
        final Heightmap heightmap,
        final int index,
        final short[] surfaceY,
        final byte[] fluidDepth,
        final int[] baseArgb,
        final int[] tintArgb,
        final int[] overlayArgb,
        final byte[] kind,
        final byte[] light,
        final int[] xaeroBaseArgb,
        final int[] xaeroOverlayArgb
    ) {
        final int worldX = baseX + localX;
        final int worldZ = baseZ + localZ;

        int y = heightmap.get(localX, localZ) - 1;
        if (y < bottomY) {
            writeVoidColumn(index, surfaceY, kind, baseArgb, tintArgb, overlayArgb, fluidDepth, light);
            return;
        }
        pos.set(worldX, y, worldZ);
        BlockState state = collapse(chunk.getBlockState(pos));

        BlockState topOverlay = null;
        int topOverlayY = 0;
        BlockState bottomOverlay = null;
        int bottomOverlayY = 0;
        boolean descended = false;

        while (!isOpaque(state, world, pos) && y > bottomY) {
            if (!descended) {
                topOverlay = state;
                topOverlayY = y;
            }
            bottomOverlay = state;
            bottomOverlayY = y;
            descended = true;
            y--;
            pos.setY(y);
            state = collapse(chunk.getBlockState(pos));
        }
        if (!isOpaque(state, world, pos)) {
            // World bottom reached without an opaque block. A glass-family cover that runs out
            // of world (quadra-gen's flat glass quadrant, glass bridges over the void) is itself
            // the visible surface - the same promotion the companion's summarizer applies -
            // instead of the §1 void fallback, which would render the glass transparent.
            if (isLightPermeableCover(topOverlay)) {
                writeSurface(
                    index, worldX, worldZ, topY, pos, world,
                    topOverlay, topOverlayY, classifySurfaceKind(topOverlay.getBlock()),
                    null, 0, null, 0, null, 0, false,
                    surfaceY, fluidDepth, baseArgb, tintArgb, overlayArgb, kind, light,
                    xaeroBaseArgb, xaeroOverlayArgb
                );
                // The promoted cover keeps its texture's own translucency: a translucent glass
                // floor over the void tints the map background like the glass tints the world
                // beneath it, instead of painting an opaque plate.
                if (isXaeroInvisible(topOverlay)) {
                    xaeroBaseArgb[index] = Argb.TRANSPARENT;
                    xaeroOverlayArgb[index] = Argb.TRANSPARENT;
                }
                return;
            }
            // §1 void fallback.
            writeVoidColumn(index, surfaceY, kind, baseArgb, tintArgb, overlayArgb, fluidDepth, light);
            return;
        }

        // Both branches interpret the column through the shared OverlaySlotAssignment seam: the
        // slot rules (air never fills a slot, thin-cover promotion, transparent/foliage split)
        // live exactly once there instead of being re-derived per branch here.
        final OverlaySlotAssignment<BlockState> slots;
        if (!descended) {
            pos.set(worldX, y + 1, worldZ);
            final BlockState above = collapse(chunk.getBlockState(pos));
            slots = OverlaySlotAssignment.forSurfaceColumn(
                state, y, above, BlockState::isAir, McChunkSnapshotFactory::isPromotedSurfaceCover
            );
        } else {
            slots = OverlaySlotAssignment.forDescent(
                state, y, topOverlay, topOverlayY, bottomOverlay, bottomOverlayY,
                BlockState::isAir, McChunkSnapshotFactory::isPromotedSurfaceCover
            );
        }
        final BlockState surfaceState = slots.surface();
        final int surfaceYVal = slots.surfaceY();
        // Mutable copies: the seafloor scan below fills still-empty overlay slots with
        // capturable underwater layers (coral, submerged decoration) beneath the fluid.
        BlockState transparentOverlay = slots.transparentOverlay();
        int transparentOverlayY = slots.transparentOverlayY();
        BlockState foliageOverlay = slots.foliageOverlay();
        int foliageOverlayY = slots.foliageOverlayY();

        final Block surfaceBlock = surfaceState.getBlock();
        final SurfaceKind resolvedKind = classifySurfaceKind(surfaceBlock);
        final boolean seafloorScan = resolvedKind == SurfaceKind.WATER || resolvedKind == SurfaceKind.ICE;

        BlockState seafloorState = null;
        int seafloorY = 0;
        boolean bottomless = false;

        if (seafloorScan) {
            int scanY = surfaceYVal - 1;
            pos.set(worldX, scanY, worldZ);
            BlockState scan = collapse(chunk.getBlockState(pos));
            while (scanY > bottomY && seafloorContinues(scan, world, pos)) {
                if (isSeafloorCapturable(scan)) {
                    if (transparentOverlay == null) {
                        transparentOverlay = scan;
                        transparentOverlayY = scanY;
                    } else if (foliageOverlay == null && !scan.equals(transparentOverlay)) {
                        foliageOverlay = scan;
                        foliageOverlayY = scanY;
                    }
                }
                scanY--;
                pos.setY(scanY);
                scan = collapse(chunk.getBlockState(pos));
            }
            if (scanY <= bottomY && seafloorContinues(scan, world, pos)) {
                bottomless = true;
            } else {
                seafloorState = scan;
                seafloorY = scanY;
            }
        }

        writeSurface(
            index, worldX, worldZ, topY, pos, world,
            surfaceState, surfaceYVal, resolvedKind,
            transparentOverlay, transparentOverlayY, foliageOverlay, foliageOverlayY,
            seafloorState, seafloorY, bottomless,
            surfaceY, fluidDepth, baseArgb, tintArgb, overlayArgb, kind, light,
            xaeroBaseArgb, xaeroOverlayArgb
        );
    }

    private void writeSurface(
        final int index,
        final int worldX,
        final int worldZ,
        final int topY,
        final BlockPos.Mutable pos,
        final ClientWorld world,
        final BlockState surfaceState,
        final int surfaceYVal,
        final SurfaceKind resolvedKind,
        final BlockState transparentOverlay,
        final int transparentOverlayY,
        final BlockState foliageOverlay,
        final int foliageOverlayY,
        final BlockState seafloorState,
        final int seafloorY,
        final boolean bottomless,
        final short[] surfaceY,
        final byte[] fluidDepth,
        final int[] baseArgb,
        final int[] tintArgb,
        final int[] overlayArgb,
        final byte[] kind,
        final byte[] light,
        final int[] xaeroBaseArgb,
        final int[] xaeroOverlayArgb
    ) {
        pos.set(worldX, surfaceYVal, worldZ);
        final int surfaceBaseColor = sampler.colorFor(surfaceState, world, pos);
        final int xaeroSurfaceBaseColor = sampler.xaeroColorFor(surfaceState, world, pos);
        final int surfaceTintColor = tints.resolve(surfaceState, world, worldX, surfaceYVal, worldZ);
        light[index] = sampleBlockLightAbove(world, pos, worldX, surfaceYVal, worldZ, topY);

        if (resolvedKind == SurfaceKind.WATER || resolvedKind == SurfaceKind.ICE) {
            // baseArgb/tintArgb hold the water/ice surface's own color; overlayArgb is repurposed to
            // hold the pre-composited floor (seafloor + underwater overlays) beneath it - see §5.
            int waterColor = Argb.multiply(surfaceBaseColor, surfaceTintColor);
            if (transparentOverlay != null) {
                waterColor = Argb.over(coloredLayer(transparentOverlay, transparentOverlayY, worldX, worldZ, pos, world), waterColor);
            }
            baseArgb[index] = waterColor;
            // Mirror the composition above, gated by the same Xaero marker rule as the land
            // branch: measured against the real Xaero mod, it draws a transparent cover (glass)
            // on water both flush and with an air gap above, but the transparent slot carries
            // the top-most crossed block - a torch standing on a glass bridge over water must
            // stay hidden exactly like a torch over land.
            int xaeroWaterColor = Argb.multiply(xaeroSurfaceBaseColor, surfaceTintColor);
            if (transparentOverlay != null && !isXaeroInvisible(transparentOverlay)) {
                xaeroWaterColor = Argb.over(
                    xaeroColoredLayer(transparentOverlay, transparentOverlayY, worldX, worldZ, pos, world),
                    xaeroWaterColor
                );
            }
            xaeroBaseArgb[index] = xaeroWaterColor;
            tintArgb[index] = 0xFFFFFFFF;

            int floorComposite = Argb.TRANSPARENT;
            int xaeroFloorComposite = Argb.TRANSPARENT;
            int depth = 0;
            if (!bottomless && seafloorState != null) {
                floorComposite = coloredLayer(seafloorState, seafloorY, worldX, worldZ, pos, world);
                xaeroFloorComposite = xaeroColoredLayer(seafloorState, seafloorY, worldX, worldZ, pos, world);
                if (foliageOverlay != null) {
                    if (OverlayVisibility.overlayVisible(categorizeOverlay(foliageOverlay), false, false)) {
                        floorComposite = Argb.over(
                            coloredLayer(foliageOverlay, foliageOverlayY, worldX, worldZ, pos, world), floorComposite
                        );
                    }
                    if (!isXaeroInvisible(foliageOverlay)) {
                        xaeroFloorComposite = Argb.over(
                            xaeroColoredLayer(foliageOverlay, foliageOverlayY, worldX, worldZ, pos, world),
                            xaeroFloorComposite
                        );
                    }
                }
                depth = surfaceYVal - seafloorY;
            }
            overlayArgb[index] = floorComposite;
            xaeroOverlayArgb[index] = xaeroFloorComposite;
            fluidDepth[index] = (byte) Math.min(Math.max(depth, 0), 127);
        } else {
            baseArgb[index] = surfaceBaseColor;
            xaeroBaseArgb[index] = xaeroSurfaceBaseColor;
            tintArgb[index] = surfaceTintColor;

            int overlayComposite = Argb.TRANSPARENT;
            int xaeroOverlayComposite = Argb.TRANSPARENT;
            if (foliageOverlay != null) {
                if (OverlayVisibility.overlayVisible(categorizeOverlay(foliageOverlay), false, false)) {
                    overlayComposite = coloredLayer(foliageOverlay, foliageOverlayY, worldX, worldZ, pos, world);
                }
                if (!isXaeroInvisible(foliageOverlay)) {
                    xaeroOverlayComposite = xaeroColoredLayer(
                        foliageOverlay, foliageOverlayY, worldX, worldZ, pos, world
                    );
                }
            }
            if (transparentOverlay != null) {
                final int top = coloredLayer(transparentOverlay, transparentOverlayY, worldX, worldZ, pos, world);
                overlayComposite = overlayComposite == Argb.TRANSPARENT ? top : Argb.over(top, overlayComposite);
                if (!isXaeroInvisible(transparentOverlay)) {
                    final int xaeroTop = xaeroColoredLayer(
                        transparentOverlay, transparentOverlayY, worldX, worldZ, pos, world
                    );
                    xaeroOverlayComposite = xaeroOverlayComposite == Argb.TRANSPARENT
                        ? xaeroTop
                        : Argb.over(xaeroTop, xaeroOverlayComposite);
                }
            }
            overlayArgb[index] = overlayComposite;
            xaeroOverlayArgb[index] = xaeroOverlayComposite;
            fluidDepth[index] = 0;
        }
        surfaceY[index] = clampSurfaceY(surfaceYVal);
        kind[index] = (byte) resolvedKind.ordinal();
    }

    /** Sampled base color x its own tint, already composited, for one overlay/seafloor layer. */
    private int coloredLayer(
        final BlockState state,
        final int y,
        final int worldX,
        final int worldZ,
        final BlockPos.Mutable pos,
        final ClientWorld world
    ) {
        pos.set(worldX, y, worldZ);
        final int base = sampler.colorFor(state, world, pos);
        final int tint = tints.resolve(state, world, worldX, y, worldZ);
        return Argb.multiply(base, tint);
    }

    /** Xaero uses the raw top-quad texture average and its normal biome tint without Conflux detail noise. */
    private int xaeroColoredLayer(
        final BlockState state,
        final int y,
        final int worldX,
        final int worldZ,
        final BlockPos.Mutable pos,
        final ClientWorld world
    ) {
        pos.set(worldX, y, worldZ);
        final int base = sampler.xaeroColorFor(state, world, pos);
        final int tint = tints.resolve(state, world, worldX, y, worldZ);
        return Argb.multiply(base, tint);
    }

    /**
     * Whether the Xaero-styled arrays must drop this decoration: the shared
     * {@link OverlayVisibility} policy in Xaero style, mirroring Xaero's own scan exclusions
     * (the torch marker family and bulk foliage vanish so that style shows the surface
     * beneath them; glass is drawn, as measured against the real mod).
     */
    private static boolean isXaeroInvisible(final BlockState state) {
        return !OverlayVisibility.overlayVisible(categorizeOverlay(state), false, true);
    }

    /**
     * Instance-based classification onto {@link OverlayVisibility.Category} - the authoritative
     * mapping for live capture, richer than the name-based {@link OverlayVisibility#categorize}
     * because block instances also recognize vegetation, which material ids cannot express.
     * The 1.17.1 registry sweep test pins the two representations together; any block the name
     * rules classify must land in the same category here, with the sweep's allowlist documenting
     * the few that cannot (and why they are unreachable as overlays).
     */
    static OverlayVisibility.Category categorizeOverlay(final BlockState state) {
        final Block block = state.getBlock();
        final boolean flower = isFlower(state, block);
        //#if MC>=12100
        //$$ final boolean shortGrass = block == Blocks.SHORT_GRASS;
        //#else
        final boolean shortGrass = block == Blocks.GRASS;
        //#endif
        if (shortGrass || block == Blocks.FERN || (block instanceof TallPlantBlock && !flower)) {
            return OverlayVisibility.Category.BULK_FOLIAGE;
        }
        final String path = Regs.blockId(block).getPath();
        for (final String suffix : OverlayVisibility.MARKER_SUFFIXES) {
            if (path.endsWith(suffix)) {
                return OverlayVisibility.Category.MARKER;
            }
        }
        if (flower || block instanceof PlantBlock || isFloorVegetation(path)) {
            return OverlayVisibility.Category.VEGETATION;
        }
        return OverlayVisibility.Category.OTHER;
    }

    private static boolean isFlower(final BlockState state, final Block block) {
        return block instanceof FlowerBlock || block instanceof TallFlowerBlock
            || state.isIn(BlockTags.FLOWERS)
            //#if MC>=12000
            //$$ || block instanceof net.minecraft.block.PitcherCropBlock
            //#endif
            ;
    }

    /**
     * Cave/nether floor vegetation the block hierarchy does not expose as {@link PlantBlock}
     * (full-block and nether-ecology plants). Matched on registry path, never on {@code Blocks}
     * constants: resolving those at class-init time would force vanilla's block registry to
     * initialize whenever this factory loads, which explodes under the 1.18+ bare test bootstrap.
     */
    private static boolean isFloorVegetation(final String path) {
        switch (path) {
            case "azalea":
            case "flowering_azalea":
            case "big_dripleaf":
            case "spore_blossom":
            case "brown_mushroom":
            case "red_mushroom":
            case "nether_wart":
            case "cave_vines":
            case "cave_vines_plant":
            case "weeping_vines":
            case "weeping_vines_plant":
            case "twisting_vines":
            case "twisting_vines_plant":
            case "crimson_roots":
            case "warped_roots":
            case "nether_sprouts":
            case "crimson_fungus":
            case "warped_fungus":
                return true;
            default:
                return false;
        }
    }

    /**
     * cave-nether-layers.md §2.1's bounded nearest-floor scan around {@code pivotY}:
     * unbounded downward when the pivot itself sits in open space, or capped {@link
     * #UPWARD_SCAN_CAP} blocks upward when the pivot starts inside solid/lava material.
     * Shared by every layer that isn't a top-down surface scan (CAVE_AUTO/CAVE_SLICE,
     * NETHER_CURRENT/NETHER_SLICE, NETHER_CEILING) - only the pivot Y and whether the
     * nether ambient-light floor applies (§5.2, via {@link #isNetherLayer}) differ.
     *
     * <p>Unlike the surface scan, {@link ChunkSnapshot#surfaceY} here stores the actual
     * solid/lava block's Y (not the spec's own "one above" return convention) to match
     * every other layer's "surfaceY = the ground block" contract, since {@link
     * cn.net.rms.confluxmap.core.tile.TileService}'s height/slope shading reads that
     * field generically regardless of layer.
     */
    private void sampleFloorColumn(
        final WorldChunk chunk,
        final ClientWorld world,
        final BlockPos.Mutable pos,
        final int baseX,
        final int baseZ,
        final int localX,
        final int localZ,
        final int pivotY,
        final int worldMinY,
        final int worldMaxY,
        final boolean netherAmbient,
        final boolean deferBlockLight,
        final int index,
        final short[] surfaceY,
        final byte[] fluidDepth,
        final int[] baseArgb,
        final int[] tintArgb,
        final int[] overlayArgb,
        final byte[] kind,
        final byte[] light
    ) {
        final int worldX = baseX + localX;
        final int worldZ = baseZ + localZ;
        final int clampedPivot = Clamp.clamp(pivotY, worldMinY, worldMaxY - 1);

        pos.set(worldX, clampedPivot, worldZ);
        final boolean pivotOpen = isOpenForFloorScan(collapse(chunk.getBlockState(pos)), world, pos);

        final int openY;
        if (pivotOpen) {
            int y = clampedPivot;
            boolean found = false;
            while (y > worldMinY) {
                y--;
                pos.setY(y);
                if (!isOpenForFloorScan(collapse(chunk.getBlockState(pos)), world, pos)) {
                    found = true;
                    break;
                }
            }
            openY = found ? y + 1 : worldMinY;
        } else {
            final int upperBound = Math.min(clampedPivot + UPWARD_SCAN_CAP, worldMaxY - 1);
            int y = clampedPivot;
            boolean found = false;
            while (y < upperBound) {
                y++;
                pos.setY(y);
                if (isOpenForFloorScan(collapse(chunk.getBlockState(pos)), world, pos)) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                // Solid rock throughout the window: render a darkened cross-section of the
                // block at the pivot instead of the spec's transparent sentinel - a mostly
                // blank map reads as broken, and the cross-section shows ores near the
                // pivot Y as colored specks (Xaero-style cave view, deliberate deviation).
                pos.set(worldX, clampedPivot, worldZ);
                final BlockState rockState = collapse(chunk.getBlockState(pos));
                final int rockBase = sampler.colorFor(rockState, world, pos);
                final int rockTint = tints.resolve(rockState, world, worldX, clampedPivot, worldZ);
                final int crossSection = Argb.scale(
                    Argb.multiply(rockBase, rockTint), CROSS_SECTION_DARKEN
                );
                surfaceY[index] = clampSurfaceY(clampedPivot);
                kind[index] = (byte) SurfaceKind.LAND.ordinal();
                baseArgb[index] = deferBlockLight
                    ? applyAmbientLight(crossSection, netherAmbient)
                    : crossSection;
                tintArgb[index] = 0xFFFFFFFF;
                overlayArgb[index] = Argb.TRANSPARENT;
                fluidDepth[index] = 0;
                light[index] = sampleBlockLightAbove(world, pos, worldX, clampedPivot, worldZ, worldMaxY);
                return;
            }
            openY = y;
        }

        final int solidY = openY - 1;
        if (solidY < worldMinY) {
            // Only reachable if the downward scan ran all the way to the world floor without
            // finding anything solid (an all-air column) - treat exactly like "no floor found".
            writeVoid(index, pivotY, surfaceY, kind, baseArgb, tintArgb, overlayArgb, fluidDepth, light);
            return;
        }

        pos.set(worldX, solidY, worldZ);
        final BlockState solidState = collapse(chunk.getBlockState(pos));
        final Block solidBlock = solidState.getBlock();

        final int solidBase = sampler.colorFor(solidState, world, pos);
        final int solidTint = tints.resolve(solidState, world, worldX, solidY, worldZ);
        // Floor layers normally bake visible light directly into baseArgb. NETHER_CEILING keeps
        // only the zero-light Nether ambient tint here and applies light[] during composition;
        // synchronized roof pixels use that same representation and calculation.
        final int litColor;
        if (deferBlockLight) {
            final int base;
            if (solidBlock == Blocks.BEDROCK) {
                final int pureBedrockBase = sampler.baseColorFor(solidState, world, pos);
                if (bedrockThicknessShading.getAsBoolean()) {
                    final int bedrockCount = countBedrockRoofThickness(chunk, localX, solidY, localZ, worldMinY);
                    final float thicknessMultiplier = ShadingPipeline.bedrockThicknessMultiplier(bedrockCount);
                    base = ShadingPipeline.applyBrightnessMultiplier(Argb.multiply(pureBedrockBase, solidTint), thicknessMultiplier);
                } else {
                    base = Argb.multiply(pureBedrockBase, solidTint);
                }
            } else {
                base = Argb.multiply(solidBase, solidTint);
            }
            litColor = applyAmbientLight(base, netherAmbient);
        } else {
            // Bedrock stays flat outside the ceiling: synced summaries classify all bedrock
            // alike, so a noised local floor would diverge from the flat authoritative palette.
            final int base = solidBlock == Blocks.BEDROCK
                ? Argb.multiply(sampler.baseColorFor(solidState, world, pos), solidTint)
                : Argb.multiply(solidBase, solidTint);
            litColor = applyLight(base, pos, world, solidBlock, netherAmbient);
        }
        light[index] = sampleBlockLightAbove(
            world, pos, worldX, solidY, worldZ, worldMaxY
        );

        int overlayColor = Argb.TRANSPARENT;
        if (solidY + 1 < worldMaxY) {
            pos.set(worldX, solidY + 1, worldZ);
            final BlockState above = collapse(chunk.getBlockState(pos));
            if (isFloorOverlayCandidate(above)) {
                final int overlayBase = sampler.colorFor(above, world, pos);
                final int overlayTint = tints.resolve(above, world, worldX, solidY + 1, worldZ);
                overlayColor = deferBlockLight
                    ? applyAmbientLight(Argb.multiply(overlayBase, overlayTint), netherAmbient)
                    : applyLight(Argb.multiply(overlayBase, overlayTint), pos, world, above.getBlock(), netherAmbient);
            }
        }

        surfaceY[index] = clampSurfaceY(solidY);
        kind[index] = (byte) classifySurfaceKind(solidBlock).ordinal();
        baseArgb[index] = litColor;
        tintArgb[index] = 0xFFFFFFFF;
        overlayArgb[index] = overlayColor;
        fluidDepth[index] = 0;
    }

    /**
     * Counts bedrock blocks in the inclusive {@code [minY, solidY]} window downward from solidY.
     * solidY itself is already confirmed to be bedrock by the caller, so counting starts at one.
     * Discrete counting rather than run-abort keeps modified sandwich columns (air or netherrack
     * pockets between bedrock layers) honest.
     */
    static int countBedrockThickness(final java.util.function.IntPredicate bedrockAt, final int solidY, final int minY) {
        int count = 1;
        for (int y = solidY - 1; y >= minY; y--) {
            if (bedrockAt.test(y)) {
                count++;
            }
        }
        return count;
    }

    /**
     * Probes the {@code [solidY - 4, solidY]} thickness window through per-y section lookup. A
     * single-section lookup indexed with {@code y & 15} would wrap to the top of the wrong
     * section once the window crosses a section boundary, which datapack ceiling dimensions can
     * place within reach even though vanilla Nether geometry never does.
     */
    static int countBedrockRoofThickness(
        final WorldChunk chunk,
        final int localX,
        final int solidY,
        final int localZ,
        final int worldMinY
    ) {
        final ChunkSection[] sections = chunk.getSectionArray();
        return countBedrockThickness(
            y -> bedrockAt(sections, chunk.getSectionIndex(y), localX, y, localZ, worldMinY),
            solidY,
            Math.max(worldMinY, solidY - 4)
        );
    }

    private static boolean bedrockAt(
        final ChunkSection[] sections,
        final int sectionIndex,
        final int localX,
        final int y,
        final int localZ,
        final int worldMinY
    ) {
        if (sectionIndex < 0 || sectionIndex >= sections.length) {
            return false;
        }
        final ChunkSection section = sections[sectionIndex];
        //#if MC>=11800
        //$$ if (section.isEmpty()) {
        //#else
        if (ChunkSection.isEmpty(section)) {
        //#endif
            return false;
        }
        return section.getBlockState(localX, (y - worldMinY) & 15, localZ).isOf(Blocks.BEDROCK);
    }

    /** §2.1's pivot-scan open test: non-opaque (§1's opacity test) and not lava. */
    static boolean isOpenForFloorScan(final BlockState state, final ClientWorld world, final BlockPos pos) {
        return !isOpaque(state, world, pos) && state.getBlock() != Blocks.LAVA;
    }

    /**
     * §2.1's overhang/foliage overlay eligibility: snow, or anything that isn't air/lava/water,
     * then filtered by the shared {@link OverlayVisibility} policy for floor-scan layers -
     * bulk foliage and vegetation never render here, so cave floors stay clean material colour
     * instead of speckled with plant dots.
     */
    static boolean isFloorOverlayCandidate(final BlockState state) {
        if (state.getBlock() instanceof SnowBlock) {
            return true;
        }
        return !state.isAir() && state.getBlock() != Blocks.LAVA && state.getBlock() != Blocks.WATER
            && OverlayVisibility.overlayVisible(categorizeOverlay(state), true, false);
    }

    /** Thin snow and carpets remain the visible top even when MOTION_BLOCKING ignores them. */
    private static boolean isPromotedSurfaceCover(final BlockState state) {
        final Block block = state.getBlock();
        return block instanceof SnowBlock || block instanceof CarpetBlock;
    }

    /**
     * The glass family the heightmap counts as the surface but the opacity scan descends
     * through - the same blocks the companion's {@code ChunkColumnSummarizer} treats as
     * light-permeable covers. Tinted glass blocks light and stays the surface via opacity.
     */
    private static boolean isLightPermeableCover(final BlockState state) {
        if (state == null) {
            return false;
        }
        final Block block = state.getBlock();
        if (block == Blocks.TINTED_GLASS) {
            return false;
        }
        return block instanceof TransparentBlock || block instanceof PaneBlock;
    }

    /** §2/§6 unified block-type classification, shared by the surface scan and the floor scan. */
    static SurfaceKind classifySurfaceKind(final Block surfaceBlock) {
        if (surfaceBlock == Blocks.LAVA) {
            return SurfaceKind.LAVA;
        } else if (surfaceBlock == Blocks.WATER) {
            return SurfaceKind.WATER;
        } else if (surfaceBlock == Blocks.ICE) {
            return SurfaceKind.ICE;
        } else if (surfaceBlock instanceof SnowBlock) {
            return SurfaceKind.SNOW;
        } else if (surfaceBlock instanceof LeavesBlock) {
            return SurfaceKind.FOLIAGE;
        } else if (surfaceBlock == Blocks.SAND || surfaceBlock == Blocks.RED_SAND) {
            return SurfaceKind.SAND;
        } else {
            return SurfaceKind.LAND;
        }
    }

    /**
     * cave-nether-layers.md §5.1/§5.2: darken/tint {@code argb} by the block+sky light at
     * {@code pos}, with lava/magma's block-light forced to 14 (§3's lava-glow override) and
     * the dimension ambient/readability floor retained when both channels are zero. A column
     * where the floor scan found nothing is handled separately by {@link #writeVoid}; sampled
     * terrain must never become indistinguishable from an unknown column merely because it is
     * unlit. See {@link LightTint} for the (simplified) block-light/sky-light -> color curve.
     */
    private static int applyLight(
        final int argb,
        final BlockPos pos,
        final ClientWorld world,
        final Block block,
        final boolean netherAmbient
    ) {
        //#if MC>=260100
        //$$ final int skyLevel = world.getBrightness(LightLayer.SKY, pos);
        //$$ final int blockLevel = block == Blocks.LAVA || block == Blocks.MAGMA_BLOCK
        //$$     ? 14
        //$$     : world.getBrightness(LightLayer.BLOCK, pos);
        //#else
        final int skyLevel = world.getLightLevel(LightType.SKY, pos);
        final int blockLevel = block == Blocks.LAVA || block == Blocks.MAGMA_BLOCK
            ? 14
            : world.getLightLevel(LightType.BLOCK, pos);
        //#endif
        return Argb.multiply(argb, LightTint.multiplier(blockLevel, skyLevel, netherAmbient));
    }

    private static int applyAmbientLight(final int argb, final boolean netherAmbient) {
        return Argb.multiply(argb, LightTint.multiplier(0, 0, netherAmbient));
    }

    /** Whether {@code type} is one of the Nether's floor-scan layers, for §5.2's ambient-light floor. */
    private static boolean isNetherLayer(final MapLayer.Type type) {
        return type == MapLayer.Type.NETHER_CURRENT || type == MapLayer.Type.NETHER_CEILING || type == MapLayer.Type.NETHER_SLICE;
    }

    /**
     * {@link ChunkSnapshot#light}: block-light (0-15) at the air block directly above {@code y}
     * (clamped to stay under the world's build limit), the same position whose color was just
     * sampled. Mutates {@code pos}; callers must not rely on its value afterward.
     */
    private static byte sampleBlockLightAbove(
        final ClientWorld world,
        final BlockPos.Mutable pos,
        final int worldX,
        final int y,
        final int worldZ,
        final int topY
    ) {
        pos.set(worldX, Math.min(y + 1, topY - 1), worldZ);
        //#if MC>=260100
        //$$ return (byte) Clamp.clamp(world.getBrightness(LightLayer.BLOCK, pos), 0, 15);
        //#else
        return (byte) Clamp.clamp(world.getLightLevel(LightType.BLOCK, pos), 0, 15);
        //#endif
    }

    /**
     * Floor-scan "no floor found" fallback: keeps the pivot-relative placeholder Y so the
     * cave/nether layers stay pivot-anchored (see {@link #sampleFloorColumn}). Top-down
     * surface scans must use {@link #writeVoidColumn} instead - their columns are known-empty.
     */
    private static void writeVoid(
        final int index,
        final int pivotY,
        final short[] surfaceY,
        final byte[] kind,
        final int[] baseArgb,
        final int[] tintArgb,
        final int[] overlayArgb,
        final byte[] fluidDepth,
        final byte[] light
    ) {
        surfaceY[index] = clampSurfaceY(pivotY + 1);
        writeVoidColumn(index, surfaceY, kind, baseArgb, tintArgb, overlayArgb, fluidDepth, light);
    }

    /**
     * §1 void fallback for the top-down scan: the column is authoritatively empty, so it
     * stores {@link ChunkSnapshot#NO_SURFACE} instead of a fabricated player-relative Y.
     * Lookups then read the column as "known, no surface" - position menus report no
     * height rather than a fake one, and relief shading treats it as an absent neighbor
     * instead of a fake cliff next to real terrain.
     */
    private static void writeVoidColumn(
        final int index,
        final short[] surfaceY,
        final byte[] kind,
        final int[] baseArgb,
        final int[] tintArgb,
        final int[] overlayArgb,
        final byte[] fluidDepth,
        final byte[] light
    ) {
        surfaceY[index] = ChunkSnapshot.NO_SURFACE;
        kind[index] = (byte) SurfaceKind.VOID.ordinal();
        baseArgb[index] = Argb.TRANSPARENT;
        tintArgb[index] = 0xFFFFFFFF;
        overlayArgb[index] = Argb.TRANSPARENT;
        fluidDepth[index] = 0;
        light[index] = 0;
    }

    private static short clampSurfaceY(final int v) {
        if (v >= Short.MAX_VALUE) {
            return Short.MAX_VALUE;
        }
        if (v <= ChunkSnapshot.NO_SURFACE) {
            return ChunkSnapshot.NO_SURFACE + 1;
        }
        return (short) v;
    }

    /** §1 opacity test: light-dampening > 0, else a full-square occlusion shape on the top or bottom face. */
    private static boolean isOpaque(final BlockState state, final ClientWorld world, final BlockPos pos) {
        //#if MC>=260100
        //$$ if (state.getLightDampening() > 0) {
        //#elseif MC>=12103
        //$$ if (state.getOpacity() > 0) {
        //#else
        if (state.getOpacity(world, pos) > 0) {
        //#endif
            return true;
        }
        if (!state.isOpaque()) {
            return false;
        }
        return state.isSideSolidFullSquare(world, pos, Direction.DOWN)
            || state.isSideSolidFullSquare(world, pos, Direction.UP);
    }

    /** §1 seafloor-scan continuation: dampening < 5 and not leaves. */
    private static boolean seafloorContinues(final BlockState state, final ClientWorld world, final BlockPos pos) {
        //#if MC>=260100
        //$$ return state.getLightDampening() < 5 && !(state.getBlock() instanceof LeavesBlock);
        //#elseif MC>=12103
        //$$ return state.getOpacity() < 5 && !(state.getBlock() instanceof LeavesBlock);
        //#else
        return state.getOpacity(world, pos) < 5 && !(state.getBlock() instanceof LeavesBlock);
        //#endif
    }

    /** §1 seafloor-scan capture eligibility: not water/ice/air/bubble-column, and counts on the motion-blocking heightmap. */
    static boolean isSeafloorCapturable(final BlockState state) {
        final Block block = state.getBlock();
        if (state.isAir() || block == Blocks.WATER || block == Blocks.ICE || block == Blocks.BUBBLE_COLUMN) {
            return false;
        }
        return Heightmap.Type.MOTION_BLOCKING.getBlockPredicate().test(state);
    }

    /**
     * §1 waterlogged/submerged-greenery collapse. Kelp and seagrass are deliberately normalized
     * to their water fluid so dense underwater vegetation does not become green map noise; coral
     * and other submerged decoration stay eligible for the seafloor overlay scan.
     */
    static BlockState collapse(final BlockState state) {
        final boolean submergedGreenery = state.isOf(Blocks.KELP) || state.isOf(Blocks.KELP_PLANT)
            || state.isOf(Blocks.SEAGRASS) || state.isOf(Blocks.TALL_SEAGRASS);
        final boolean waterlogged = state.contains(Properties.WATERLOGGED)
            && state.get(Properties.WATERLOGGED);
        if (!submergedGreenery && !waterlogged) {
            return state;
        }
        final FluidState fluid = state.getFluidState();
        return fluid.isEmpty() ? state : fluid.getBlockState();
    }
}
