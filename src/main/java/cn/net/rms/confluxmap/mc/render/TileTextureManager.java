package cn.net.rms.confluxmap.mc.render;

import cn.net.rms.confluxmap.ConfluxMapMod;
import cn.net.rms.confluxmap.compat.NativeImages;
import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.color.ShadingPipeline;
import cn.net.rms.confluxmap.core.color.MapColorStyle;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.predict.PredictedTileKeys;
import cn.net.rms.confluxmap.core.predict.PredictionTileService;
import cn.net.rms.confluxmap.core.tile.ResidentTileHierarchy;
import cn.net.rms.confluxmap.core.tile.TileService;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.core.util.TileMath;
//#if MC<12105
import com.mojang.blaze3d.platform.GlStateManager;
//#endif
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.NativeImageBackedTexture;

/**
 * Render-thread-only cache of {@link TileKey} to GPU texture, an LRU whose cap at
 * {@link ConfluxConfig#gpuTileCacheLimit} never evicts a tile a recent frame drew (see
 * {@link #evictOverLimit}). Pulls finished compositions off
 * {@link TileService}'s upload queue and writes their pixels into a
 * {@link NativeImageBackedTexture}; {@link NativeImages} normalizes the version-specific
 * native pixel representation to the core's ARGB colors.
 *
 * <p>Each texture also remembers its {@link TileUpdate.Relight} inputs. Tiles whose backing
 * regions are still in the in-memory store recompose through {@code TileService#markSurfaceRelit}
 * when the day/night factor or gamma moves, but a region evicted to disk can't recompose - its texture
 * would keep the lightmap state baked at its last compose forever. {@link #relightStale} closes that
 * gap: it rewrites such textures in place with {@link ShadingPipeline#relightRatios}, on the
 * same quantized-bucket cadence the recompose path uses, a bounded number of tiles per frame.
 */
public final class TileTextureManager {
    // Real and predicted tiles share one upload queue; a slow predicted underlay leaves the real
    // tile's transparent (unexplored) pixels showing the screen background, so drain generously.
    private static final int UPLOADS_PER_FRAME = 8;
    /** Full-tile pixel rewrites are ~0.2ms each; 4 keeps a worst-case 256-tile sweep near a second. */
    private static final int RELIGHTS_PER_FRAME = 4;
    private static final int TILE_SIZE = 256;
    /**
     * Ceiling on the eviction guard's growth: 2048 tiles = 512 MiB, the largest
     * {@link ConfluxConfig#gpuTileCacheLimit} accepts. Only a drawn set larger than this - very
     * wide GUIs on the finest tiers - evicts drawn tiles again.
     */
    private static final int HARD_CACHE_LIMIT = 2048;
    /** Tracks empty real tiles so frames avoid re-requesting without allocating GPU textures. */
    private static final int EMPTY_TILE_TRACK_LIMIT = HARD_CACHE_LIMIT * 4;

    private final ConfluxConfig config;
    private final TileService tiles;
    private final PredictionTileService predictionTiles;
    private final DaylightModel daylightModel;
    /** Access-order so the least-recently-bound tile is always first (LRU eviction). */
    private final LinkedHashMap<TileKey, TileTexture> textures = new LinkedHashMap<>(64, 0.75f, true);
    private final ResidentTileHierarchy residentHierarchy = new ResidentTileHierarchy();
    /** Access-order LRU of real tiles that composed completely transparent; holds zero GPU textures. */
    private final LinkedHashMap<TileKey, Boolean> emptyRealTiles = new LinkedHashMap<>(64, 0.75f, true);
    /**
     * Keys bound by a draw this frame and last frame, across every bind path (fullscreen real,
     * predicted, minimap, fallbacks): eviction skips them, so the cap limits tiles nothing is
     * looking at.
     */
    private final Set<TileKey> drawnThisFrame = new HashSet<>();
    private final Set<TileKey> drawnLastFrame = new HashSet<>();
    private final Set<TileKey> emptyProbedThisFrame = new HashSet<>();
    private final Set<TileKey> emptyProbedLastFrame = new HashSet<>();
    /** Set once per hard-cap excursion so the warning can't spam every frame. */
    private boolean hardCapLogged;

    /**
     * A cached tile texture plus the lightmap state its pixels currently embody: {@code appliedDaylight}
     * starts as the compose-time factor and advances on every in-place re-light; {@code lightLevels}
     * is the per-pixel 0-15 block-light plane. Both stay null/NaN for tiles daylight never touches.
     */
    private static final class TileTexture {
        final NativeImageBackedTexture texture;
        float appliedDaylight = Float.NaN;
        float appliedGamma = Float.NaN;
        byte[] lightLevels;
        MapColorStyle lightStyle = MapColorStyle.CONFLUX;

