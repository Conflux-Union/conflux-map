package cn.net.rms.confluxmap.mc.render;

import cn.net.rms.confluxmap.ConfluxMapMod;
import cn.net.rms.confluxmap.compat.NativeImages;
import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.color.MapColorStyle;
import cn.net.rms.confluxmap.core.color.ShadingPipeline;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.TileCacheKey;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.predict.PredictedTileKeys;
import cn.net.rms.confluxmap.core.predict.PredictionTileService;
import cn.net.rms.confluxmap.core.pyramid.FramePlanner;
import cn.net.rms.confluxmap.core.pyramid.TileUploadBus;
import cn.net.rms.confluxmap.core.tile.ResidentTileHierarchy;
import cn.net.rms.confluxmap.core.tile.TileCoverage;
import cn.net.rms.confluxmap.core.tile.TileService;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import cn.net.rms.confluxmap.core.util.Argb;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.texture.NativeImage;

/**
 * Render-thread-only cache of {@link TileCacheKey} ({@link TileKey} 2D and 2.5D oblique base
 * tiles) to GPU textures: an LRU whose cap at {@link ConfluxConfig#gpuTileCacheLimit} enforces
 * dynamic cross-plane quotas (Section 5.1) and never evicts a tile a recent frame drew.
 *
 * <p>Quota policy (never exceeding 100%):
 * <ul>
 *   <li>Single active plane (2D only or 2.5D only): active plane up to 85%, inactive plane
 *       retains a 15% warm reserve for instant view switching.</li>
 *   <li>Dual active planes (e.g. 2D minimap + 2.5D fullscreen map): 2D floor 25%, 2.5D floor 50%,
 *       remaining 25% shared elastic LRU pool.</li>
 * </ul>
 *
 * <p>All requests, drains and eviction notifications travel through the shared {@link
 * TileUploadBus}; this class references no plane's service type.
 *
 * <p>Each texture also remembers its {@link TileUpdate.Relight} inputs. Tiles whose backing
 * regions are still in the in-memory store recompose through {@code TileService#markSurfaceRelit}
 * when the day/night factor or gamma moves, but a region evicted to disk can't recompose - its texture
 * would keep the lightmap state baked at its last compose forever. {@link #relightStale} closes that
 * gap: it rewrites such textures in place with {@link ShadingPipeline#relightRatios}, on the
 * same quantized-bucket cadence the recompose path uses, a bounded number of tiles per frame.
 * 2.5D base tiles are time-invariant and never enter the relight or empty-tile paths.
 */
public final class TileTextureManager implements FramePlanner.TextureLookup<TileKey> {
    /** Generous per-frame drain budget serving 2D real, 2D predicted, and 2.5D oblique uploads. */
    private static final int UPLOADS_PER_FRAME = 12;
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
    /** Bounded free-list cap for recycling evicted 256x256 MutableTextures without GL alloc/delete churn. */
    private static final int MAX_FREE_TEXTURES = 32;

