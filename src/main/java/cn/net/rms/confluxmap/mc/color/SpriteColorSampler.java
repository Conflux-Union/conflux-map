package cn.net.rms.confluxmap.mc.color;

import cn.net.rms.confluxmap.compat.Ids;
import cn.net.rms.confluxmap.compat.NativeImages;
import cn.net.rms.confluxmap.core.color.MaterialDetailProfile;
import cn.net.rms.confluxmap.core.model.BlockTextureRegistry;
import cn.net.rms.confluxmap.core.util.Argb;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
//#if MC<11900
import java.util.Random;
//#endif
import net.minecraft.block.AbstractSignBlock;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.CobwebBlock;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.LadderBlock;
import net.minecraft.block.RedstoneWireBlock;
import net.minecraft.block.SnowBlock;
import net.minecraft.block.VineBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.model.BakedModel;
import net.minecraft.client.render.model.BakedQuad;
//#if MC>=260100
//$$ import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
//#elseif MC>=12105
//$$ import net.minecraft.client.render.model.BlockModelPart;
//#endif
import net.minecraft.client.texture.MissingSprite;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.Sprite;
import net.minecraft.client.texture.SpriteAtlasTexture;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
//#if MC>=11900
//$$ import net.minecraft.util.math.random.Random;
//#endif
import net.minecraft.world.BlockView;

/**
 * Per-BlockState cached base color and 4x4 luminance profile, per
 * surface-color-sampling.md §2/§7. Colors come from sampling the live stitched
 * block-texture atlas (via each sprite's own un-stitched frame-0 source image) -
 * never from Minecraft's built-in map-item palette.
 *
 * <p>Main-thread only (touches {@link BakedModel}s); the returned colors are
 * plain ints safe to hand to worker threads afterward.
 */
public final class SpriteColorSampler {
    /** §2: the alpha floor - both a "skip this pixel" threshold while averaging and a final clamp. */
    private static final int ALPHA_FLOOR = 27;
    private static final int UNRESOLVED_ARGB = Argb.pack(ALPHA_FLOOR, 0, 0, 0);
    private static final Identifier WATER_STILL = Ids.of("block/water_still");
    private static final Identifier LAVA_STILL = Ids.of("block/lava_still");

    private final MinecraftClient client;
    //#if MC>=11900
    //$$ private final Random modelRandom = Random.create(42L);
    //$$ private final Random xaeroModelRandom = Random.create(0L);
    //#else
    private final Random modelRandom = new Random(42L);
    private final Random xaeroModelRandom = new Random(0L);
    //#endif
    private SampledMaterial[] cache = new SampledMaterial[4096];
    private TopSideSample[] topSideCache = new TopSideSample[4096];
    private int[] xaeroCache = new int[4096];
    private boolean[] xaeroCached = new boolean[4096];
    private final java.util.concurrent.atomic.AtomicLong resourcePackGeneration =
        new java.util.concurrent.atomic.AtomicLong(1L);

    public SpriteColorSampler(final MinecraftClient client) {
        this.client = client;
    }

    /** Monotonic generation incremented on every resource-pack reload (Section 2.2). */
    public long resourcePackGeneration() {
        return resourcePackGeneration.get();
    }

    /** Resource-reload listener hook: the atlas is being restitched, every cached color is stale. */
    public void clearCache() {
        cache = new SampledMaterial[4096];
        topSideCache = new TopSideSample[4096];
        xaeroCache = new int[4096];
        xaeroCached = new boolean[4096];
        resourcePackGeneration.incrementAndGet();
        BlockTextureRegistry.notifyResourcePackReload();
    }

    /**
     * Resolves pre-tinted {@code (topArgb, sideArgb)} for 2.5D {@code ChunkShell} extraction.
     * Separates untinted side quads from tinted side quads (e.g. grass block dirt side vs
     * tinted grass fringe) so dirt never turns biome-green.
     */
    public long resolveTopSide(
        final BlockState state,
        final BlockView world,
        final BlockPos pos,
        final int biomeTint
    ) {
        return applyTopSideTint(resolveTopSideSample(state, world, pos), biomeTint);
    }

    /** Main-thread only: resolves and caches the untinted top/side sprite breakdown for {@code state}. */
    public TopSideSample resolveTopSideSample(
        final BlockState state,
        final BlockView world,
        final BlockPos pos
    ) {
        final int id = Block.getRawIdFromState(state);
        TopSideSample sample = (id >= 0 && id < topSideCache.length) ? topSideCache[id] : null;
        if (sample == null) {
            sample = computeTopSide(state, world, pos);
            if (id >= 0) {
                if (id >= topSideCache.length) {
                    topSideCache = Arrays.copyOf(topSideCache, Math.max(id + 1, topSideCache.length * 2));
                }
                topSideCache[id] = sample;
            }
        }
        return sample;
    }

