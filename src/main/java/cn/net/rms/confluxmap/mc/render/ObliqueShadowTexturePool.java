package cn.net.rms.confluxmap.mc.render;

import cn.net.rms.confluxmap.compat.NativeImages;
import cn.net.rms.confluxmap.core.oblique.DaylightAtmosphere;
import cn.net.rms.confluxmap.core.oblique.ObliqueShadowCache;
import cn.net.rms.confluxmap.core.oblique.ObliqueTileKey;
import cn.net.rms.confluxmap.core.oblique.ObliqueTileService;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.texture.NativeImage;

/**
 * Viewport-pooled GPU texture cache for 2.5D Lite Mode {@code 128x128 RGBA8} soft shadow, AO,
 * and warm night-glow overlays (Section 5.1 & 5.2).
 *
 * <p>Key guarantees:
 * <ul>
 *   <li>Strictly bounded to {@value #MAX_POOL_SIZE} {@code 128x128 RGBA8} textures (~16 MiB VRAM max),
 *       never accumulating historical LRU bloat regardless of {@code gpuTileCacheLimit}.</li>
 *   <li>Always bound with {@code LINEAR + CLAMP_TO_EDGE} via {@link MutableTexture#bindLinear()}.</li>
 *   <li>Recycles evicted {@link MutableTexture} instances to eliminate GL texture allocation churn.</li>
 *   <li>Provides smooth {@value #FADE_IN_NANOS}ns ({@code 0.25s}) fade-in alpha without extra CPU
 *       re-unpacking or re-uploading.</li>
 * </ul>
 */
public final class ObliqueShadowTexturePool {
    public static final int MAX_POOL_SIZE = 256;
    private static final int SHADOW_SIZE = ObliqueShadowCache.SHADOW_SIZE;
    private static final int MAX_UPLOADS_PER_FRAME = 6;
    private static final long FADE_IN_NANOS = 250_000_000L;

    private static final class Entry {
        final MutableTexture texture;
        int uploadedHourIndex = -1;
        int uploadedShadowSlot = -1;
        long uploadedRevision = -1L;
        long fadeStartNanos;
        boolean ready;

        Entry(final MutableTexture texture) {
            this.texture = texture;
        }
    }

    private final LinkedHashMap<ObliqueTileKey, Entry> entries = new LinkedHashMap<>(64, 0.75f, true);
    private final ArrayDeque<MutableTexture> freeTextures = new ArrayDeque<>(32);
    private final int[] unpackScratch = new int[SHADOW_SIZE * SHADOW_SIZE];
    private Set<ObliqueTileKey> drawnThisFrame = new HashSet<>();
    private Set<ObliqueTileKey> drawnLastFrame = new HashSet<>();
    private int uploadsThisFrame;
    private long frameNowNanos;

    public void beginFrame() {
        assert RenderSystem.isOnRenderThread() : "ObliqueShadowTexturePool.beginFrame must run on render thread";
        final Set<ObliqueTileKey> recycled = drawnLastFrame;
        drawnLastFrame = drawnThisFrame;
        drawnThisFrame = recycled;
        drawnThisFrame.clear();
        uploadsThisFrame = 0;
        frameNowNanos = System.nanoTime();
        evictOverPoolCap();
    }