    private final ConfluxConfig config;
    private final TileUploadBus uploadBus;
    private final DaylightModel daylightModel;
    /**
     * Access-order LRU (least-recently-bound first) with a plain index beside it, so read-only
     * queries resolve entries without aging them; {@link AccessOrderLru#get} is the binding
     * path and is the only way a texture moves to the fresh end.
     */
    private final AccessOrderLru<TileCacheKey, TileTexture> textures = new AccessOrderLru<>();
    private final ArrayDeque<MutableTexture> freeTextures = new ArrayDeque<>(MAX_FREE_TEXTURES);
    private int resident2dCount;
    private int residentObliqueCount;
    /** Answers {@link #hasResidentDescendants} for the planner's stand-in pruning. */
    private final ResidentTileHierarchy residentHierarchy = new ResidentTileHierarchy();
    /** Access-order LRU of 2D real tiles that composed completely transparent; holds zero GPU textures. */
    private final LinkedHashMap<TileKey, Boolean> emptyRealTiles = new LinkedHashMap<>(64, 0.75f, true);
    /**
     * Keys bound by a draw this frame and last frame, across every bind path (fullscreen real,
     * predicted, minimap, fallbacks): eviction skips them, so the cap limits tiles nothing is
     * looking at.
     */
    private Set<TileCacheKey> drawnThisFrame = new HashSet<>();
    private Set<TileCacheKey> drawnLastFrame = new HashSet<>();
    private Set<TileKey> emptyProbedThisFrame = new HashSet<>();
    private Set<TileKey> emptyProbedLastFrame = new HashSet<>();
    private boolean used2dThisFrame;
    private boolean used2dLastFrame;
    private boolean usedObliqueThisFrame;
    private boolean usedObliqueLastFrame;
    /** Cached daylight/gamma bucket once every resident tile is up to date; avoids O(N) relight scans. */
    private float lastCleanDaylight = Float.NaN;
    private float lastCleanGamma = Float.NaN;
    private boolean relightClean;
    /** Set once per hard-cap excursion so the warning can't spam every frame. */
    private boolean hardCapLogged;
    /** Decides which protocol call runs the frame's one roll and relight (see {@link TileFrameGate}). */
    private final TileFrameGate frameGate = new TileFrameGate();
    /** Cached plane-agnostic lookup view so {@link #lookupView()} never allocates per frame. */
    private final FramePlanner.TextureLookup<TileCacheKey> planeLookupView = new FramePlanner.TextureLookup<>() {
        @Override
        public boolean resident(final TileCacheKey key) {
            return isResident(key);
        }

        @Override
        public boolean complete(final TileCacheKey key) {
            return isComplete(key);
        }

        @Override
        public boolean hasResidentDescendants(final TileCacheKey key) {
            return hasResidentDescendantsFor(key);
        }
    };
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
        final MutableTexture texture;
        /** Which of the tile's regions have been composed into {@link #texture} so far. */
        final TileCoverage coverage;
        float appliedDaylight = Float.NaN;
        float appliedGamma = Float.NaN;
        byte[] lightLevels;
        MapColorStyle lightStyle = MapColorStyle.CONFLUX;