    /** Thread-safe: applies {@code biomeTint} to a cached {@link TopSideSample}, packing {@code (top << 32) | side}. */
    public static long applyTopSideTint(final TopSideSample sample, final int biomeTint) {
        final int topBase = sample.topArgb();
        final int topArgb = sample.topTinted() ? Argb.multiply(topBase, biomeTint) : topBase;
        final int sideArgb;
        if (sample.hasSideUntinted() && sample.hasSideTinted()) {
            final int tintedOverlay = Argb.multiply(sample.sideTintedArgb(), biomeTint);
            final int subtleOverlay = (64 << 24) | (tintedOverlay & 0x00FFFFFF);
            sideArgb = Argb.blendOver(sample.sideUntintedArgb(), subtleOverlay);
        } else if (sample.hasSideTinted()) {
            sideArgb = Argb.multiply(sample.sideTintedArgb(), biomeTint);
        } else {
            sideArgb = sample.sideUntintedArgb();
        }
        return (((long) topArgb) << 32) | (sideArgb & 0xFFFFFFFFL);
    }

    /** The cached base color (tint not applied) for {@code state}, sampling and caching it if new. */
    public int colorFor(final BlockState state, final BlockView world, final BlockPos pos) {
        final int id = Block.getRawIdFromState(state);
        final SampledMaterial material = materialFor(state, world, pos, id);
        return material.detail().apply(material.argb(), pos.getX(), pos.getZ(), material.patternSalt());
    }

    /** Resource-derived base color before the stable world-position detail profile is applied. */
    public int baseColorFor(final BlockState state, final BlockView world, final BlockPos pos) {
        final int id = Block.getRawIdFromState(state);
        return materialFor(state, world, pos, id).argb();
    }

    /** Xaero's raw top-texture average, before biome tint and terrain lighting. */
    public int xaeroColorFor(final BlockState state, final BlockView world, final BlockPos pos) {
        final int id = Block.getRawIdFromState(state);
        if (id >= 0 && id < xaeroCached.length && xaeroCached[id]) {
            return xaeroCache[id];
        }
        final int color = computeXaeroColor(state, world, pos);
        if (id >= 0) {
            if (id >= xaeroCache.length) {
                final int size = Math.max(id + 1, xaeroCache.length * 2);
                xaeroCache = Arrays.copyOf(xaeroCache, size);
                xaeroCached = Arrays.copyOf(xaeroCached, size);
            }
            xaeroCache[id] = color;
            xaeroCached[id] = true;
        }
        return color;
    }

    private int computeXaeroColor(final BlockState state, final BlockView world, final BlockPos pos) {
        //#if MC>=260100
        //$$ // Xaero's pinned oracle is 1.21.11; newer unobfuscated versions retain the normal
        //$$ // raw average until an oracle artifact for that game line exists.
        //$$ return baseColorFor(state, world, pos);
        //#else
        final BakedModel model = client.getBlockRenderManager().getModel(state);
        if (model == null) {
            return fallbackToMapColor(state, world, pos).argb();
        }
        BakedQuad biggest = null;
        float biggestArea = 0f;
        //#if MC>=12105
        //$$ for (final BlockModelPart part : model.getParts(xaeroModelRandom)) {
        //$$     for (final BakedQuad quad : part.getQuads(Direction.UP)) {
        //$$         final float area = xaeroTopArea(quad);
        //$$         if (area > biggestArea) {
        //$$             biggest = quad;
        //$$             biggestArea = area;
        //$$         }
        //$$     }
        //$$ }
        //$$ for (final BlockModelPart part : model.getParts(xaeroModelRandom)) {
        //$$     for (final BakedQuad quad : part.getQuads(null)) {
        //#if MC>=12105
        //$$         if (quad.face() != Direction.UP) {
        //#else
        //$$         if (quad.getFace() != Direction.UP) {
        //#endif
        //$$             continue;
        //$$         }
        //$$         final float area = xaeroTopArea(quad);
        //$$         if (area > biggestArea) {
        //$$             biggest = quad;
        //$$             biggestArea = area;
        //$$         }
        //$$     }
        //$$ }
        //#else
        for (final BakedQuad quad : model.getQuads(state, Direction.UP, xaeroModelRandom)) {
            final float area = xaeroTopArea(quad);
            if (area > biggestArea) {
                biggest = quad;
                biggestArea = area;
            }
        }
        for (final BakedQuad quad : model.getQuads(state, null, xaeroModelRandom)) {
            if (quad.getFace() != Direction.UP) {
                continue;
            }
            final float area = xaeroTopArea(quad);
            if (area > biggestArea) {
                biggest = quad;
                biggestArea = area;
            }
        }
        //#endif
        //#if MC>=12111
        //$$ final Sprite sprite = biggest == null
        //$$     ? client.getBlockRenderManager().getModels().getModelParticleSprite(state)
        //$$     : biggest.sprite();
        //#elseif MC>=12105
        //$$ final Sprite sprite = biggest == null ? model.particleSprite() : biggest.sprite();
        //#else
        final Sprite sprite = biggest == null ? model.getParticleSprite() : biggest.getSprite();
        //#endif
        final Integer sampled = sampleOneSpriteXaero(sprite);
        return sampled == null ? fallbackToMapColor(state, world, pos).argb() : sampled;
        //#endif
    }