        TileTexture(final NativeImageBackedTexture texture) {
            this.texture = texture;
        }
    }

    public TileTextureManager(
        final ConfluxConfig config,
        final TileService tiles,
        final PredictionTileService predictionTiles,
        final DaylightModel daylightModel
    ) {
        this.config = config;
        this.tiles = tiles;
        this.predictionTiles = predictionTiles;
        this.daylightModel = daylightModel;
    }

    /** Render thread: drains a handful of freshly-composed tiles and uploads them to the GPU. */
    public void beginFrame() {
        assert RenderSystem.isOnRenderThread() : "TileTextureManager.beginFrame() must run on the render thread";
        // Roll the draw sets forward: whether beginFrame lands before or after this frame's
        // binds, eviction guards everything either frame drew.
        drawnLastFrame.clear();
        drawnLastFrame.addAll(drawnThisFrame);
        drawnThisFrame.clear();
        emptyProbedLastFrame.clear();
        emptyProbedLastFrame.addAll(emptyProbedThisFrame);
        emptyProbedThisFrame.clear();
        final List<TileUpdate> updates = tiles.drainUploads(UPLOADS_PER_FRAME);
        for (final TileUpdate update : updates) {
            upload(update);
        }
        evictOverLimit();
        relightStale();
    }

    private void upload(final TileUpdate update) {
        final TileKey key = update.key();
        final boolean predicted = PredictedTileKeys.isPredicted(key);
        // Debug-gated e2e accounting: the completion report closes the prediction viewport
        // window's "displayed" half, so it must fire only when the texture actually uploaded.
        final boolean timed = predicted && PredictionTileService.debugTimingEnabled();
        final long uploadStartNanos = timed ? System.nanoTime() : 0L;
        TileTexture entry = textures.get(key);
        final boolean fresh = entry == null;
        final boolean wasTrackedEmpty = !predicted && emptyRealTiles.remove(key) != null;
        if (fresh && !predicted) {
            if (!update.fullComposition() && !wasTrackedEmpty) {
                if (emptyProbedThisFrame.contains(key) || emptyProbedLastFrame.contains(key)
                    || drawnThisFrame.contains(key) || drawnLastFrame.contains(key)) {
                    tiles.requestTile(key);
                }
                return;
            }
            if (!update.hasVisiblePixels()) {
                emptyRealTiles.put(key, Boolean.TRUE);
                emptyProbedThisFrame.add(key);
                tiles.retainTile(key);
                return;
            }
        }
        if (fresh) {
            //#if MC>=12105
            //$$ entry = new TileTexture(new NativeImageBackedTexture("Conflux Map tile", TILE_SIZE, TILE_SIZE, false));
            //#else
            entry = new TileTexture(new NativeImageBackedTexture(TILE_SIZE, TILE_SIZE, false));
            //#endif
            textures.put(key, entry);
            residentHierarchy.onAdded(key);
            // Guard the fresh texture against same-frame eviction; tiles nothing draws lose
            // the guard on the next frame's roll.
            drawnThisFrame.add(key);
            if (!predicted) {
                tiles.retainTile(key);
            }
        }
        final NativeImage image = entry.texture.getImage();
        if (image == null) {
            return;
        }
        final TileUpdate.Relight relight = update.relight();
        if (fresh) {
            // A NativeImage's content is undefined until written; with partial coverage the
            // unclaimed area must start transparent, not as whatever the allocation held.
            for (int y = 0; y < TILE_SIZE; y++) {
                for (int x = 0; x < TILE_SIZE; x++) {
                    NativeImages.setArgb(image, x, y, Argb.TRANSPARENT);
                }
            }
        } else if (relight != null && entry.lightLevels != null
            && !DaylightModel.sameBucket(
                entry.appliedDaylight,
                entry.appliedGamma,
                relight.composedDaylight(),
                relight.composedGamma()
            )) {
            // Preserved pixels were darkened at an older daylight bucket than the rects about
            // to land; re-light them first so one tile never mixes two buckets.
            relightPixels(
                image, entry.lightLevels, entry.appliedDaylight,
                entry.appliedGamma, relight.composedDaylight(), relight.composedGamma(),
                entry.lightStyle
            );
        }
        if (relight == null) {
            entry.appliedDaylight = Float.NaN;
            entry.appliedGamma = Float.NaN;
            entry.lightLevels = null;
        } else {
            entry.appliedDaylight = relight.composedDaylight();
            entry.appliedGamma = relight.composedGamma();
            entry.lightStyle = relight.style();
            if (entry.lightLevels == null) {
                entry.lightLevels = new byte[TILE_SIZE * TILE_SIZE];
            }
        }
        final int[] pixels = update.argbPixels();
        for (final TileUpdate.Rect rect : update.changed()) {
            for (int y = rect.y(); y < rect.y() + rect.height(); y++) {
                final int row = y * TILE_SIZE;
                final int source = update.sourceIndexAt(rect.x(), y);
                for (int offset = 0; offset < rect.width(); offset++) {
                    NativeImages.setArgb(
                        image, rect.x() + offset, y, pixels[source + offset]
                    );
                }
                if (relight != null) {
                    System.arraycopy(
                        relight.lightLevels(), source,
                        entry.lightLevels, row + rect.x(), rect.width()
                    );
                }
            }
        }
        entry.texture.upload();
        configureSampling(entry.texture);
        if (timed) {
            predictionTiles.onPredictedUploaded(update.key(), System.nanoTime() - uploadStartNanos);
        }
    }