        TileTexture(final MutableTexture texture, final TileCoverage coverage) {
            this.texture = texture;
            this.coverage = coverage;
        }
    }

    public TileTextureManager(
        final ConfluxConfig config,
        final TileUploadBus uploadBus,
        final DaylightModel daylightModel
    ) {
        this.config = config;
        this.uploadBus = uploadBus;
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

    /** One roll of the drawn-set eviction guard (O(1) reference swap + clear). */
    private void rollDrawSets() {
        final Set<TileCacheKey> recycledDrawn = drawnLastFrame;
        drawnLastFrame = drawnThisFrame;
        drawnThisFrame = recycledDrawn;
        drawnThisFrame.clear();

        final Set<TileKey> recycledEmpty = emptyProbedLastFrame;
        emptyProbedLastFrame = emptyProbedThisFrame;
        emptyProbedThisFrame = recycledEmpty;
        emptyProbedThisFrame.clear();
        used2dLastFrame = used2dThisFrame;
        used2dThisFrame = false;
        usedObliqueLastFrame = usedObliqueThisFrame;
        usedObliqueThisFrame = false;
    }

    /** The per-call work: drain freshly composed tiles into the GPU, then evict over the cap. */
    private void uploadAndEvict() {
        if (uploadsHeldForTest) {
            return;
        }
        final List<TileUpdate> updates = uploadBus.drainUploads(UPLOADS_PER_FRAME);
        for (final TileUpdate update : updates) {
            upload(update);
        }
        evictOverLimit();
    }

    private void upload(final TileUpdate update) {
        final TileCacheKey key = TileCacheKey.requireSupported(update.key());
        final boolean oblique = key.kind() == TileCacheKey.Kind.OBLIQUE_25D;
        final TileKey key2d = oblique ? null : (TileKey) key;
        final boolean predicted = !oblique && PredictedTileKeys.isPredicted(key2d);

        TileTexture entry = textures.get(key);
        final boolean fresh = entry == null;
        final boolean wasTrackedEmpty = !oblique && !predicted && emptyRealTiles.remove(key2d) != null;
        if (fresh && !oblique && !predicted) {
            if (!update.fullComposition() && !wasTrackedEmpty) {
                if (emptyProbedThisFrame.contains(key2d) || emptyProbedLastFrame.contains(key2d)
                    || drawnThisFrame.contains(key) || drawnLastFrame.contains(key)) {
                    uploadBus.requestTile(key);
                }
                return;
            }
            if (!update.hasVisiblePixels()) {
                emptyRealTiles.put(key2d, Boolean.TRUE);
                emptyProbedThisFrame.add(key2d);
                uploadBus.notifyTileRetained(key);
                return;
            }
        }
        if (fresh) {
            MutableTexture tex = freeTextures.pollFirst();
            if (tex == null) {
                tex = new MutableTexture(
                    oblique ? "Conflux Map 2.5D tile" : "Conflux Map tile", TILE_SIZE, TILE_SIZE
                );
            }
            entry = new TileTexture(
                tex,
                TileCoverage.forKey(key)
            );
            textures.put(key, entry);
            if (oblique) {
                residentObliqueCount++;
            } else {
                resident2dCount++;
            }
            residentHierarchy.onAdded(key);
            // Guard the fresh texture against same-frame eviction; tiles nothing draws lose
            // the guard on the next frame's roll.
            drawnThisFrame.add(key);
            markPlaneUsed(key);
            if (!oblique && !predicted) {
                uploadBus.notifyTileRetained(key);
            }
        }
        final NativeImage image = entry.texture.image();
        if (image == null) {
            return;
        }
        final TileUpdate.Relight relight = oblique ? null : update.relight();
        if (fresh && !coversFullTile(update.changed())) {
            // A NativeImage's content is undefined until written; with partial coverage the
            // unclaimed area must start transparent, not as whatever the allocation held.
            for (int y = 0; y < TILE_SIZE; y++) {
                for (int x = 0; x < TILE_SIZE; x++) {
                    NativeImages.setArgb(image, x, y, Argb.TRANSPARENT);
                }
            }
        } else if (!fresh && relight != null && entry.lightLevels != null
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
            if (relightClean && !DaylightModel.sameBucket(
                entry.appliedDaylight, entry.appliedGamma, lastCleanDaylight, lastCleanGamma
            )) {
                relightClean = false;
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
        final boolean measureUpload = uploadBus.needsUploadTiming();
        final long uploadStartNanos = measureUpload ? System.nanoTime() : 0L;
        entry.texture.upload();
        if (!oblique) {
            entry.texture.configureNearestClamp();
        }
        if (measureUpload) {
            uploadBus.notifyTileUploaded(key, System.nanoTime() - uploadStartNanos);
        }
    }

    static boolean coversFullTile(final List<TileUpdate.Rect> rects) {
        for (int i = 0; i < rects.size(); i++) {
            final TileUpdate.Rect rect = rects.get(i);
            if (rect.x() == 0 && rect.y() == 0
                && rect.width() == TILE_SIZE && rect.height() == TILE_SIZE) {
                return true;
            }
        }
        return false;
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
        if (relightClean && DaylightModel.sameBucket(lastCleanDaylight, lastCleanGamma, target, targetGamma)) {
            return;
        }
        int budget = RELIGHTS_PER_FRAME;
        final Iterator<Map.Entry<TileCacheKey, TileTexture>> it = textures.iterator();
        while (it.hasNext()) {
            if (budget == 0) {
                relightClean = false;
                return;
            }
            final TileTexture entry = it.next().getValue();
            if (entry.lightLevels == null || DaylightModel.sameBucket(
                entry.appliedDaylight, entry.appliedGamma, target, targetGamma
            )) {
                continue;
            }
            final NativeImage image = entry.texture.image();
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
        lastCleanDaylight = target;
        lastCleanGamma = targetGamma;
        relightClean = true;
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
                    if (argb != 0) {
                        NativeImages.setArgb(image, x, y, ShadingPipeline.applyBrightnessMultiplier(argb, ratio));
                    }
                }
            }
        }
    }

    /**
     * Tiles a draw bound this frame or last frame are pinned against eviction: dropping a
     * visible tile makes the next frame request it again, and once the drawn set alone exceeds
     * the limit, that request-upload-evict cycle blinks tiles on a static map. Eviction
     * therefore falls on tiles nothing drew - preload-ring entries, minimap leftovers - and
     * across both planes inside their guaranteed floors, only growing past the limit when every
     * resident tile was drawn recently, and never beyond {@link #HARD_CACHE_LIMIT}.
     */
    private void evictOverLimit() {
        trimEmptyRealTiles();
        final int limit = Math.max(16, config.gpuTileCacheLimit);
        int over = textures.size() - limit;
        if (over <= 0) {
            return;
        }

        // Dynamic cross-plane guaranteed floors (Section 5.1, sum <= 100%) using O(1) maintained counts.
        int count2d = resident2dCount;
        int countOblique = residentObliqueCount;
        final boolean active2d = used2dThisFrame || used2dLastFrame;
        final boolean activeOblique = usedObliqueThisFrame || usedObliqueLastFrame;
        final int floor2d;
        final int floorOblique;
        if (active2d && activeOblique) {
            // Dual-plane active: 25% 2D floor, 50% 2.5D floor, 25% shared elastic pool.
            floor2d = Math.max(1, (limit * 25) / 100);
            floorOblique = Math.max(1, (limit * 50) / 100);
        } else if (activeOblique) {
            // 2.5D active only: 85% 2.5D ceiling, 15% 2D warm reserve.
            floor2d = Math.max(1, (limit * 15) / 100);
            floorOblique = Math.max(1, limit - floor2d);
        } else {
            // 2D active only: 85% 2D ceiling, 15% 2.5D warm reserve when any 2.5D tiles exist.
            floorOblique = countOblique > 0 ? Math.max(1, (limit * 15) / 100) : 0;
            floor2d = Math.max(1, limit - floorOblique);
        }

        // Priority 1: evict oldest non-drawn tiles belonging to a plane currently above its floor.
        Iterator<Map.Entry<TileCacheKey, TileTexture>> it = textures.iterator();
        while (over > 0 && it.hasNext()) {
            final Map.Entry<TileCacheKey, TileTexture> oldest = it.next();
            final TileCacheKey k = oldest.getKey();
            if (drawnThisFrame.contains(k) || drawnLastFrame.contains(k)) {
                continue;
            }
            final boolean isOblique = k.kind() == TileCacheKey.Kind.OBLIQUE_25D;
            if (isOblique ? (countOblique <= floorOblique) : (count2d <= floor2d)) {
                continue;
            }
            it.remove();
            if (isOblique) {
                countOblique--;
            } else {
                count2d--;
            }
            evictEntry(k, oldest.getValue());
            over--;
        }

        // Priority 2: evict any remaining non-drawn oldest LRU tiles.
        if (over > 0) {
            it = textures.iterator();
            while (over > 0 && it.hasNext()) {
                final Map.Entry<TileCacheKey, TileTexture> oldest = it.next();
                final TileCacheKey k = oldest.getKey();
                if (drawnThisFrame.contains(k) || drawnLastFrame.contains(k)) {
                    continue;
                }
                it.remove();
                evictEntry(k, oldest.getValue());
                over--;
            }
        }

        // Priority 3: hard cap emergency eviction.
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
                final Map.Entry<TileCacheKey, TileTexture> oldest = it.next();
                it.remove();
                evictEntry(oldest.getKey(), oldest.getValue());
                over--;
            }
        }
    }

    private void evictEntry(final TileCacheKey key, final TileTexture entry) {
        if (key.kind() == TileCacheKey.Kind.OBLIQUE_25D) {
            residentObliqueCount = Math.max(0, residentObliqueCount - 1);
        } else {
            resident2dCount = Math.max(0, resident2dCount - 1);
        }
        residentHierarchy.onRemoved(key);
        recycleOrCloseTexture(entry.texture);
        // Nothing holds this tile's pixels any more, so its plane must stop refreshing it
        // and go back to composing it in full when bind() next asks for it.
        uploadBus.notifyTileEvicted(key);
    }

    private void recycleOrCloseTexture(final MutableTexture texture) {
        if (freeTextures.size() < MAX_FREE_TEXTURES) {
            freeTextures.addLast(texture);
        } else {
            texture.close();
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
            uploadBus.notifyTileEvicted(oldest);
            over--;
        }
    }

    /**
     * Binds the tile's texture for drawing; returns false (and requests it through
     * {@link #request}) if not yet cached.
     */
    public boolean bind(final TileCacheKey key) {
        return bind(key, false);
    }

    /**
     * Binds {@code key}'s texture for drawing with either {@code NEAREST} ({@code linear=false})
     * or {@code LINEAR} ({@code linear=true}) filtering; requests the tile if not yet resident.
     */
    public boolean bind(final TileCacheKey key, final boolean linear) {
        TileCacheKey.requireSupported(key);
        if (!bindIfResident(key, linear)) {
            request(key);
            return false;
        }
        return true;
    }

    /**
     * Requests the exact tile behind a missing or incomplete slot - the miss branch of
     * {@link #bind}. The shared bus routes the key to the plane whose {@code owns(key)} matches.
     * A real tile tracked as composing to zero alpha is only probed: it has no texture to
     * upload and nothing new to compose until a capture event reaches it.
     */
    public void request(final TileCacheKey key) {
        final TileCacheKey supported = TileCacheKey.requireSupported(key);
        final TileKey key2d = supported.kind() == TileCacheKey.Kind.WORLD_2D
            ? (TileKey) supported
            : null;
        if (key2d != null && emptyRealTiles.get(key2d) != null) {
            emptyProbedThisFrame.add(key2d);
        } else {
            uploadBus.requestTile(supported);
        }
    }

    /** Read-only: whether {@code key} has a GPU texture, without touching the LRU order. */
    @Override
    public boolean resident(final TileKey key) {
        return isResident(key);
    }

    /** Plane-agnostic residency probe for any {@link TileCacheKey} (2D or 2.5D). */
    public boolean isResident(final TileCacheKey key) {
        return textures.containsKey(key);
    }

    /** Whether any finer tile beneath {@code key} currently has a resident GPU texture. */
    @Override
    public boolean hasResidentDescendants(final TileKey key) {
        return hasResidentDescendantsFor(key);
    }

    /** Plane-agnostic descendant residency probe for any {@link TileCacheKey}. */
    public boolean hasResidentDescendantsFor(final TileCacheKey key) {
        return residentHierarchy.hasResidentDescendants(key);
    }

    /**
     * Read-only: resident and fully composed - every region the tile covers made it into the
     * texture - so the planner can draw it without a stand-in. Predicted tiles complete
     * naturally because their updates are always full-tile.
     */
    @Override
    public boolean complete(final TileKey key) {
        return isComplete(key);
    }

    /** Plane-agnostic completeness probe for any {@link TileCacheKey}. */
    public boolean isComplete(final TileCacheKey key) {
        final TileTexture entry = textures.peek(key);
        return entry != null && entry.coverage.isComplete();
    }

    /** Zero-allocation {@link FramePlanner.TextureLookup} view for any {@link TileCacheKey} plane. */
    @SuppressWarnings("unchecked")
    public <K extends TileCacheKey> FramePlanner.TextureLookup<K> lookupView() {
        return (FramePlanner.TextureLookup<K>) planeLookupView;
    }

    /**
     * Binds a tile that is already resident, without requesting it when absent. Unlike
     * {@link #bind}, a miss is silent and leaves the manager untouched; a hit still counts as
     * a use, so the tile moves to the fresh end of the LRU exactly like a directly drawn one.
     */
    private boolean bindIfResident(final TileCacheKey key, final boolean linear) {
        final TileTexture entry = textures.get(key);
        if (entry == null) {
            return false;
        }
        drawnThisFrame.add(key);
        markPlaneUsed(key);
        if (linear) {
            entry.texture.bindLinear();
        } else {
            entry.texture.bind();
        }
        return true;
    }

    private void markPlaneUsed(final TileCacheKey key) {
        if (key.kind() == TileCacheKey.Kind.OBLIQUE_25D) {
            usedObliqueThisFrame = true;
        } else {
            used2dThisFrame = true;
        }
    }

    /** Render thread, session end: drop every cached tile texture. */
    public void releaseAll() {
        assert RenderSystem.isOnRenderThread() : "TileTextureManager.releaseAll() must run on the render thread";
        final Iterator<Map.Entry<TileCacheKey, TileTexture>> it = textures.iterator();
        while (it.hasNext()) {
            final Map.Entry<TileCacheKey, TileTexture> entry = it.next();
            entry.getValue().texture.close();
            uploadBus.notifyTileEvicted(entry.getKey());
            it.remove();
        }
        textures.clear();
        resident2dCount = 0;
        residentObliqueCount = 0;
        while (!freeTextures.isEmpty()) {
            freeTextures.pollFirst().close();
        }
        residentHierarchy.clear();
        for (final TileKey emptyKey : emptyRealTiles.keySet()) {
            uploadBus.notifyTileEvicted(emptyKey);
        }
        emptyRealTiles.clear();
        drawnThisFrame.clear();
        drawnLastFrame.clear();
        emptyProbedThisFrame.clear();
        emptyProbedLastFrame.clear();
        used2dThisFrame = false;
        used2dLastFrame = false;
        usedObliqueThisFrame = false;
        usedObliqueLastFrame = false;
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
        final Iterator<Map.Entry<TileCacheKey, TileTexture>> it = textures.iterator();
        int released = 0;
        while (it.hasNext()) {
            final Map.Entry<TileCacheKey, TileTexture> entry = it.next();
            final TileCacheKey key = entry.getKey();
            if (key instanceof TileKey && PredictedTileKeys.isPredicted((TileKey) key)) {
                entry.getValue().texture.close();
                it.remove();
                resident2dCount = Math.max(0, resident2dCount - 1);
                residentHierarchy.onRemoved(key);
                uploadBus.notifyTileEvicted(key);
                released++;
            }
        }
        if (released > 0) {
            ConfluxMapMod.LOGGER.info("TileTextureManager: released {} predicted tile textures", released);
        }
        drawnThisFrame.removeIf(k -> k instanceof TileKey && PredictedTileKeys.isPredicted((TileKey) k));
        drawnLastFrame.removeIf(k -> k instanceof TileKey && PredictedTileKeys.isPredicted((TileKey) k));
    }

    /** Render thread: drops only 2.5D oblique base textures, leaving 2D tiles untouched. */
    public void releaseOblique() {
        assert RenderSystem.isOnRenderThread() : "TileTextureManager.releaseOblique() must run on the render thread";
        final Iterator<Map.Entry<TileCacheKey, TileTexture>> it = textures.iterator();
        while (it.hasNext()) {
            final Map.Entry<TileCacheKey, TileTexture> entry = it.next();
            final TileCacheKey key = entry.getKey();
            if (key.kind() == TileCacheKey.Kind.OBLIQUE_25D) {
                entry.getValue().texture.close();
                it.remove();
                residentObliqueCount = Math.max(0, residentObliqueCount - 1);
                residentHierarchy.onRemoved(key);
                uploadBus.notifyTileEvicted(key);
            }
        }
        drawnThisFrame.removeIf(k -> k.kind() == TileCacheKey.Kind.OBLIQUE_25D);
        drawnLastFrame.removeIf(k -> k.kind() == TileCacheKey.Kind.OBLIQUE_25D);
    }

    /** Test-support only: snapshot of the 2D keys with a resident GPU texture (monitor-guarded). */
    public synchronized Set<TileKey> residentTexturesForTest() {
        final Set<TileKey> out = new HashSet<>();
        for (final TileCacheKey key : textures.keySet()) {
            if (key instanceof TileKey) {
                out.add((TileKey) key);
            }
        }
        return out;
    }

    /** Test-support only: snapshot of all resident keys, 2D and 2.5D (monitor-guarded). */
    public synchronized Set<TileCacheKey> residentAllTexturesForTest() {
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
        final Iterator<Map.Entry<TileCacheKey, TileTexture>> it = textures.iterator();
        int released = 0;
        while (it.hasNext()) {
            final Map.Entry<TileCacheKey, TileTexture> entry = it.next();
            if (entry.getKey().lod() > 0) {
                entry.getValue().texture.close();
                if (entry.getKey().kind() == TileCacheKey.Kind.OBLIQUE_25D) {
                    residentObliqueCount = Math.max(0, residentObliqueCount - 1);
                } else {
                    resident2dCount = Math.max(0, resident2dCount - 1);
                }
                it.remove();
                residentHierarchy.onRemoved(entry.getKey());
                uploadBus.notifyTileEvicted(entry.getKey());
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