    private static float xaeroTopArea(final BakedQuad quad) {
        //#if MC>=12111 && MC<260100
        //$$ float minX = Float.POSITIVE_INFINITY;
        //$$ float maxX = Float.NEGATIVE_INFINITY;
        //$$ float minZ = Float.POSITIVE_INFINITY;
        //$$ float maxZ = Float.NEGATIVE_INFINITY;
        //$$ for (int vertex = 0; vertex < 4; vertex++) {
        //$$     final org.joml.Vector3fc position = quad.getPosition(vertex);
        //$$     minX = Math.min(minX, position.x());
        //$$     maxX = Math.max(maxX, position.x());
        //$$     minZ = Math.min(minZ, position.z());
        //$$     maxZ = Math.max(maxZ, position.z());
        //$$ }
        //$$ return (maxX - minX) * (maxZ - minZ);
        //#else
        return 1f;
        //#endif
    }

    private Integer sampleOneSpriteXaero(final Sprite sprite) {
        if (sprite == null || isMissing(sprite)) {
            return null;
        }
        //#if MC>=11900
        //$$ final NativeImage[] images = sprite.getContents().mipmapLevelsImages;
        //#else
        final NativeImage[] images = sprite.images;
        //#endif
        if (images == null || images.length == 0 || images[0] == null) {
            return null;
        }
        final NativeImage image = images[0];
        //#if MC>=11900
        //$$ final int size = Math.min(
        //$$     Math.min(sprite.getContents().getWidth(), image.getWidth()),
        //$$     Math.min(sprite.getContents().getHeight(), image.getHeight())
        //$$ );
        //#else
        final int size = Math.min(
            Math.min(sprite.getWidth(), image.getWidth()),
            Math.min(sprite.getHeight(), image.getHeight())
        );
        //#endif
        if (size <= 0) {
            return null;
        }
        final int stride = Math.max(1, Math.min(4, size / 8));
        long alpha = 0;
        long red = 0;
        long green = 0;
        long blue = 0;
        int count = 0;
        final int parts = size / stride;
        for (int partY = 0; partY < parts; partY++) {
            for (int partX = 0; partX < parts; partX++) {
                final int x = partX * stride;
                final int y = partY * stride;
                final int argb = NativeImages.getArgb(image, x, y);
                final int a = Argb.alpha(argb);
                if (argb == 0 || a <= 10) {
                    continue;
                }
                alpha += a;
                red += Argb.red(argb);
                green += Argb.green(argb);
                blue += Argb.blue(argb);
                count++;
            }
        }
        if (count == 0) {
            return null;
        }
        final int averageRed = (int) (red / count);
        final int averageGreen = (int) (green / count);
        final int averageBlue = (int) (blue / count);
        if (averageRed == 0 && averageGreen == 0 && averageBlue == 0) {
            return null;
        }
        return Argb.pack((int) (alpha / count), averageRed, averageGreen, averageBlue);
    }

    /** Resource-derived luminance profile for prediction's representative material palette. */
    public MaterialDetailProfile detailProfileFor(final BlockState state, final BlockView world, final BlockPos pos) {
        final int id = Block.getRawIdFromState(state);
        return materialFor(state, world, pos, id).detail();
    }