    /**
     * Rewrites up to {@link #RELIGHTS_PER_FRAME} resident SURFACE textures whose baked daylight
     * or gamma has drifted a full quantization bucket away from the model. Tiles the
     * recompose path still reaches get the same value re-baked moments later (the fresh upload
     * simply overwrites this rewrite); tiles it can't reach - the evicted-region case - only
     * ever update through here.
     */
    private void relightStale() {
        final DaylightModel.State lighting = daylightModel.state();
        final float target = lighting.daylight();
        final float targetGamma = lighting.gamma();
        int budget = RELIGHTS_PER_FRAME;
        for (final Map.Entry<TileKey, TileTexture> mapEntry : textures.entrySet()) {
            if (budget == 0) {
                return;
            }
            final TileTexture entry = mapEntry.getValue();
            if (entry.lightLevels == null || DaylightModel.sameBucket(
                entry.appliedDaylight, entry.appliedGamma, target, targetGamma
            )) {
                continue;
            }
            final NativeImage image = entry.texture.getImage();
            if (image == null) {
                continue;
            }
            relightPixels(
                image,
                entry.lightLevels,
                entry.appliedDaylight,
                entry.appliedGamma,
                target,
                targetGamma,
                entry.lightStyle
            );
            entry.appliedDaylight = target;
            entry.appliedGamma = targetGamma;
            entry.texture.upload();
            budget--;
        }
    }

    /** Rewrites every pixel from the daylight it was darkened with to {@code to}, per its block light. */
    private static void relightPixels(
        final NativeImage image,
        final byte[] light,
        final float fromDaylight,
        final float fromGamma,
        final float toDaylight,
        final float toGamma,
        final MapColorStyle style
    ) {
        final float[] ratios = ShadingPipeline.relightRatios(
            fromDaylight, fromGamma, toDaylight, toGamma, style
        );
        for (int y = 0; y < TILE_SIZE; y++) {
            final int row = y * TILE_SIZE;
            for (int x = 0; x < TILE_SIZE; x++) {
                final float ratio = ratios[Math.min(15, light[row + x] & 0xFF)];
                if (ratio != 1f) {
                    final int argb = NativeImages.getArgb(image, x, y);
                    NativeImages.setArgb(image, x, y, ShadingPipeline.applyBrightnessMultiplier(argb, ratio));
                }
            }
        }
    }

    /** Keep tile edges independent: repeat/linear state can leak from another texture or shader. */
    private static void configureSampling(final NativeImageBackedTexture texture) {
        //#if MC>=12111
        //$$ // Sampling is selected explicitly when the render pass binds the texture.
        //#else
        texture.setFilter(false, false);
        //#if MC>=12105
        //$$ texture.setClamp(true);
        //#else
        GlStateManager._bindTexture(texture.getGlId());
        GlStateManager._texParameter(3553, 10242, 33071);
        GlStateManager._texParameter(3553, 10243, 33071);
        //#endif
        //#endif
    }

