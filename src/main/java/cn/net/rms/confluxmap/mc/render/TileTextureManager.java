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
import cn.net.rms.confluxmap.core.pyramid.FramePlanner;
import cn.net.rms.confluxmap.core.tile.RegionCoverageMask;
import cn.net.rms.confluxmap.core.tile.ResidentTileHierarchy;
import cn.net.rms.confluxmap.core.tile.TileService;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import cn.net.rms.confluxmap.core.util.Argb;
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
 *
 * <p>Implements {@link FramePlanner.TextureLookup} so a render surface can hand the manager
 * itself to {@link FramePlanner#plan}.
 */
public final class TileTextureManager implements FramePlanner.TextureLookup {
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
    /**
     * Access-order LRU (least-recently-bound first) with a plain index beside it, so read-only
     * queries resolve entries without aging them; {@link AccessOrderLru#get} is the binding
     * path and is the only way a texture moves to the fresh end.
     */
    private final AccessOrderLru<TileTexture> textures = new AccessOrderLru<>();
    /** Answers {@link #hasResidentDescendants} for the planner's stand-in pruning. */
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
    /** Decides which protocol call runs the frame's one roll and relight (see {@link TileFrameGate}). */
    private final TileFrameGate frameGate = new TileFrameGate();
    /**
     * Test-support hold on the upload sweep: while set, {@link #uploadAndEvict} drains nothing,
     * so freshly composed tiles stay queued in their services and no texture becomes resident;
     * already-resident textures are untouched, since neither the drain nor the eviction runs.
     * Off by default; only the exposure gametest sets it.
     */
    private volatile boolean uploadsHeldForTest;

    /**
     * A cached tile texture plus the lightmap state its pixels currently embody: {@code appliedDaylight}
     * starts as the compose-time factor and advances on every in-place re-light; {@code lightLevels}
     * is the per-pixel 0-15 block-light plane. Both stay null/NaN for tiles daylight never touches.
     */
    private static final class TileTexture {
        final NativeImageBackedTexture texture;
        /** Which of the tile's regions have been composed into {@link #texture} so far. */
        final RegionCoverageMask coverage;
        float appliedDaylight = Float.NaN;
        float appliedGamma = Float.NaN;
        byte[] lightLevels;
        MapColorStyle lightStyle = MapColorStyle.CONFLUX;

        TileTexture(final NativeImageBackedTexture texture, final int lod) {
            this.texture = texture;
            this.coverage = new RegionCoverageMask(lod);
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

    /**
     * Render thread: drains a handful of freshly-composed tiles and uploads them to the GPU.
     *
     * <p>Owner entry of the per-frame protocol (see {@link #joinFrame()} and
     * {@link TileFrameGate}): each frame opens with exactly one owner call, before any joiner
     * call reaches this manager (the HUD layer draws before any screen; while browsing, this
     * screen's {@code renderContents} opens the browser manager's frame the same way). The
     * owner rolls the drawn-set guard forward, uploads, evicts and relights, so a frame whose
     * joiners never arrive still does the full frame work. On 26.1+ the HUD owner is skipped
     * while the GUI is hidden; the frames of a map screen opened then are served by its joiner.
     */
    public void beginFrame() {
        assert RenderSystem.isOnRenderThread() : "TileTextureManager.beginFrame() must run on the render thread";
        frameGate.beginFrame();
        // Roll the draw sets forward: whether beginFrame lands before or after this frame's
        // binds, eviction guards everything either frame drew.
        rollDrawSets();
        uploadAndEvict();
        relightStale();
    }

    /**
     * Render thread: the joiner entry, for a render surface that is not the frame owner (see
     * {@link #beginFrame}). Called exactly once per frame, before the surface's first tile draw;
     * a later call in the same frame goes through {@link #syncUploads}, because two joins in one
     * frame would either roll it twice or leave it unrolled (see {@link TileFrameGate}). Always
     * uploads and evicts; the roll and relight belong to the owner call whenever one served
     * the frame, and to this call otherwise.
     */
    public void joinFrame() {
        assert RenderSystem.isOnRenderThread() : "TileTextureManager.joinFrame() must run on the render thread";
        if (frameGate.joinFrame()) {
            rollDrawSets();
            relightStale();
        }
        uploadAndEvict();
    }

    /**
     * Render thread: a later call within a frame that already joined - the split-map screens
     * draw their blurred backdrop after the embedded map. Drains uploads and evicts only; the
     * frame's roll and relight stay with the call that joined the frame.
     */
    public void syncUploads() {
        assert RenderSystem.isOnRenderThread() : "TileTextureManager.syncUploads() must run on the render thread";
        uploadAndEvict();
    }

    /** One roll of the drawn-set eviction guard. */
    private void rollDrawSets() {
        drawnLastFrame.clear();
        drawnLastFrame.addAll(drawnThisFrame);
        drawnThisFrame.clear();
        emptyProbedLastFrame.clear();
        emptyProbedLastFrame.addAll(emptyProbedThisFrame);
        emptyProbedThisFrame.clear();
    }

    /** The per-call work: drain freshly composed tiles into the GPU, then evict over the cap. */
    private void uploadAndEvict() {
        if (uploadsHeldForTest) {
            return;
        }
        final List<TileUpdate> updates = tiles.drainUploads(UPLOADS_PER_FRAME);
        for (final TileUpdate update : updates) {
            upload(update);
        }
        evictOverLimit();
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
            //$$ entry = new TileTexture(new NativeImageBackedTexture("Conflux Map tile", TILE_SIZE, TILE_SIZE, false), update.key().lod());
            //#else
            entry = new TileTexture(new NativeImageBackedTexture(TILE_SIZE, TILE_SIZE, false), update.key().lod());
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
            entry.coverage.cover(rect);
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
        final Iterator<Map.Entry<TileKey, TileTexture>> it = textures.iterator();
        while (it.hasNext()) {
            if (budget == 0) {
                return;
            }
            final TileTexture entry = it.next().getValue();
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
        Iterator<Map.Entry<TileKey, TileTexture>> it = textures.iterator();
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
            tiles.forgetTile(oldest.getKey());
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
            it = textures.iterator();
            while (over > 0 && it.hasNext()) {
                final Map.Entry<TileKey, TileTexture> oldest = it.next();
                it.remove();
                residentHierarchy.onRemoved(oldest.getKey());
                oldest.getValue().texture.close();
                tiles.forgetTile(oldest.getKey());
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
     * Binds the tile's texture for drawing; returns false (and requests it through
     * {@link #request}) if not yet cached.
     */
    public boolean bind(final TileKey key) {
        if (!bindIfResident(key)) {
            request(key);
            return false;
        }
        return true;
    }

    /**
     * Requests the exact tile behind a missing or incomplete slot - the miss branch of
     * {@link #bind}. A {@link PredictedTileKeys#isPredicted predicted} key is routed to {@link
     * PredictionTileService} instead of {@link TileService} - {@code TileService.requestTile}
     * would throw on a {@code "!pred"} layer id, since {@code MapLayer.parse} doesn't know it.
     * A real tile tracked as composing to zero alpha is only probed: it has no texture to
     * upload and nothing new to compose until a capture event reaches it.
     */
    public void request(final TileKey key) {
        if (PredictedTileKeys.isPredicted(key)) {
            predictionTiles.requestTile(key);
        } else if (emptyRealTiles.get(key) != null) {
            emptyProbedThisFrame.add(key);
        } else {
            tiles.requestTile(key);
        }
    }

    /** Read-only: whether {@code key} has a GPU texture, without touching the LRU order. */
    public boolean resident(final TileKey key) {
        return textures.containsKey(key);
    }

    /** Whether any finer tile beneath {@code key} currently has a resident GPU texture. */
    public boolean hasResidentDescendants(final TileKey key) {
        return residentHierarchy.hasResidentDescendants(key);
    }

    /**
     * Read-only: resident and fully composed - every region the tile covers made it into the
     * texture - so the planner can draw it without a stand-in. Predicted tiles complete
     * naturally because their updates are always full-tile.
     */
    public boolean complete(final TileKey key) {
        final TileTexture entry = textures.peek(key);
        return entry != null && entry.coverage.isComplete();
    }

    /**
     * Binds a tile that is already resident, without requesting it when absent. Unlike
     * {@link #bind}, a miss is silent and leaves the manager untouched; a hit still counts as
     * a use, so the tile moves to the fresh end of the LRU exactly like a directly drawn one.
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
        final Iterator<Map.Entry<TileKey, TileTexture>> it = textures.iterator();
        while (it.hasNext()) {
            final Map.Entry<TileKey, TileTexture> entry = it.next();
            entry.getValue().texture.close();
            tiles.forgetTile(entry.getKey());
            it.remove();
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

    /**
     * Render thread: drop only predicted textures, leaving captured map tiles intact. Each
     * released key is forgotten like an eviction, so the prediction pyramid's nodes stop
     * claiming a texture they no longer have.
     */
    public void releasePredicted() {
        assert RenderSystem.isOnRenderThread() : "TileTextureManager.releasePredicted() must run on the render thread";
        final Iterator<Map.Entry<TileKey, TileTexture>> it = textures.iterator();
        int released = 0;
        while (it.hasNext()) {
            final Map.Entry<TileKey, TileTexture> entry = it.next();
            if (PredictedTileKeys.isPredicted(entry.getKey())) {
                entry.getValue().texture.close();
                it.remove();
                residentHierarchy.onRemoved(entry.getKey());
                tiles.forgetTile(entry.getKey());
                released++;
            }
        }
        if (released > 0) {
            ConfluxMapMod.LOGGER.info("TileTextureManager: released {} predicted tile textures", released);
        }
        drawnThisFrame.removeIf(PredictedTileKeys::isPredicted);
        drawnLastFrame.removeIf(PredictedTileKeys::isPredicted);
    }

    /** Test-support only: snapshot of the keys with a resident GPU texture (monitor-guarded). */
    public synchronized Set<TileKey> residentTexturesForTest() {
        return new HashSet<>(textures.keySet());
    }

    /**
     * Test-support only: sets {@link #uploadsHeldForTest}; the exposure gametest holds it
     * across its jump window and releases it there.
     */
    public void holdUploadsForTest(final boolean held) {
        uploadsHeldForTest = held;
    }

    /**
     * Test-support only: drops every texture above LOD 0 on both planes. The exposure gametest
     * calls this before holding its jump window, so the hold is the only thing between the
     * composed coarser tiles and residency; {@link #forgetTile} makes their services recompose
     * them from scratch when next requested.
     */
    public void releaseAboveLod0ForTest() {
        assert RenderSystem.isOnRenderThread() : "TileTextureManager.releaseAboveLod0ForTest() must run on the render thread";
        final Iterator<Map.Entry<TileKey, TileTexture>> it = textures.iterator();
        int released = 0;
        while (it.hasNext()) {
            final Map.Entry<TileKey, TileTexture> entry = it.next();
            if (entry.getKey().lod() > 0) {
                entry.getValue().texture.close();
                it.remove();
                residentHierarchy.onRemoved(entry.getKey());
                tiles.forgetTile(entry.getKey());
                released++;
            }
        }
        if (released > 0) {
            ConfluxMapMod.LOGGER.info(
                "TileTextureManager: released {} coarser-than-LOD0 tile textures", released
            );
        }
        drawnThisFrame.clear();
        drawnLastFrame.clear();
    }

    /** Test-support only: snapshot of real-tile keys currently tracked as empty (monitor-guarded). */
    public synchronized Set<TileKey> emptyTrackedTilesForTest() {
        return new HashSet<>(emptyRealTiles.keySet());
    }
}