    private SampledMaterial materialFor(
        final BlockState state,
        final BlockView world,
        final BlockPos pos,
        final int id
    ) {
        if (id >= 0 && id < cache.length && cache[id] != null) {
            return cache[id];
        }
        final SampledMaterial material = compute(state, world, pos);
        store(id, material);
        return material;
    }

    private void store(final int id, final SampledMaterial material) {
        if (id < 0) {
            return;
        }
        if (id >= cache.length) {
            final SampledMaterial[] grown = new SampledMaterial[Math.max(id + 1, cache.length * 2)];
            System.arraycopy(cache, 0, grown, 0, cache.length);
            cache = grown;
        }
        cache[id] = material;
    }

    private SampledMaterial compute(final BlockState state, final BlockView world, final BlockPos pos) {
        final Block block = state.getBlock();
        if (block instanceof RedstoneWireBlock) {
            // §2: baked in unconditionally via the power-level color function, no texture sampling at all.
            final int level = state.get(RedstoneWireBlock.POWER);
            return new SampledMaterial(
                0xFF000000 | (RedstoneWireBlock.getWireColor(level) & 0xFFFFFF),
                MaterialDetailProfile.flat(),
                state.toString().hashCode()
            );
        }
        final RawMaterial sampled = sampleModel(state, world, pos);
        int color = sampled.argb();
        if (block instanceof CobwebBlock) {
            color = withAlpha(color, 255);
        } else if (block instanceof AbstractSignBlock) {
            color = withAlpha(color, 31);
        } else if (block instanceof DoorBlock) {
            color = withAlpha(color, 47);
        } else if (block instanceof LadderBlock || block instanceof VineBlock) {
            color = withAlpha(color, 15);
        }
        final double maxDetail = !state.getFluidState().isEmpty()
            || block == Blocks.ICE || block instanceof SnowBlock
            ? 0.04
            : 0.08;
        return new SampledMaterial(
            color,
            MaterialDetailProfile.fromLuminance(sampled.cellLuminance(), maxDetail),
            state.toString().hashCode()
        );
    }

    private RawMaterial sampleModel(final BlockState state, final BlockView world, final BlockPos pos) {
        //#if MC>=260100
        //$$ // 26.1 moved block-state models off the render dispatcher onto the model manager.
        //$$ final BlockStateModel model = client.getModelManager().getBlockStateModelSet().get(state);
        //#else
        final BakedModel model = client.getBlockRenderManager().getModel(state);
        //#endif
        if (model == null) {
            // §2 tier 1 (model sprite average) is unavailable for this state - fall straight
            // through to tier 3 (MapColor) rather than crash. Seen for some states very early
            // after a world join, before every block's model is baked.
            return fallbackToMapColor(state, world, pos);
        }
        final List<Sprite> faceSprites = new ArrayList<>();
        //#if MC>=260100
        //$$ // 26.1 turned the part list into an out-parameter and moved a quad's sprite behind
        //$$ // its material record.
        //$$ final List<BlockStateModelPart> parts = new ArrayList<>();
        //$$ model.collectParts(modelRandom, parts);
        //$$ for (final BlockStateModelPart part : parts) {
        //$$     for (final BakedQuad quad : part.getQuads(Direction.UP)) {
        //$$         faceSprites.add(quad.materialInfo().sprite());
        //$$     }
        //$$     for (final BakedQuad quad : part.getQuads(null)) {
        //$$         faceSprites.add(quad.materialInfo().sprite());
        //$$     }
        //$$ }
        //#elseif MC>=12105
        //$$ for (final BlockModelPart part : model.getParts(modelRandom)) {
        //$$     for (final BakedQuad quad : part.getQuads(Direction.UP)) {
        //$$         faceSprites.add(quad.sprite());
        //$$     }
        //$$     for (final BakedQuad quad : part.getQuads(null)) {
        //$$         faceSprites.add(quad.sprite());
        //$$     }
        //$$ }
        //#else
        for (final BakedQuad quad : model.getQuads(state, Direction.UP, modelRandom)) {
            faceSprites.add(quad.getSprite());
        }
        for (final BakedQuad quad : model.getQuads(state, null, modelRandom)) {
            faceSprites.add(quad.getSprite());
        }
        //#endif
        final RawMaterial primary = averageSprites(faceSprites);
        if (primary != null) {
            return primary.withArgb(clampAlphaFloor(primary.argb()));
        }

        //#if MC>=260100
        //$$ final TextureAtlasSprite particle = model.particleMaterial().sprite();
        //#elseif MC>=12105
        //$$ final Sprite particle = model.particleSprite();
        //#else
        final Sprite particle = model.getParticleSprite();
        //#endif
        final boolean isFluid = !state.getFluidState().isEmpty();
        if (particle == null || isMissing(particle)) {
            if (isFluid) {
                final Sprite fluidSprite = fluidSprite(state);
                final RawMaterial sampled = fluidSprite == null ? null : sampleOneSprite(fluidSprite);
                if (sampled != null) {
                    return sampled.withArgb(clampAlphaFloor(sampled.argb()));
                }
            }
            return fallbackToMapColor(state, world, pos);
        }
        final RawMaterial sampled = sampleOneSprite(particle);
        return sampled != null
            ? sampled.withArgb(clampAlphaFloor(sampled.argb()))
            : fallbackToMapColor(state, world, pos);
    }

