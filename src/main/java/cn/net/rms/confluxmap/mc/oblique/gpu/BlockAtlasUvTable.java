package cn.net.rms.confluxmap.mc.oblique.gpu;

import cn.net.rms.confluxmap.compat.Ids;
import cn.net.rms.confluxmap.core.model.BlockTextureRegistry;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.texture.MissingSprite;
import net.minecraft.client.texture.Sprite;
import net.minecraft.client.texture.SpriteAtlasTexture;
import net.minecraft.util.Identifier;

/**
 * Maintains a compact 256x128 RGBA8 GPU lookup table mapping {@link BlockTextureRegistry} slot IDs
 * ({@code 1..16383}) to exact normalized UV rectangles {@code (u0, v0, du, dv)} inside Minecraft's
 * live stitched {@code blocks.png} texture atlas.
 *
 * <p>Each sprite occupies two adjacent RGBA8 texels (16-bit fixed-point per coordinate,
 * {@code 1/65535} precision — sub-texel accurate even on 8192x8192 resource-pack atlases) so it
 * uploads identically on OpenGL 3.3 and RenderPearl 26.2–26.4 without requiring float textures.
 */
public final class BlockAtlasUvTable {
    public static final int WIDTH = BlockTextureRegistry.UV_TABLE_WIDTH;   // 256
    public static final int HEIGHT = BlockTextureRegistry.UV_TABLE_HEIGHT; // 128
    public static final int RGBA_BYTES = WIDTH * HEIGHT * 4;

    private final ByteBuffer rgbaBuf = ByteBuffer
        .allocateDirect(RGBA_BYTES)
        .order(ByteOrder.LITTLE_ENDIAN);
    private final int[] argbPixels = new int[WIDTH * HEIGHT];

    private long lastRegistryRevision = -1L;
    private long lastReloadGeneration = -1L;
    private Object lastAtlasIdentity;
    private Object lastMissingSpriteIdentity;
    private boolean dirty = true;
    private boolean hasNonZeroEntries;
    private boolean availabilityChanged;

    /**
     * Resolves Minecraft's live stitched block texture atlas across all supported versions.
     * Returns {@code null} if the client or atlas is not yet initialized.
     */
    public static SpriteAtlasTexture liveBlockAtlas(final MinecraftClient client) {
        if (client == null) {
            return null;
        }
        try {
            //#if MC>=260100
            //$$ return client.getAtlasManager().getAtlasOrThrow(TextureAtlas.LOCATION_BLOCKS);
            //#elseif MC>=12109
            //$$ return client.getAtlasManager().getAtlasTexture(SpriteAtlasTexture.BLOCK_ATLAS_TEXTURE);
            //#else
            return client.getBakedModelManager().getAtlas(SpriteAtlasTexture.BLOCK_ATLAS_TEXTURE);
            //#endif
        } catch (final RuntimeException ignored) {
            return null;
        }
    }

    /**
     * Refreshes the CPU-side UV table if new sprites were registered in
     * {@link BlockTextureRegistry}, if a resource-pack reload occurred, or if the live atlas
     * restitched its sprites in-place. Also updates {@link BlockTextureRegistry} slot availability.
     * Returns {@code true} when the GPU lookup texture should be re-uploaded.
     */
    public boolean syncWithAtlas(final SpriteAtlasTexture atlas) {
        if (atlas == null) {
            return false;
        }
        final long regRev = BlockTextureRegistry.revision();
        final long reloadGen = BlockTextureRegistry.atlasReloadGeneration();
        final Sprite missingSprite = lookupMissingSprite(atlas);
        if (!dirty
            && regRev == lastRegistryRevision
            && reloadGen == lastReloadGeneration
            && atlas == lastAtlasIdentity
            && missingSprite == lastMissingSpriteIdentity) {
            return false;
        }
        clearArrays();
        final String[] sprites = BlockTextureRegistry.snapshotSprites();
        final int limit = Math.min(sprites.length, BlockTextureRegistry.MAX_SLOTS + 1);
        final boolean[] available = new boolean[limit];
        boolean anyWritten = false;
        for (int id = 1; id < limit; id++) {
            final String spriteStr = sprites[id];
            if (spriteStr == null || spriteStr.isEmpty()) {
                continue;
            }
            final Sprite sprite = lookupSprite(atlas, spriteStr);
            if (sprite == null || isMissing(sprite)) {
                continue;
            }
            //#if MC>=260100
            //$$ final float u0 = sprite.getU0();
            //$$ final float u1 = sprite.getU1();
            //$$ final float v0 = sprite.getV0();
            //$$ final float v1 = sprite.getV1();
            //#else
            final float u0 = sprite.getMinU();
            final float u1 = sprite.getMaxU();
            final float v0 = sprite.getMinV();
            final float v1 = sprite.getMaxV();
            //#endif
            final float du = u1 - u0;
            final float dv = v1 - v0;
            if (du <= 0.0f || dv <= 0.0f) {
                continue;
            }
            writeSlot(id, u0, v0, du, dv);
            available[id] = true;
            anyWritten = true;
        }
        if (BlockTextureRegistry.updateAtlasAvailability(available)) {
            availabilityChanged = true;
        }
        hasNonZeroEntries = anyWritten;
        lastRegistryRevision = regRev;
        lastReloadGeneration = reloadGen;
        lastAtlasIdentity = atlas;
        lastMissingSpriteIdentity = missingSprite;
        dirty = false;
        return true;
    }