    /**
     * Tiles a draw bound this frame or last frame are pinned against eviction: dropping a
     * visible tile makes the next frame request it again, and once the drawn set alone exceeds
     * the limit, that request-upload-evict cycle blinks tiles on a static map. Eviction
     * therefore falls on tiles nothing drew - preload-ring entries, minimap leftovers - and
     * only when every resident tile was drawn recently does the cache grow past the limit
     * instead, up to {@link #HARD_CACHE_LIMIT}, beyond which the oldest tiles are evicted
     * regardless of drawing to keep the VRAM use bounded.
     */
    private void evictOverLimit() {
        trimEmptyRealTiles();
        final int limit = config.gpuTileCacheLimit;
        int over = textures.size() - limit;
        if (over <= 0) {
            return;
        }
        Iterator<Map.Entry<TileKey, TileTexture>> it = textures.entrySet().iterator();
        while (over > 0 && it.hasNext()) {
            final Map.Entry<TileKey, TileTexture> oldest = it.next();
            if (drawnThisFrame.contains(oldest.getKey()) || drawnLastFrame.contains(oldest.getKey())) {
                continue;
            }
            it.remove();
            residentHierarchy.onRemoved(oldest.getKey());
            oldest.getValue().texture.close();
            // Nothing holds this tile's pixels any more, so the composer must stop refreshing it
            // and go back to composing it in full when bind() next asks for it.
            forgetResidentTile(oldest.getKey());
            over--;
        }
        if (over > 0 && textures.size() > HARD_CACHE_LIMIT) {
            if (!hardCapLogged) {
                hardCapLogged = true;
                ConfluxMapMod.LOGGER.warn(
                    "TileTextureManager: {} drawn tiles exceed the {}-tile hard cache cap, evicting"
                        + " drawn tiles again - raise gpuTileCacheLimit or lower the map quality",
                    textures.size(), HARD_CACHE_LIMIT
                );
            }
            over = textures.size() - HARD_CACHE_LIMIT;
            it = textures.entrySet().iterator();
            while (over > 0 && it.hasNext()) {
                final Map.Entry<TileKey, TileTexture> oldest = it.next();
                it.remove();
                residentHierarchy.onRemoved(oldest.getKey());
                oldest.getValue().texture.close();
                forgetResidentTile(oldest.getKey());
                over--;
            }
        }
    }

    private void trimEmptyRealTiles() {
        int over = emptyRealTiles.size() - EMPTY_TILE_TRACK_LIMIT;
        if (over <= 0) {
            return;
        }
        final Iterator<Map.Entry<TileKey, Boolean>> it = emptyRealTiles.entrySet().iterator();
        while (over > 0 && it.hasNext()) {
            final TileKey oldest = it.next().getKey();
            if (emptyProbedThisFrame.contains(oldest) || emptyProbedLastFrame.contains(oldest)) {
                continue;
            }
            it.remove();
            tiles.forgetTile(oldest);
            over--;
        }
    }

    /**
     * Binds the tile's texture for drawing; returns false (and requests it) if not yet cached.
     * A {@link PredictedTileKeys#isPredicted predicted} key is routed to {@link
     * PredictionTileService} instead of {@link TileService} - {@code TileService.requestTile}
     * would throw on a {@code "!pred"} layer id, since {@code MapLayer.parse} doesn't know it.
     */
    public boolean bind(final TileKey key) {
        if (!bindIfResident(key)) {
            if (PredictedTileKeys.isPredicted(key)) {
                predictionTiles.requestTile(key);
            } else if (emptyRealTiles.get(key) != null) {
                emptyProbedThisFrame.add(key);
            } else {
                tiles.requestTile(key);
            }
            return false;
        }
        return true;
    }

    /** True when {@code key} currently holds an uploaded GPU texture without triggering requests. */
    public boolean isResident(final TileKey key) {
        return textures.containsKey(key);
    }

    /** Binds {@code key} only if its GPU texture is resident, without queueing missing tiles. */
    public boolean bindResident(final TileKey key) {
        return bindIfResident(key);
    }

    /** Enqueues a missing real tile unless it is already tracked as composing to zero alpha. */
    public void requestMissingReal(final TileKey key) {
        if (textures.containsKey(key)) {
            return;
        }
        if (emptyRealTiles.get(key) != null) {
            emptyProbedThisFrame.add(key);
        } else {
            tiles.requestTile(key);
        }
    }

    /** Enqueues a missing predicted tile when no GPU texture is resident for {@code key}. */
    public void requestMissingPredicted(final TileKey key) {
        if (!textures.containsKey(key)) {
            predictionTiles.requestTile(key);
        }
    }

    /** Whether any finer tile beneath {@code key} currently has a resident GPU texture. */
    public boolean hasResidentDescendants(final TileKey key) {
        return residentHierarchy.hasResidentDescendants(key);
    }

    /**
     * Whether {@code key} has a resident GPU texture valid as a cross-LOD underlay (rejecting
     * predicted tiles whose {@link cn.net.rms.confluxmap.core.predict.PredictionViewMode} is
     * stale, while tolerating real-coverage staleness because real tiles draw on top).
     */
    public boolean isUnderlayFallbackUsable(final TileKey key) {
        if (!textures.containsKey(key)) {
            return false;
        }
        return !PredictedTileKeys.isPredicted(key) || predictionTiles.viewModeCurrent(key);
    }

