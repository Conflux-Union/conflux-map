package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.cache.RegionCacheService;
import cn.net.rms.confluxmap.core.color.BiomeColorPalette;
import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.color.LightTint;
import cn.net.rms.confluxmap.core.color.MapColorStyle;
import cn.net.rms.confluxmap.core.color.ShadingPipeline;
import cn.net.rms.confluxmap.core.color.XaeroMapStyle;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.predict.PredictedTileKeys;
import cn.net.rms.confluxmap.core.store.ColumnStore;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.BiomeTileKeys;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.core.util.TileMath;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * The real plane's compose machinery (§3.8): the three composeTile paths, the LOD
 * downsample/stitch pipeline, the incremental {@link DirtyWork} payload, the capture events'
 * consumer computation, and the demand-free direct compose path behind the facade's
 * {@code snapshotTile}. Scheduling stays in the facade {@code TileService} (the Task 2.8
 * pattern); {@link #compose} joins the shared scheduling mechanism at the 3.4 cutover.
 */
public final class RealTileSource implements TileSource {
    private static final ThreadLocal<ComposeScratch> COMPOSE_SCRATCH =
        ThreadLocal.withInitial(ComposeScratch::new);

    private final MapWorldService mapWorlds;
    private final ConfluxConfig config;
    private final DaylightModel daylightModel;
    /** The admission order the pyramid's scheduler dispatches this plane through. */
    private AdmissionPolicy admission;
    /**
     * Per-key parked incremental payloads from capture events (the {@code staleRealCoverageTiles}
     * precedent): {@code TilePyramid.markStale} carries no payload, so the capture path parks the
     * computed {@link DirtyWork} here and {@link #compose} pops it into {@link TileNode#pendingWork}
     * at compose start - the R25 shape, where the compose's inputs are read once. Guarded by its
     * own monitor; cleared with the session.
     */
    private final Map<TileKey, DirtyWork> parkedWork = new HashMap<>();

    public RealTileSource(
        final MapWorldService mapWorlds,
        final MapExecutors executors,
        final ConfluxConfig config,
        final DaylightModel daylightModel,
        final Supplier<RegionCacheService> regionCache
    ) {
        this.mapWorlds = mapWorlds;
        this.config = config;
        this.daylightModel = daylightModel;
        // The facade owns the worker dispatch and the backing-region await, so the executors
        // and the late-bound regionCache supplier of the fixed construction contract have no
        // 3.2 reader; store them when a consumer exists.
    }

    /** Binds the admission policy the pyramid's scheduler dispatches this plane through. */
    public void bindAdmission(final RealAdmission bound) {
        this.admission = bound;
    }

    /**
     * Parks one capture event's incremental payload for {@code key}, merging with any earlier
     * parked work for the same tile ({@link DirtyWork#merge} keeps the legacy semantics: a full
     * payload merged with anything stays full). Called only for keys with a node.
     */
    public void parkIncremental(final TileKey key, final DirtyWork work) {
        synchronized (parkedWork) {
            final DirtyWork existing = parkedWork.get(key);
            parkedWork.put(key, existing == null ? work : DirtyWork.merge(existing, work));
        }
    }

    /** Session clear: the parked payloads die with the nodes they serve. */
    public void resetIncremental() {
        synchronized (parkedWork) {
            parkedWork.clear();
        }
    }

    /** Worker thread, compose start: takes the tile's parked payload, if a capture left one. */
    private DirtyWork popIncremental(final TileKey key) {
        synchronized (parkedWork) {
            return parkedWork.remove(key);
        }
    }

    /**
     * The real plane composes every non-predicted key of the current session - the identity
     * gate the facade's requestTile and eviction callback already apply.
     */
    @Override
    public boolean serves(final TileKey key) {
        if (PredictedTileKeys.isPredicted(key)) {
            return false;
        }
        final MapWorld world = mapWorlds.current();
        return world != null
            && key.world().equals(world.session().world())
            && key.dimension().equals(world.session().dimension());
    }

    /**
     * The real plane's source-side freshness: the node's key still belongs to the current
     * session. Presentation-input staleness is the pyramid's epoch comparison; the real plane
     * keeps no source-side stale set until the 3.4 cutover parks capture payloads.
     */
    @Override
    public boolean isCurrent(final TileNode node) {
        return serves(node.key);
    }

    /**
     * The pyramid-driven compose. The parked incremental payload, if a capture left one, rides
     * {@link TileNode#pendingWork} from here on - commit reads it as the incremental flag and
     * clears it on the incremental path (the I1 drop-and-refetch). Without one the tile
     * recomposes in full for the current session.
     */
    @Override
    public TileUpdate compose(final TileNode node) {
        final DirtyWork parked = popIncremental(node.key);
        node.pendingWork = parked;
        return composeTile(node.key, parked != null ? parked : DirtyWork.full(currentSessionToken()));
    }

    private long currentSessionToken() {
        final MapWorld world = mapWorlds.current();
        return world == null ? 0L : world.session().token();
    }

    /** The admission order bound by {@link #bindAdmission}; the scheduler caches it at attach. */
    @Override
    public AdmissionPolicy admission() {
        return admission;
    }

    /**
     * Computes the tiles a newly stored chunk invalidates, at every LOD and across the
     * symmetric one-pixel relief stencil (edge-adjacent tiles included, interior chunks
     * claim exactly one tile per LOD). Hands each affected {@code (key, work)} pair to
     * {@code sink} - the facade's queue entry - and collects the LOD's covering real tile
     * into {@code coverage} for the real-coverage notification.
     */
    public void markChunkConsumers(
        final SessionGuard.Session session,
        final DimensionId dimensionId,
        final MapLayer layer,
        final int chunkX,
        final int chunkZ,
        final long token,
        final Set<TileKey> coverage,
        final BiConsumer<TileKey, DirtyWork> sink
    ) {
        final int regionX = Math.floorDiv(chunkX, RegionColumns.CHUNKS);
        final int regionZ = Math.floorDiv(chunkZ, RegionColumns.CHUNKS);
        final int localX = Math.floorMod(chunkX, RegionColumns.CHUNKS);
        final int localZ = Math.floorMod(chunkZ, RegionColumns.CHUNKS);
        final int minDx = localX == 0 ? -1 : 0;
        final int maxDx = localX == RegionColumns.CHUNKS - 1 ? 1 : 0;
        final int minDz = localZ == 0 ? -1 : 0;
        final int maxDz = localZ == RegionColumns.CHUNKS - 1 ? 1 : 0;
        for (int lod = 0; lod <= TileMath.MAX_LOD; lod++) {
            for (int dz = minDz; dz <= maxDz; dz++) {
                for (int dx = minDx; dx <= maxDx; dx++) {
                    sink.accept(
                        tileKey(session, dimensionId, layer, lod, regionX + dx, regionZ + dz),
                        DirtyWork.chunk(token, chunkX, chunkZ, regionX + dx, regionZ + dz)
                    );
                }
            }
            final TileKey center = tileKey(
                session, dimensionId, layer, lod, regionX, regionZ
            );
            sink.accept(
                BiomeTileKeys.toBiome(center),
                DirtyWork.chunk(token, chunkX, chunkZ, regionX, regionZ)
            );
            coverage.add(center);
        }
    }

    /**
     * Disk-cache counterpart of {@link #markChunkConsumers}: one merged region invalidates
     * its covering tile at every LOD plus the eight relief-consumer neighbors, with the same
     * {@code sink} and {@code coverage} contract.
     */
    public void markRegionConsumers(
        final SessionGuard.Session session,
        final DimensionId dimensionId,
        final MapLayer layer,
        final int regionX,
        final int regionZ,
        final long token,
        final Set<TileKey> coverage,
        final BiConsumer<TileKey, DirtyWork> sink
    ) {
        for (int lod = 0; lod <= TileMath.MAX_LOD; lod++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    sink.accept(
                        tileKey(session, dimensionId, layer, lod, regionX + dx, regionZ + dz),
                        DirtyWork.regions(token, regionX + dx, regionZ + dz)
                    );
                }
            }
            final TileKey center = tileKey(
                session, dimensionId, layer, lod, regionX, regionZ
            );
            sink.accept(BiomeTileKeys.toBiome(center), DirtyWork.regions(token, regionX, regionZ));
            coverage.add(center);
        }
    }

    private static TileKey tileKey(
        final SessionGuard.Session session,
        final DimensionId dimensionId,
        final MapLayer layer,
        final int lod,
        final int regionX,
        final int regionZ
    ) {
        return new TileKey(
            session.world(), dimensionId, layer.cacheId(), lod,
            Math.floorDiv(regionX, 1 << lod), Math.floorDiv(regionZ, 1 << lod)
        );
    }

    /**
     * Composes {@code key} under the live config and daylight state - the scheduling path's
     * entry, called by the facade at the moment it has picked the work.
     */
    public TileUpdate composeTile(final TileKey key, final DirtyWork work) {
        final DaylightModel.State lighting = daylightModel.state();
        return composeDirect(
            key, work,
            config.dynamicLighting,
            lighting.daylight(),
            lighting.gamma()
        );
    }

    /**
     * The demand-free direct compose path (the facade's {@code snapshotTile} worker body):
     * the caller has already awaited the key's persistent backing regions and runs this on a
     * worker with the lighting values it captured, so an arbitrarily large export composes
     * exactly the pixels it asked for.
     */
    public TileUpdate composeDirect(
        final TileKey key,
        final DirtyWork work,
        final boolean dynamicLighting,
        final float requestedDaylightFactor,
        final float gamma
    ) {
        final MapWorld world = mapWorlds.ifCurrent(work.token());
        if (world == null) {
            return null;
        }
        final boolean biomeMode = BiomeTileKeys.isBiome(key);
        final MapLayer layer = MapLayer.parse(BiomeTileKeys.realLayerId(key.layerId()));
        final MapColorStyle mapColorStyle = config.mapColorStyle;
        final int voidColor = config.voidColumnColor.argb();
        final XaeroMapStyle.Shadow xaeroShadow = XaeroMapStyle.shadowFor(key.dimension());
        final ColumnStore store = world.store(layer);
        // The roof view is block-accurate and lives around one almost-flat Y. Keep the shared,
        // symmetric local relief there, but omit the fixed Y=80 absolute-height wash that used to
        // turn the whole bedrock roof pale.
        final boolean applyAbsoluteHeight = layer.type() != MapLayer.Type.NETHER_CEILING;
        // Dynamic daylight only touches SURFACE. NETHER_CEILING has no sky cycle, but its static
        // per-column block light is applied separately below from ChunkSnapshot#light.
        final boolean applyDaylight = !biomeMode
            && layer.type() == MapLayer.Type.SURFACE
            && dynamicLighting;
        final float daylightFactor = applyDaylight ? requestedDaylightFactor : 1f;
        // SURFACE tiles always carry their re-light inputs, even with dynamic lighting off
        // (compose then leaves pixels undarkened, which is exactly "composed at factor 1.0"),
        // so toggling the setting on relights already-uploaded tiles instead of stranding them.
        final boolean carriesLight = !biomeMode && layer.type() == MapLayer.Type.SURFACE;
        // Only the sub-rects actually composed from in-memory regions are claimed; the
        // texture cache preserves its previous pixels everywhere else, so a recompose can
        // never erase a quadrant whose backing region was evicted to disk in the meantime.
        final List<TileUpdate.Rect> changed = new ArrayList<>();
        final int[] pixels;
        final byte[] lightPlane;
        TileUpdate.Rect payloadBounds = null;
        if (key.lod() == 0) {
            final TileUpdate.Rect dirtyRect = work.lod0Rect() == null
                ? DirtyWork.FULL_RECT
                : work.lod0Rect();
            final boolean packedPatch = work.lod0Rect() != null;
            final ComposeScratch scratch = COMPOSE_SCRATCH.get();
            final int[] composedPixels = packedPatch
                ? scratch.outputPixels
                : new int[RegionColumns.SIZE * RegionColumns.SIZE];
            final byte[] composedLight = carriesLight
                ? (packedPatch
                    ? scratch.outputLight
                    : new byte[RegionColumns.SIZE * RegionColumns.SIZE])
                : null;
            composeLod0(
                store, key.tileX(), key.tileZ(), biomeMode, applyAbsoluteHeight,
                layer.type(), applyDaylight, daylightFactor, gamma, composedLight,
                mapColorStyle, xaeroShadow, voidColor, dirtyRect, composedPixels
            );
            if (store.region(key.tileX(), key.tileZ()) != null) {
                changed.add(dirtyRect);
            }
            if (packedPatch && !changed.isEmpty()) {
                pixels = packRect(composedPixels, dirtyRect);
                lightPlane = composedLight == null ? null : packRect(composedLight, dirtyRect);
                payloadBounds = dirtyRect;
            } else {
                pixels = composedPixels;
                lightPlane = composedLight;
            }
        } else {
            lightPlane = carriesLight
                ? new byte[RegionColumns.SIZE * RegionColumns.SIZE]
                : null;
            pixels = composeLodN(
                store, key, biomeMode, applyAbsoluteHeight,
                layer.type(), applyDaylight, daylightFactor, gamma, lightPlane, changed,
                mapColorStyle, xaeroShadow, voidColor, work.regions()
            );
        }
        final TileUpdate.Relight relight = lightPlane == null
            ? null
            : new TileUpdate.Relight(daylightFactor, gamma, lightPlane, mapColorStyle);
        return payloadBounds == null
            ? new TileUpdate(key, pixels, List.copyOf(changed), relight)
            : TileUpdate.patch(key, pixels, payloadBounds, relight);
    }

    /**
     * One LOD-0 region (256x256 blocks, 1 pixel/block), fully transparent where untouched.
     * {@code outLight}, when non-null, receives the region's per-pixel block-light plane
     * (zeros where untouched) for the tile's {@link TileUpdate.Relight}.
     */
    private static void composeLod0(
        final ColumnStore store,
        final int regionX,
        final int regionZ,
        final boolean biomeMode,
        final boolean applyAbsoluteHeight,
        final MapLayer.Type layerType,
        final boolean applyDaylight,
        final float daylightFactor,
        final float gamma,
        final byte[] outLight,
        final MapColorStyle mapColorStyle,
        final XaeroMapStyle.Shadow xaeroShadow,
        final int voidColor,
        final TileUpdate.Rect dirtyRect,
        final int[] pixels
    ) {
        final RegionColumns region = store.region(regionX, regionZ);
        if (region != null) {
            final RegionNeighborhood neighborhood = new RegionNeighborhood(
                region,
                store.region(regionX, regionZ - 1),
                store.region(regionX + 1, regionZ - 1),
                store.region(regionX + 1, regionZ),
                store.region(regionX + 1, regionZ + 1),
                store.region(regionX, regionZ + 1),
                store.region(regionX - 1, regionZ + 1),
                store.region(regionX - 1, regionZ),
                store.region(regionX - 1, regionZ - 1)
            );
            composeRegion(
                neighborhood, pixels,
                biomeMode, applyAbsoluteHeight, layerType,
                applyDaylight, daylightFactor, gamma, outLight, mapColorStyle, xaeroShadow,
                voidColor, dirtyRect
            );
        }
    }

    /**
     * A LOD-{@code key.lod()} tile covers {@code 2^lod x 2^lod} LOD-0 regions. Each
     * affected covered region is composed exactly as at LOD0 (reusing {@link #composeLod0}, so
     * cross-region slope shading at every LOD-0 boundary - including ones that fall
     * inside this LOD's tile, not just at its own edges - stays correct), then
     * box-averaged down by {@code 2^lod} (via repeated 2x2 alpha-weighted {@link Argb#average4Weighted}
     * passes, i.e. a small mipmap chain, so a region that is only partly explored downsamples to a
     * clean translucent value instead of darkening toward black) and stitched into its quadrant
     * of the 256x256 output. A full request visits every covered region; an incremental request
     * visits only its merged dirty-region set. Regions not in memory are skipped AND left out of
     * {@code outChanged}, so the texture cache preserves those quadrants.
     */
    private static int[] composeLodN(
        final ColumnStore store,
        final TileKey key,
        final boolean biomeMode,
        final boolean applyAbsoluteHeight,
        final MapLayer.Type layerType,
        final boolean applyDaylight,
        final float daylightFactor,
        final float gamma,
        final byte[] outLight,
        final List<TileUpdate.Rect> outChanged,
        final MapColorStyle mapColorStyle,
        final XaeroMapStyle.Shadow xaeroShadow,
        final int voidColor,
        final Set<Long> dirtyRegions
    ) {
        final int lod = key.lod();
        final int size = RegionColumns.SIZE;
        final int regionsPerSide = 1 << lod;
        final int subSize = size >> lod;
        final int baseRegionX = key.tileX() << lod;
        final int baseRegionZ = key.tileZ() << lod;
        final int[] outPixels = new int[size * size];
        final ComposeScratch scratch = COMPOSE_SCRATCH.get();
        for (int dz = 0; dz < regionsPerSide; dz++) {
            for (int dx = 0; dx < regionsPerSide; dx++) {
                final int regionX = baseRegionX + dx;
                final int regionZ = baseRegionZ + dz;
                if (dirtyRegions != null
                    && !dirtyRegions.contains(DirtyWork.regionKey(regionX, regionZ))) {
                    continue;
                }
                if (store.region(regionX, regionZ) == null) {
                    continue;
                }
                final byte[] fullLight = outLight == null ? null : scratch.outputLight;
                final int[] full = scratch.outputPixels;
                composeLod0(
                    store, regionX, regionZ, biomeMode, applyAbsoluteHeight,
                    layerType, applyDaylight, daylightFactor, gamma, fullLight,
                    mapColorStyle, xaeroShadow, voidColor, DirtyWork.FULL_RECT, full
                );
                final int[] downsampled = downsample(full, size, lod, scratch);
                stitch(downsampled, subSize, outPixels, dx * subSize, dz * subSize);
                if (outLight != null) {
                    stitchLight(downsampleLight(fullLight, size, lod, scratch), subSize, outLight, dx * subSize, dz * subSize);
                }
                outChanged.add(new TileUpdate.Rect(dx * subSize, dz * subSize, subSize, subSize));
            }
        }
        return outPixels;
    }

    /**
     * Repeated 2x2 box-average halving, {@code steps} times: {@code size -> size >> steps}.
     *
     * <p><b>Memory contract:</b> When {@code steps > 0}, the returned array is a borrowed
     * worker-local scratch buffer ({@code downsampleA} or {@code downsampleB}) of fixed capacity
     * {@code PIXELS / 4} (16384). Only the first {@code (size >> steps)^2} elements are valid.
     * Callers must consume the contents immediately (e.g. via {@link #stitch}) and must never
     * retain the array reference or use {@code array.length} as dimensions.
     */
    private static int[] downsample(final int[] src, final int size, final int steps, final ComposeScratch scratch) {
        if (steps <= 0) {
            return src;
        }
        int[] current = src;
        int currentSize = size;
        for (int step = 0; step < steps; step++) {
            final int nextSize = currentSize / 2;
            final int[] next = (step % 2 == 0) ? scratch.downsampleA : scratch.downsampleB;
            for (int z = 0; z < nextSize; z++) {
                final int z0 = z * 2;
                final int z1 = z0 + 1;
                for (int x = 0; x < nextSize; x++) {
                    final int x0 = x * 2;
                    final int x1 = x0 + 1;
                    next[z * nextSize + x] = Argb.average4Weighted(
                        current[z0 * currentSize + x0], current[z0 * currentSize + x1],
                        current[z1 * currentSize + x0], current[z1 * currentSize + x1]
                    );
                }
            }
            current = next;
            currentSize = nextSize;
        }
        return current;
    }

    /** Copies a {@code blockSize x blockSize} block into the 256x256 {@code out} at pixel offset (offsetX, offsetZ). */
    private static void stitch(final int[] block, final int blockSize, final int[] out, final int offsetX, final int offsetZ) {
        final int outSize = RegionColumns.SIZE;
        for (int z = 0; z < blockSize; z++) {
            System.arraycopy(block, z * blockSize, out, (offsetZ + z) * outSize + offsetX, blockSize);
        }
    }

    /**
     * Block-light counterpart of {@link #downsample}: repeated rounded 2x2 averaging of the
     * 0-15 levels. A plain average (no alpha weighting) is enough here - the levels only
     * steer how strongly a re-light darkens each pixel, and at coarse LODs a torch is a
     * sub-pixel detail either way.
     *
     * <p><b>Memory contract:</b> Follows the same scratch-buffer pooling rules as {@link #downsample}.
     * Block light levels are canonically in the range {@code 0..15}; {@code & 0xFF} defensively prevents
     * negative sign extension if signed bytes are manipulated.
     */
    private static byte[] downsampleLight(final byte[] src, final int size, final int steps, final ComposeScratch scratch) {
        if (steps <= 0) {
            return src;
        }
        byte[] current = src;
        int currentSize = size;
        for (int step = 0; step < steps; step++) {
            final int nextSize = currentSize / 2;
            final byte[] next = (step % 2 == 0) ? scratch.downsampleLightA : scratch.downsampleLightB;
            for (int z = 0; z < nextSize; z++) {
                final int z0 = z * 2;
                final int z1 = z0 + 1;
                for (int x = 0; x < nextSize; x++) {
                    final int x0 = x * 2;
                    final int x1 = x0 + 1;
                    final int sum = (current[z0 * currentSize + x0] & 0xFF) + (current[z0 * currentSize + x1] & 0xFF)
                        + (current[z1 * currentSize + x0] & 0xFF) + (current[z1 * currentSize + x1] & 0xFF);
                    next[z * nextSize + x] = (byte) ((sum + 2) >> 2);
                }
            }
            current = next;
            currentSize = nextSize;
        }
        return current;
    }

    private static void stitchLight(final byte[] block, final int blockSize, final byte[] out, final int offsetX, final int offsetZ) {
        final int outSize = RegionColumns.SIZE;
        for (int z = 0; z < blockSize; z++) {
            System.arraycopy(block, z * blockSize, out, (offsetZ + z) * outSize + offsetX, blockSize);
        }
    }

    private static int[] packRect(final int[] source, final TileUpdate.Rect rect) {
        final int[] packed = new int[rect.width() * rect.height()];
        for (int row = 0; row < rect.height(); row++) {
            System.arraycopy(
                source,
                (rect.y() + row) * RegionColumns.SIZE + rect.x(),
                packed,
                row * rect.width(),
                rect.width()
            );
        }
        return packed;
    }

    private static byte[] packRect(final byte[] source, final TileUpdate.Rect rect) {
        final byte[] packed = new byte[rect.width() * rect.height()];
        for (int row = 0; row < rect.height(); row++) {
            System.arraycopy(
                source,
                (rect.y() + row) * RegionColumns.SIZE + rect.x(),
                packed,
                row * rect.width(),
                rect.width()
            );
        }
        return packed;
    }

    private static void composeRegion(
        final RegionNeighborhood neighborhood,
        final int[] outPixels,
        final boolean biomeMode,
        final boolean applyAbsoluteHeight,
        final MapLayer.Type layerType,
        final boolean applyDaylight,
        final float daylightFactor,
        final float gamma,
        final byte[] outLight,
        final MapColorStyle mapColorStyle,
        final XaeroMapStyle.Shadow xaeroShadow,
        final int voidColor,
        final TileUpdate.Rect dirtyRect
    ) {
        final int size = RegionColumns.SIZE;
        final ComposeScratch scratch = COMPOSE_SCRATCH.get();
        final short[] surfaceY = scratch.surfaceY;
        final String[] biomeId = scratch.biomeId;
        final byte[] fluidDepth = scratch.fluidDepth;
        final int[] baseArgb = scratch.baseArgb;
        final int[] xaeroBaseArgb = scratch.xaeroBaseArgb;
        final int[] tintArgb = scratch.tintArgb;
        final int[] overlayArgb = scratch.overlayArgb;
        final int[] xaeroOverlayArgb = scratch.xaeroOverlayArgb;
        final byte[] kind = scratch.kind;
        final byte[] light = scratch.light;
        final int firstSourceRow = Math.max(0, dirtyRect.y() - 1);
        final int lastSourceRow = Math.min(size, dirtyRect.y() + dirtyRect.height() + 1);
        neighborhood.center().copyRowsAtSameOffset(
            firstSourceRow, lastSourceRow - firstSourceRow,
            surfaceY, biomeId, fluidDepth,
            baseArgb, xaeroBaseArgb, tintArgb, overlayArgb, xaeroOverlayArgb, kind, light
        );
        if (outLight != null) {
            for (int z = dirtyRect.y(); z < dirtyRect.y() + dirtyRect.height(); z++) {
                final int offset = z * size + dirtyRect.x();
                System.arraycopy(light, offset, outLight, offset, dirtyRect.width());
            }
        }

        for (int z = dirtyRect.y(); z < dirtyRect.y() + dirtyRect.height(); z++) {
            for (int x = dirtyRect.x(); x < dirtyRect.x() + dirtyRect.width(); x++) {
                final int idx = z * size + x;
                final byte k = kind[idx];
                if (k == SurfaceKind.UNKNOWN.ordinal()) {
                    outPixels[idx] = Argb.TRANSPARENT;
                    continue;
                }
                if (k == SurfaceKind.VOID.ordinal()) {
                    outPixels[idx] = voidColor;
                    continue;
                }
                if (biomeMode) {
                    outPixels[idx] = BiomeColorPalette.color(biomeId[idx]);
                    continue;
                }
                if (mapColorStyle == MapColorStyle.XAERO) {
                    outPixels[idx] = composeXaeroColumn(
                        x, z, surfaceY, fluidDepth, kind, xaeroBaseArgb, tintArgb, xaeroOverlayArgb,
                        neighborhood, xaeroShadow, layerType,
                        applyDaylight, daylightFactor, gamma, light[idx]
                    );
                    continue;
                }
                final double surfaceHeightShade = applyAbsoluteHeight
                    ? ShadingPipeline.detailedHeightShade(surfaceY[idx], ShadingPipeline.REFERENCE_HEIGHT)
                    : 0.0;
                final double surfaceRelief = reliefMultiplier(
                    x, z, false, surfaceY, fluidDepth, kind, neighborhood
                );
                final int shadedBase = ShadingPipeline.applyBrightnessMultiplier(
                    ShadingPipeline.applyShade(Argb.multiply(baseArgb[idx], tintArgb[idx]), surfaceHeightShade),
                    surfaceRelief
                );
                final boolean waterOrIce = k == SurfaceKind.WATER.ordinal() || k == SurfaceKind.ICE.ordinal();
                final int floorY = surfaceY[idx] - (fluidDepth[idx] & 0xFF);
                final double overlayHeightShade = waterOrIce && applyAbsoluteHeight
                    ? ShadingPipeline.detailedHeightShade(floorY, ShadingPipeline.REFERENCE_HEIGHT)
                    : surfaceHeightShade;
                final double overlayRelief = waterOrIce
                    ? reliefMultiplier(x, z, true, surfaceY, fluidDepth, kind, neighborhood)
                    : surfaceRelief;
                int shadedOverlay = overlayArgb[idx] == Argb.TRANSPARENT
                    ? Argb.TRANSPARENT
                    : ShadingPipeline.applyBrightnessMultiplier(
                        ShadingPipeline.applyShade(overlayArgb[idx], overlayHeightShade), overlayRelief
                    );
                if (waterOrIce && shadedOverlay != Argb.TRANSPARENT) {
                    shadedOverlay = ShadingPipeline.applyBrightnessMultiplier(
                        shadedOverlay, ShadingPipeline.seafloorBrightness(fluidDepth[idx] & 0xFF)
                    );
                }
                int composed = waterOrIce
                    ? ShadingPipeline.compositeOver(shadedBase, shadedOverlay)
                    : ShadingPipeline.compositeOver(shadedOverlay, shadedBase);
                if (applyDaylight) {
                    composed = ShadingPipeline.applyDaylight(
                        composed, daylightFactor, light[idx], gamma
                    );
                } else if (layerType == MapLayer.Type.NETHER_CEILING) {
                    composed = LightTint.applyBlockLightOverAmbient(
                        composed, light[idx] & 0xFF, true, gamma
                    );
                } else if (layerType == MapLayer.Type.END_SURFACE) {
                    // END_SURFACE snapshots keep raw colours (no daylight model covers the End),
                    // so the zero-sky-light curve - readability floor, warm tint, gamma - is
                    // multiplied in here. Applying it at composition, not capture, also relights
                    // every already-cached region the moment the fix ships.
                    composed = LightTint.applyBlockLightTint(
                        composed, light[idx] & 0xFF, false, gamma
                    );
                } else if (usesBakedLight(layerType)) {
                    composed = LightTint.applyGammaOverBakedLight(
                        composed,
                        light[idx] & 0xFF,
                        layerType.isNetherFloor(),
                        gamma
                    );
                }
                outPixels[idx] = composed;
            }
        }
    }

    private static int composeXaeroColumn(
        final int x,
        final int z,
        final short[] surfaceY,
        final byte[] fluidDepth,
        final byte[] kind,
        final int[] baseArgb,
        final int[] tintArgb,
        final int[] overlayArgb,
        final RegionNeighborhood neighborhood,
        final XaeroMapStyle.Shadow shadow,
        final MapLayer.Type layerType,
        final boolean applyDaylight,
        final float daylightFactor,
        final float gamma,
        final byte blockLight
    ) {
        final int idx = z * RegionColumns.SIZE + x;
        final boolean waterOrIce = kind[idx] == SurfaceKind.WATER.ordinal()
            || kind[idx] == SurfaceKind.ICE.ordinal();
        final int surface = surfaceY[idx];
        final int floor = surface - (fluidDepth[idx] & 0xFF);
        final int tintedBase = Argb.multiply(baseArgb[idx], tintArgb[idx]);
        final int composed;
        if (waterOrIce) {
            // Shoulders whose neighbour region is absent are filled from the axial
            // opposite (see reliefMultiplier) so the floor keeps its slope light.
            final int north =
                reliefHeight(x, z - 1, true, surfaceY, fluidDepth, kind, neighborhood);
            final int northWest =
                reliefHeight(x - 1, z - 1, true, surfaceY, fluidDepth, kind, neighborhood);
            final int south =
                reliefHeight(x, z + 1, true, surfaceY, fluidDepth, kind, neighborhood);
            final int southEast =
                reliefHeight(x + 1, z + 1, true, surfaceY, fluidDepth, kind, neighborhood);
            int shadedFloor = overlayArgb[idx] == Argb.TRANSPARENT
                ? Argb.TRANSPARENT
                : XaeroMapStyle.applyTerrain(
                    overlayArgb[idx], floor,
                    ShadingPipeline.filledShoulderWithSentinels(north, south, floor),
                    ShadingPipeline.filledShoulderWithSentinels(northWest, southEast, floor),
                    1, true, shadow
                );
            shadedFloor = ShadingPipeline.applyBrightnessMultiplier(
                shadedFloor, XaeroMapStyle.transparentFloorBrightness(fluidDepth[idx] & 0xFF)
            );
            composed = ShadingPipeline.compositeOver(tintedBase, shadedFloor);
        } else {
            final int north =
                reliefHeight(x, z - 1, false, surfaceY, fluidDepth, kind, neighborhood);
            final int northWest =
                reliefHeight(x - 1, z - 1, false, surfaceY, fluidDepth, kind, neighborhood);
            final int south =
                reliefHeight(x, z + 1, false, surfaceY, fluidDepth, kind, neighborhood);
            final int southEast =
                reliefHeight(x + 1, z + 1, false, surfaceY, fluidDepth, kind, neighborhood);
            final int shadedBase = XaeroMapStyle.applyTerrain(
                tintedBase, surface,
                ShadingPipeline.filledShoulderWithSentinels(north, south, surface),
                ShadingPipeline.filledShoulderWithSentinels(northWest, southEast, surface),
                1, true, shadow
            );
            composed = ShadingPipeline.compositeOver(overlayArgb[idx], shadedBase);
        }
        if (applyDaylight) {
            return Argb.scale(
                composed,
                ShadingPipeline.applyGamma(
                    XaeroMapStyle.daylightScale(daylightFactor, blockLight & 0xFF), gamma
                )
            );
        }
        if (layerType == MapLayer.Type.END_SURFACE) {
            // Same raw-colour contract as the Conflux branch above: the curve is applied here,
            // never baked into the snapshot, so the Xaero style darkens the End identically.
            return LightTint.applyBlockLightTint(composed, blockLight & 0xFF, false, gamma);
        }
        return usesBakedLight(layerType)
            ? LightTint.applyGammaOverBakedLight(
                composed,
                blockLight & 0xFF,
                layerType.isNetherFloor(),
                gamma
            )
            : composed;
    }

    private static boolean usesBakedLight(final MapLayer.Type layerType) {
        return layerType == MapLayer.Type.CAVE_AUTO
            || layerType == MapLayer.Type.CAVE_SLICE
            || layerType == MapLayer.Type.NETHER_CURRENT
            || layerType == MapLayer.Type.NETHER_SLICE;
    }

    private static double reliefMultiplier(
        final int x,
        final int z,
        final boolean bathymetry,
        final short[] localSurfaceY,
        final byte[] localFluidDepth,
        final byte[] localKind,
        final RegionNeighborhood neighborhood
    ) {
        final int centerHeight =
            reliefHeight(x, z, bathymetry, localSurfaceY, localFluidDepth, localKind, neighborhood);
        if (centerHeight == ShadingPipeline.NO_HEIGHT) {
            return 1.0;
        }
        // Region-edge columns lose shoulders to absent neighbour regions; filling them from
        // the axial opposite keeps slope shading alive to the last column instead of
        // collapsing the whole pixel flat (a one-texel bright band on region borders).
        final int litWest =
            reliefHeight(x - 1, z, bathymetry, localSurfaceY, localFluidDepth, localKind, neighborhood);
        final int litSouth =
            reliefHeight(x, z + 1, bathymetry, localSurfaceY, localFluidDepth, localKind, neighborhood);
        final int litDiagonal =
            reliefHeight(x - 1, z + 1, bathymetry, localSurfaceY, localFluidDepth, localKind, neighborhood);
        final int darkEast =
            reliefHeight(x + 1, z, bathymetry, localSurfaceY, localFluidDepth, localKind, neighborhood);
        final int darkNorth =
            reliefHeight(x, z - 1, bathymetry, localSurfaceY, localFluidDepth, localKind, neighborhood);
        final int darkDiagonal =
            reliefHeight(x + 1, z - 1, bathymetry, localSurfaceY, localFluidDepth, localKind, neighborhood);
        return ShadingPipeline.directionalReliefMultiplierWithSentinels(
            ShadingPipeline.filledShoulderWithSentinels(litWest, darkEast, centerHeight),
            ShadingPipeline.filledShoulderWithSentinels(litSouth, darkNorth, centerHeight),
            ShadingPipeline.filledShoulderWithSentinels(litDiagonal, darkDiagonal, centerHeight),
            ShadingPipeline.filledShoulderWithSentinels(darkEast, litWest, centerHeight),
            ShadingPipeline.filledShoulderWithSentinels(darkNorth, litSouth, centerHeight),
            ShadingPipeline.filledShoulderWithSentinels(darkDiagonal, litDiagonal, centerHeight),
            1
        );
    }

    private static int reliefHeight(
        final int x,
        final int z,
        final boolean bathymetry,
        final short[] localSurfaceY,
        final byte[] localFluidDepth,
        final byte[] localKind,
        final RegionNeighborhood neighborhood
    ) {
        if (x >= 0 && x < RegionColumns.SIZE && z >= 0 && z < RegionColumns.SIZE) {
            final int index = z * RegionColumns.SIZE + x;
            final short value = localSurfaceY[index];
            // Void/unknown columns never provide relief height, matching RegionColumns.reliefYAt
            // and surfaceYAt: legacy cached void columns still carry a fabricated pivot-relative
            // Y, which must shade as an absent neighbor rather than a fake cliff.
            final byte k = localKind[index];
            if (value == ChunkSnapshot.NO_SURFACE
                || k == SurfaceKind.UNKNOWN.ordinal()
                || k == SurfaceKind.VOID.ordinal()) {
                return ShadingPipeline.NO_HEIGHT;
            }
            if (!bathymetry
                || (k != SurfaceKind.WATER.ordinal()
                    && k != SurfaceKind.ICE.ordinal())) {
                return (int) value;
            }
            return (int) value - (localFluidDepth[index] & 0xFF);
        }
        final int regionDx = x < 0 ? -1 : x >= RegionColumns.SIZE ? 1 : 0;
        final int regionDz = z < 0 ? -1 : z >= RegionColumns.SIZE ? 1 : 0;
        final RegionColumns region = neighborhood.at(regionDx, regionDz);
        if (region == null) {
            return ShadingPipeline.NO_HEIGHT;
        }
        final int localX = Math.floorMod(x, RegionColumns.SIZE);
        final int localZ = Math.floorMod(z, RegionColumns.SIZE);
        final short value = region.reliefYAt(localX, localZ, bathymetry);
        return value == ChunkSnapshot.NO_SURFACE ? ShadingPipeline.NO_HEIGHT : (int) value;
    }

    private record RegionNeighborhood(
        RegionColumns center,
        RegionColumns north,
        RegionColumns northEast,
        RegionColumns east,
        RegionColumns southEast,
        RegionColumns south,
        RegionColumns southWest,
        RegionColumns west,
        RegionColumns northWest
    ) {
        RegionColumns at(final int dx, final int dz) {
            if (dx == 0 && dz == 0) {
                return center;
            }
            if (dx == 0 && dz < 0) {
                return north;
            }
            if (dx > 0 && dz < 0) {
                return northEast;
            }
            if (dx > 0 && dz == 0) {
                return east;
            }
            if (dx > 0) {
                return southEast;
            }
            if (dx == 0) {
                return south;
            }
            if (dz > 0) {
                return southWest;
            }
            if (dz == 0) {
                return west;
            }
            return northWest;
        }
    }

    /** Worker-local planes reused across compositions; no instance escapes into an upload. */
    private static final class ComposeScratch {
        private static final int PIXELS = RegionColumns.SIZE * RegionColumns.SIZE;

        final short[] surfaceY = new short[PIXELS];
        final String[] biomeId = new String[PIXELS];
        final byte[] fluidDepth = new byte[PIXELS];
        final int[] baseArgb = new int[PIXELS];
        final int[] xaeroBaseArgb = new int[PIXELS];
        final int[] tintArgb = new int[PIXELS];
        final int[] overlayArgb = new int[PIXELS];
        final int[] xaeroOverlayArgb = new int[PIXELS];
        final byte[] kind = new byte[PIXELS];
        final byte[] light = new byte[PIXELS];
        final int[] outputPixels = new int[PIXELS];
        final byte[] outputLight = new byte[PIXELS];

        final int[] downsampleA = new int[PIXELS / 4];
        final int[] downsampleB = new int[PIXELS / 4];
        final byte[] downsampleLightA = new byte[PIXELS / 4];
        final byte[] downsampleLightB = new byte[PIXELS / 4];
    }
}