    /**
     * Returns and clears whether the last {@link #syncWithAtlas} changed any slot's availability
     * in {@link BlockTextureRegistry} (meaning cached meshes referencing affected slots should be
     * rebuilt so missing sprites cleanly fall back to their saved vertex colors).
     */
    public boolean consumeAvailabilityChanged() {
        final boolean changed = availabilityChanged;
        availabilityChanged = false;
        return changed;
    }

    /**
     * Zeroes all UV entries so shaders cleanly fall back to untextured vertex colors when the live
     * block atlas is temporarily unavailable. Returns {@code true} if the GPU texture needs upload.
     */
    public boolean clearToZero() {
        final boolean hadEntries = hasNonZeroEntries;
        if (hadEntries) {
            clearArrays();
            hasNonZeroEntries = false;
        }
        dirty = true;
        return hadEntries;
    }

    private void clearArrays() {
        Arrays.fill(argbPixels, 0);
        for (int i = 0; i < RGBA_BYTES; i++) {
            rgbaBuf.put(i, (byte) 0);
        }
    }

    /**
     * Packs one normalized UV rectangle {@code (u0, v0, du, dv)} into slot {@code id} using inward
     * 16-bit quantization ({@code ceil} for origin, {@code floor} for far edge) so decoded UVs
     * never round outside the sprite's true bounds in the stitched atlas.
     */
    public void writeSlot(
        final int id,
        final float u0,
        final float v0,
        final float du,
        final float dv
    ) {
        if (id <= 0 || id > BlockTextureRegistry.MAX_SLOTS) {
            return;
        }
        final int row = id >>> 7;
        final int col = (id & 127) << 1;
        final int u0q = quantize16Ceil(u0);
        final int v0q = quantize16Ceil(v0);
        final int u1q = quantize16Floor(u0 + du);
        final int v1q = quantize16Floor(v0 + dv);
        final int duq = Math.max(0, u1q - u0q);
        final int dvq = Math.max(0, v1q - v0q);
        writeTexel(col, row, (u0q >>> 8) & 0xFF, u0q & 0xFF, (v0q >>> 8) & 0xFF, v0q & 0xFF);
        writeTexel(col + 1, row, (duq >>> 8) & 0xFF, duq & 0xFF, (dvq >>> 8) & 0xFF, dvq & 0xFF);
        if (duq > 0 && dvq > 0) {
            hasNonZeroEntries = true;
        }
    }

    private void writeTexel(
        final int x,
        final int y,
        final int r,
        final int g,
        final int b,
        final int a
    ) {
        final int pixelIdx = y * WIDTH + x;
        argbPixels[pixelIdx] = (a << 24) | (r << 16) | (g << 8) | b;
        final int byteOff = pixelIdx << 2;
        rgbaBuf.put(byteOff, (byte) r);
        rgbaBuf.put(byteOff + 1, (byte) g);
        rgbaBuf.put(byteOff + 2, (byte) b);
        rgbaBuf.put(byteOff + 3, (byte) a);
    }

    /** Returns a positioned direct ByteBuffer of {@link #RGBA_BYTES} in RGBA8 order. */
    public ByteBuffer rgbaBytes() {
        rgbaBuf.position(0);
        rgbaBuf.limit(RGBA_BYTES);
        return rgbaBuf;
    }

    /** Returns the backing ARGB int array ({@code WIDTH * HEIGHT}) for RenderPearl uploads. */
    public int[] argbPixels() {
        return argbPixels;
    }

    /** Forces a full refresh on the next {@link #syncWithAtlas} call (e.g. after resource reload). */
    public void invalidate() {
        dirty = true;
    }

    private static int quantize16Ceil(final float v) {
        final float clamped = Math.max(0.0f, Math.min(1.0f, v));
        return Math.min(65535, (int) Math.ceil(clamped * 65535.0));
    }

    private static int quantize16Floor(final float v) {
        final float clamped = Math.max(0.0f, Math.min(1.0f, v));
        return Math.max(0, (int) Math.floor(clamped * 65535.0));
    }

    private static Sprite lookupMissingSprite(final SpriteAtlasTexture atlas) {
        try {
            return atlas.getSprite(MissingSprite.getMissingSpriteId());
        } catch (final RuntimeException ignored) {
            return null;
        }
    }

    private static Sprite lookupSprite(final SpriteAtlasTexture atlas, final String spriteStr) {
        try {
            final Identifier id = Ids.of(spriteStr);
            return atlas.getSprite(id);
        } catch (final RuntimeException ignored) {
            return null;
        }
    }

    private static boolean isMissing(final Sprite sprite) {
        //#if MC>=11900
        //$$ return sprite.getContents().getId().equals(MissingSprite.getMissingSpriteId());
        //#else
        return sprite.getId().equals(MissingSprite.getMissingSpriteId());
        //#endif
    }
}