    /** Binds an underlay fallback texture if {@link #isUnderlayFallbackUsable(TileKey)} holds. */
    public boolean bindUnderlayFallback(final TileKey key) {
        if (!isUnderlayFallbackUsable(key)) {
            return false;
        }
        return bindIfResident(key);
    }

    /**
     * Whether {@code key} has a resident GPU texture whose contents are valid to draw as a
     * cross-LOD fallback without enqueueing any work.
     */
    public boolean isFallbackUsable(final TileKey key) {
        if (!textures.containsKey(key)) {
            return false;
        }
        return !PredictedTileKeys.isPredicted(key) || predictionTiles.compositionCurrent(key);
    }

    /**
     * Binds {@code key} for a cross-LOD fallback draw without triggering any tile request on a
     * miss; returns false when absent or (for predicted tiles) when its composition is stale.
     */
    public boolean bindFallback(final TileKey key) {
        if (!isFallbackUsable(key)) {
            return false;
        }
        return bindIfResident(key);
    }

    /**
     * Binds a tile that is already resident, without requesting it when absent. Unlike
     * {@link #bind}, a miss is silent and leaves the manager untouched, so a fallback probe can
     * never pull a tile into the upload queue just to cover a gap. A hit still counts as a use,
     * so a fallback texture that keeps covering the screen stays at the fresh end of the LRU
     * exactly like a directly drawn one.
     */
    private boolean bindIfResident(final TileKey key) {
        final TileTexture entry = textures.get(key);
        if (entry == null) {
            return false;
        }
        drawnThisFrame.add(key);
        //#if MC>=12108
        //$$ TextureBinds.bindTexture(entry.texture.getGlTextureView());
        //#elseif MC>=12105
        //$$ TextureBinds.bindTexture(entry.texture.getGlTexture());
        //#else
        TextureBinds.bindTexture(entry.texture.getGlId());
        //#endif
        return true;
    }

    /** Render thread, session end: drop every cached tile texture. */
    public void releaseAll() {
        assert RenderSystem.isOnRenderThread() : "TileTextureManager.releaseAll() must run on the render thread";
        for (final Map.Entry<TileKey, TileTexture> entry : textures.entrySet()) {
            entry.getValue().texture.close();
            forgetResidentTile(entry.getKey());
        }
        textures.clear();
        residentHierarchy.clear();
        for (final TileKey emptyKey : emptyRealTiles.keySet()) {
            tiles.forgetTile(emptyKey);
        }
        emptyRealTiles.clear();
        drawnThisFrame.clear();
        drawnLastFrame.clear();
        emptyProbedThisFrame.clear();
        emptyProbedLastFrame.clear();
        hardCapLogged = false;
        ConfluxMapMod.LOGGER.debug("TileTextureManager: released all tile textures");
    }

    /** Render thread: drop only predicted textures, leaving captured map tiles intact. */
    public void releasePredicted() {
        assert RenderSystem.isOnRenderThread() : "TileTextureManager.releasePredicted() must run on the render thread";
        final Iterator<Map.Entry<TileKey, TileTexture>> it = textures.entrySet().iterator();
        int released = 0;
        while (it.hasNext()) {
            final Map.Entry<TileKey, TileTexture> entry = it.next();
            if (PredictedTileKeys.isPredicted(entry.getKey())) {
                entry.getValue().texture.close();
                it.remove();
                residentHierarchy.onRemoved(entry.getKey());
                forgetResidentTile(entry.getKey());
                released++;
            }
        }
        if (released > 0) {
            ConfluxMapMod.LOGGER.info("TileTextureManager: released {} predicted tile textures", released);
        }
        drawnThisFrame.removeIf(PredictedTileKeys::isPredicted);
        drawnLastFrame.removeIf(PredictedTileKeys::isPredicted);
    }

    private void forgetResidentTile(final TileKey key) {
        if (PredictedTileKeys.isPredicted(key)) {
            predictionTiles.forgetTile(key);
        } else {
            tiles.forgetTile(key);
        }
    }

    /** Test-support only: snapshot of the keys with a resident GPU texture (monitor-guarded). */
    public synchronized Set<TileKey> residentTexturesForTest() {
        return new HashSet<>(textures.keySet());
    }

    /** Test-support only: snapshot of real-tile keys currently tracked as empty (monitor-guarded). */
    public synchronized Set<TileKey> emptyTrackedTilesForTest() {
        return new HashSet<>(emptyRealTiles.keySet());
    }
}