    /**
     * Binds {@code key}'s {@code 128x128 RGBA8} shadow/glow texture with {@code LINEAR + CLAMP_TO_EDGE}
     * and returns its fade-in alpha in {@code (0..1]}, or {@code 0f} if not ready yet.
     */
    public float bindAndFadeAlpha(
        final ObliqueTileKey key,
        final ObliqueTileService service,
        final DaylightAtmosphere.HourPreset atmospherePreset,
        final int displaySlot
    ) {
        if (key == null || key.lod() > ObliqueShadowCache.MAX_SHADOW_LOD || service == null) {
            return 0f;
        }
        Entry entry = entries.get(key);
        final ObliqueTileService.ShadowTileState state = service.shadowState(key);
        if (state != null && state.isSlotComputed(displaySlot)) {
            final long rev = state.revision();
            final int hourIdx = atmospherePreset.index();
            final boolean needsUpload = entry == null
                || !entry.ready
                || entry.uploadedHourIndex != hourIdx
                || entry.uploadedShadowSlot != displaySlot
                || entry.uploadedRevision != rev;

            if (needsUpload && uploadsThisFrame < MAX_UPLOADS_PER_FRAME) {
                final int[] rgba = service.unpackShadowOverlay(key, atmospherePreset, displaySlot, unpackScratch);
                if (rgba != null) {
                    if (entry == null) {
                        final MutableTexture acquired = acquireTexture();
                        if (acquired == null) {
                            // Every pooled texture is still in use this frame; retry next frame
                            // instead of exceeding the bounded VRAM cap.
                            return 0f;
                        }
                        entry = new Entry(acquired);
                        entries.put(key, entry);
                    }
                    final boolean firstArrival = !entry.ready;
                    uploadRgba(entry.texture, rgba);
                    entry.uploadedHourIndex = hourIdx;
                    entry.uploadedShadowSlot = displaySlot;
                    entry.uploadedRevision = rev;
                    entry.ready = true;
                    if (firstArrival) {
                        entry.fadeStartNanos = frameNowNanos;
                    }
                    uploadsThisFrame++;
                }
            }
        }

        if (entry == null || !entry.ready) {
            return 0f;
        }
        drawnThisFrame.add(key);
        entry.texture.bindLinear();
        final long elapsed = frameNowNanos - entry.fadeStartNanos;
        if (elapsed >= FADE_IN_NANOS) {
            return 1.0f;
        }
        return Math.max(0.05f, Math.min(1.0f, elapsed / (float) FADE_IN_NANOS));
    }

    /** Releases every pooled GPU shadow texture on session end or shutdown. */
    public void releaseAll() {
        assert RenderSystem.isOnRenderThread() : "ObliqueShadowTexturePool.releaseAll must run on render thread";
        for (final Entry e : entries.values()) {
            e.texture.close();
        }
        entries.clear();
        drawnThisFrame.clear();
        drawnLastFrame.clear();
        while (!freeTextures.isEmpty()) {
            freeTextures.pollFirst().close();
        }
    }

    public int activeEntryCount() {
        return entries.size();
    }

    private MutableTexture acquireTexture() {
        final MutableTexture recycled = freeTextures.pollFirst();
        if (recycled != null) {
            return recycled;
        }
        // When already at pool cap, steal the oldest non-drawn entry's texture directly to avoid
        // GL texture / 64 KiB NativeImage alloc/free churn while keeping total VRAM <= MAX_POOL_SIZE.
        if (entries.size() >= MAX_POOL_SIZE) {
            final Iterator<Map.Entry<ObliqueTileKey, Entry>> it = entries.entrySet().iterator();
            while (it.hasNext()) {
                final Map.Entry<ObliqueTileKey, Entry> candidate = it.next();
                final ObliqueTileKey key = candidate.getKey();
                if (!drawnThisFrame.contains(key) && !drawnLastFrame.contains(key)) {
                    it.remove();
                    return candidate.getValue().texture;
                }
            }
            return null;
        }
        return new MutableTexture("Conflux Map 2.5D shadow", SHADOW_SIZE, SHADOW_SIZE);
    }

    private void evictOverPoolCap() {
        final Iterator<Map.Entry<ObliqueTileKey, Entry>> it = entries.entrySet().iterator();
        while (entries.size() > MAX_POOL_SIZE && it.hasNext()) {
            final Map.Entry<ObliqueTileKey, Entry> candidate = it.next();
            final ObliqueTileKey key = candidate.getKey();
            if (drawnThisFrame.contains(key) || drawnLastFrame.contains(key)) {
                continue;
            }
            it.remove();
            final Entry victim = candidate.getValue();
            if (freeTextures.size() < 32) {
                freeTextures.addLast(victim.texture);
            } else {
                victim.texture.close();
            }
        }
        while (entries.size() + freeTextures.size() > MAX_POOL_SIZE + 32 && !freeTextures.isEmpty()) {
            freeTextures.pollLast().close();
        }
    }

    private static void uploadRgba(final MutableTexture texture, final int[] argb128) {
        final NativeImage img = texture.image();
        if (img == null) {
            return;
        }
        for (int y = 0; y < SHADOW_SIZE; y++) {
            final int row = y * SHADOW_SIZE;
            for (int x = 0; x < SHADOW_SIZE; x++) {
                NativeImages.setArgb(img, x, y, argb128[row + x]);
            }
        }
        texture.upload();
        texture.configureLinearClamp();
    }
}