    private RawMaterial fallbackToMapColor(final BlockState state, final BlockView world, final BlockPos pos) {
        try {
            final int rgb = state.getMapColor(world, pos).color;
            if (rgb != 0) {
                return RawMaterial.flat(0xFF000000 | (rgb & 0xFFFFFF));
            }
        } catch (final RuntimeException ignored) {
            // Some blocks' getMapColor implementations touch world state we don't have here; fall through.
        }
        return RawMaterial.flat(UNRESOLVED_ARGB);
    }

    private Sprite fluidSprite(final BlockState state) {
        final Identifier id = state.isOf(Blocks.LAVA) ? LAVA_STILL : WATER_STILL;
        //#if MC>=260100
        //$$ final TextureAtlas atlas = client.getAtlasManager().getAtlasOrThrow(
        //$$     TextureAtlas.LOCATION_BLOCKS
        //$$ );
        //#elseif MC>=12109
        //$$ final SpriteAtlasTexture atlas = client.getAtlasManager().getAtlasTexture(
        //$$     SpriteAtlasTexture.BLOCK_ATLAS_TEXTURE
        //$$ );
        //#else
        final SpriteAtlasTexture atlas = client.getBakedModelManager().getAtlas(SpriteAtlasTexture.BLOCK_ATLAS_TEXTURE);
        //#endif
        return atlas.getSprite(id);
    }

    private static boolean isMissing(final Sprite sprite) {
        //#if MC>=11900
        //$$ return sprite.getContents().getId().equals(MissingSprite.getMissingSpriteId());
        //#else
        return sprite.getId().equals(MissingSprite.getMissingSpriteId());
        //#endif
    }

    /** Equal-weighted average across every quad's resolved sprite color; null if none were usable. */
    private RawMaterial averageSprites(final List<Sprite> sprites) {
        if (sprites.isEmpty()) {
            return null;
        }
        // Fast path when all quads share the exact same Sprite instance (common on 4 cube side faces)
        final Sprite first = sprites.get(0);
        boolean allSame = true;
        for (int i = 1; i < sprites.size(); i++) {
            if (sprites.get(i) != first) {
                allSame = false;
                break;
            }
        }
        if (allSame) {
            return sampleOneSprite(first);
        }
        long sumA = 0;
        long sumR = 0;
        long sumG = 0;
        long sumB = 0;
        final long[] cellLuminance = new long[MaterialDetailProfile.CELLS];
        int count = 0;
        boolean anyCutout = false;
        for (final Sprite sprite : sprites) {
            final RawMaterial sample = sampleOneSprite(sprite);
            if (sample == null) {
                continue;
            }
            if (sample.cutoutAlpha()) {
                anyCutout = true;
            }
            final int c = sample.argb();
            sumA += Argb.alpha(c);
            sumR += Argb.red(c);
            sumG += Argb.green(c);
            sumB += Argb.blue(c);
            for (int i = 0; i < cellLuminance.length; i++) {
                cellLuminance[i] += sample.cellLuminance()[i];
            }
            count++;
        }
        if (count == 0) {
            return null;
        }
        final int[] cells = new int[MaterialDetailProfile.CELLS];
        for (int i = 0; i < cells.length; i++) {
            cells[i] = (int) (cellLuminance[i] / count);
        }
        return new RawMaterial(
            Argb.pack((int) (sumA / count), (int) (sumR / count), (int) (sumG / count), (int) (sumB / count)),
            cells,
            anyCutout
        );
    }

    /**
     * Box-filter/downsample one sprite's frame-0 pixels to a single alpha-weighted average
     * color. Pixels below {@link #ALPHA_FLOOR} are skipped so mostly-transparent decorative
     * textures (leaves, vines) average toward their visible color rather than toward black.
     * Null if the sprite is unresolvable or has no usable pixels at all.
     */
    private RawMaterial sampleOneSprite(final Sprite sprite) {
        if (sprite == null || isMissing(sprite)) {
            return null;
        }
        //#if MC>=11900
        //$$ final NativeImage[] images = sprite.getContents().mipmapLevelsImages;
        //#else
        final NativeImage[] images = sprite.images;
        //#endif
        if (images == null || images.length == 0 || images[0] == null) {
            return null;
        }
        final NativeImage image = images[0];
        //#if MC>=11900
        //$$ final int w = Math.min(sprite.getContents().getWidth(), image.getWidth());
        //$$ final int h = Math.min(sprite.getContents().getHeight(), image.getHeight());
        //#else
        final int w = Math.min(sprite.getWidth(), image.getWidth());
        final int h = Math.min(sprite.getHeight(), image.getHeight());
        //#endif
        if (w <= 0 || h <= 0) {
            return null;
        }
        long sumA = 0;
        long sumR = 0;
        long sumG = 0;
        long sumB = 0;
        final long[] cellWeightedLuminance = new long[MaterialDetailProfile.CELLS];
        final long[] cellAlpha = new long[MaterialDetailProfile.CELLS];
        int count = 0;
        int transparentPixels = 0;
        int opaquePixels = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                final int argb = NativeImages.getArgb(image, x, y);
                final int a = Argb.alpha(argb);
                if (a < ALPHA_FLOOR) {
                    transparentPixels++;
                    continue;
                }
                if (a >= 250) {
                    opaquePixels++;
                }
                sumA += a;
                sumR += (long) Argb.red(argb) * a;
                sumG += (long) Argb.green(argb) * a;
                sumB += (long) Argb.blue(argb) * a;
                final int cellX = Math.min(3, x * 4 / w);
                final int cellY = Math.min(3, y * 4 / h);
                final int cell = cellY * 4 + cellX;
                cellWeightedLuminance[cell] += (long) luminance(argb) * a;
                cellAlpha[cell] += a;
                count++;
            }
        }
        if (count == 0 || sumA == 0) {
            return null;
        }
        final int argb = Argb.pack(
            (int) (sumA / count), (int) (sumR / sumA), (int) (sumG / sumA), (int) (sumB / sumA)
        );
        final int fallbackLuminance = luminance(argb);
        final int[] cells = new int[MaterialDetailProfile.CELLS];
        for (int i = 0; i < cells.length; i++) {
            cells[i] = cellAlpha[i] == 0
                ? fallbackLuminance
                : (int) (cellWeightedLuminance[i] / cellAlpha[i]);
        }
        return new RawMaterial(argb, cells, transparentPixels > 0 && opaquePixels > 0);
    }

    private static int luminance(final int argb) {
        return (54 * Argb.red(argb) + 183 * Argb.green(argb) + 19 * Argb.blue(argb)) >> 8;
    }

    private static int clampAlphaFloor(final int argb) {
        return Argb.alpha(argb) < ALPHA_FLOOR ? withAlpha(argb, ALPHA_FLOOR) : argb;
    }

    private static int withAlpha(final int argb, final int alpha) {
        return (argb & 0x00FFFFFF) | (alpha & 0xFF) << 24;
    }

    private static final Direction[] HORIZONTAL_DIRECTIONS = {
        Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST
    };

    private TopSideSample computeTopSide(final BlockState state, final BlockView world, final BlockPos pos) {
        final boolean isFluid = state.isOf(Blocks.WATER) || state.isOf(Blocks.LAVA);
        if (isFluid) {
            final int fallbackTop = baseColorFor(state, world, pos);
            return new TopSideSample(fallbackTop, true, fallbackTop, true, fallbackTop, false);
        }
        //#if MC>=260100
        //$$ final BlockStateModel model = client.getModelManager().getBlockStateModelSet().get(state);
        //#else
        final BakedModel model = client.getBlockRenderManager().getModel(state);
        //#endif
        if (model == null) {
            final int fallbackTop = baseColorFor(state, world, pos);
            return new TopSideSample(fallbackTop, true, fallbackTop, false, fallbackTop, true);
        }
        final List<Sprite> topSprites = new ArrayList<>(4);
        final List<Sprite> sideUntinted = new ArrayList<>(4);
        final List<Sprite> sideTinted = new ArrayList<>(4);
        boolean topTinted = false;
        final Direction[] horizontal = HORIZONTAL_DIRECTIONS;

        //#if MC>=260100
        //$$ final List<BlockStateModelPart> parts = new ArrayList<>();
        //$$ model.collectParts(modelRandom, parts);
        //$$ for (final BlockStateModelPart part : parts) {
        //$$     for (final BakedQuad quad : part.getQuads(Direction.UP)) {
        //$$         topSprites.add(quad.materialInfo().sprite());
        //$$         if (quad.materialInfo().tintIndex() >= 0) topTinted = true;
        //$$     }
        //$$     for (final Direction dir : horizontal) {
        //$$         for (final BakedQuad quad : part.getQuads(dir)) {
        //$$             if (quad.materialInfo().tintIndex() >= 0) {
        //$$                 sideTinted.add(quad.materialInfo().sprite());
        //$$             } else {
        //$$                 sideUntinted.add(quad.materialInfo().sprite());
        //$$             }
        //$$         }
        //$$     }
        //$$     for (final BakedQuad quad : part.getQuads(null)) {
        //$$         final Direction face = quad.direction();
        //$$         final boolean tinted = quad.materialInfo().tintIndex() >= 0;
        //$$         if (face == Direction.UP) {
        //$$             topSprites.add(quad.materialInfo().sprite());
        //$$             if (tinted) topTinted = true;
        //$$         } else if (face != Direction.DOWN) {
        //$$             if (tinted) sideTinted.add(quad.materialInfo().sprite());
        //$$             else sideUntinted.add(quad.materialInfo().sprite());
        //$$         }
        //$$     }
        //$$ }
        //#elseif MC>=12105
        //$$ for (final BlockModelPart part : model.getParts(modelRandom)) {
        //$$     for (final BakedQuad quad : part.getQuads(Direction.UP)) {
        //$$         topSprites.add(quad.sprite());
        //$$         if (quad.hasTint()) topTinted = true;
        //$$     }
        //$$     for (final Direction dir : horizontal) {
        //$$         for (final BakedQuad quad : part.getQuads(dir)) {
        //$$             if (quad.hasTint()) sideTinted.add(quad.sprite());
        //$$             else sideUntinted.add(quad.sprite());
        //$$         }
        //$$     }
        //$$     for (final BakedQuad quad : part.getQuads(null)) {
        //$$         final Direction face = quad.face();
        //$$         if (face == Direction.UP) {
        //$$             topSprites.add(quad.sprite());
        //$$             if (quad.hasTint()) topTinted = true;
        //$$         } else if (face != Direction.DOWN) {
        //$$             if (quad.hasTint()) sideTinted.add(quad.sprite());
        //$$             else sideUntinted.add(quad.sprite());
        //$$         }
        //$$     }
        //$$ }
        //#else
        for (final BakedQuad quad : model.getQuads(state, Direction.UP, modelRandom)) {
            topSprites.add(quad.getSprite());
            if (quad.hasColor()) topTinted = true;
        }
        for (final Direction dir : horizontal) {
            for (final BakedQuad quad : model.getQuads(state, dir, modelRandom)) {
                if (quad.hasColor()) sideTinted.add(quad.getSprite());
                else sideUntinted.add(quad.getSprite());
            }
        }
        for (final BakedQuad quad : model.getQuads(state, null, modelRandom)) {
            final Direction face = quad.getFace();
            if (face == Direction.UP) {
                topSprites.add(quad.getSprite());
                if (quad.hasColor()) topTinted = true;
            } else if (face != Direction.DOWN) {
                if (quad.hasColor()) sideTinted.add(quad.getSprite());
                else sideUntinted.add(quad.getSprite());
            }
        }
        //#endif

        final RawMaterial topMat = averageSprites(topSprites);
        final int topArgb = topMat != null ? clampAlphaFloor(topMat.argb()) : baseColorFor(state, world, pos);
        final RawMaterial sideUntintedMat = averageSprites(sideUntinted);
        final RawMaterial sideTintedMat = averageSprites(sideTinted);

        final String topSpriteStr = firstValidSpriteId(topSprites);
        final String sideUntintedStr = firstValidSpriteId(sideUntinted);
        final String sideTintedStr = firstValidSpriteId(sideTinted);
        final String resolvedTopStr = topSpriteStr != null
            ? topSpriteStr
            : (sideUntintedStr != null ? sideUntintedStr : sideTintedStr);
        final int topTexId = BlockTextureRegistry.register(resolvedTopStr);
        final int topTexSlot = BlockTextureRegistry.packTexSlot(topTexId, 0);

        final boolean hasU = sideUntintedMat != null;
        final boolean hasT = sideTintedMat != null;
        final int sideTexSlot;
        if (hasU && hasT && sideUntintedStr != null && sideTintedStr != null && !sideUntintedStr.equals(sideTintedStr)) {
            final int baseId = BlockTextureRegistry.register(sideUntintedStr);
            final int overId = BlockTextureRegistry.register(sideTintedStr);
            if (baseId != BlockTextureRegistry.UNTEXTURED && overId != BlockTextureRegistry.UNTEXTURED) {
                sideTexSlot = BlockTextureRegistry.packTexSlot(baseId, overId);
            } else {
                // Fall back to untextured blended sideArgb if either half could not be registered,
                // avoiding applying green biome tint directly onto an untinted base dirt texture.
                sideTexSlot = BlockTextureRegistry.UNTEXTURED;
            }
        } else if (hasT && sideTintedStr != null) {
            sideTexSlot = BlockTextureRegistry.packTexSlot(
                BlockTextureRegistry.register(sideTintedStr), 0
            );
        } else if (hasU && sideUntintedStr != null) {
            sideTexSlot = BlockTextureRegistry.packTexSlot(
                BlockTextureRegistry.register(sideUntintedStr), 0
            );
        } else {
            sideTexSlot = topTexSlot;
        }

        // Only treat the block as cutout when its primary top or base side sprite has binary alpha
        // (ignoring overlay-only sideTinted sprites like grass_block_side_overlay when hasU is true).
        final boolean topCutout = topMat != null && topMat.cutoutAlpha();
        final boolean sideCutout = (hasU && sideUntintedMat.cutoutAlpha())
            || (!hasU && hasT && sideTintedMat.cutoutAlpha());
        final boolean cutoutAlpha = topCutout || sideCutout;

        if (!hasU && !hasT) {
            return new TopSideSample(
                topArgb, topTinted, topArgb, topTinted, topArgb, !topTinted,
                topTexSlot, sideTexSlot, cutoutAlpha
            );
        }
        return new TopSideSample(
            topArgb,
            topTinted || (topSprites.isEmpty() && hasT),
            hasT ? clampAlphaFloor(sideTintedMat.argb()) : topArgb,
            hasT,
            hasU ? clampAlphaFloor(sideUntintedMat.argb()) : topArgb,
            hasU,
            topTexSlot,
            sideTexSlot,
            cutoutAlpha
        );
    }

    private static String firstValidSpriteId(final List<Sprite> sprites) {
        for (int i = 0; i < sprites.size(); i++) {
            final Sprite s = sprites.get(i);
            if (s != null && !isMissing(s)) {
                //#if MC>=11900
                //$$ return s.getContents().getId().toString();
                //#else
                return s.getId().toString();
                //#endif
            }
        }
        return null;
    }

    public record TopSideSample(
        int topArgb,
        boolean topTinted,
        int sideTintedArgb,
        boolean hasSideTinted,
        int sideUntintedArgb,
        boolean hasSideUntinted,
        int topTexSlot,
        int sideTexSlot,
        boolean cutoutAlpha
    ) {
        public TopSideSample(
            final int topArgb,
            final boolean topTinted,
            final int sideTintedArgb,
            final boolean hasSideTinted,
            final int sideUntintedArgb,
            final boolean hasSideUntinted
        ) {
            this(topArgb, topTinted, sideTintedArgb, hasSideTinted, sideUntintedArgb, hasSideUntinted, 0, 0, false);
        }

        public TopSideSample(
            final int topArgb,
            final boolean topTinted,
            final int sideTintedArgb,
            final boolean hasSideTinted,
            final int sideUntintedArgb,
            final boolean hasSideUntinted,
            final int topTexSlot,
            final int sideTexSlot
        ) {
            this(topArgb, topTinted, sideTintedArgb, hasSideTinted, sideUntintedArgb, hasSideUntinted,
                topTexSlot, sideTexSlot, false);
        }
    }

    private record SampledMaterial(int argb, MaterialDetailProfile detail, int patternSalt) {
    }

    private record RawMaterial(int argb, int[] cellLuminance, boolean cutoutAlpha) {
        static RawMaterial flat(final int argb) {
            final int[] cells = new int[MaterialDetailProfile.CELLS];
            Arrays.fill(cells, luminance(argb));
            return new RawMaterial(argb, cells, false);
        }

        RawMaterial withArgb(final int replacement) {
            return new RawMaterial(replacement, cellLuminance, cutoutAlpha);
        }
    }
}
