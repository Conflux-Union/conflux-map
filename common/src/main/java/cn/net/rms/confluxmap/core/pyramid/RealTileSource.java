package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.color.BiomeColorPalette;
import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.color.LightTint;
import cn.net.rms.confluxmap.core.color.MapColorStyle;
import cn.net.rms.confluxmap.core.color.ShadingPipeline;
import cn.net.rms.confluxmap.core.color.XaeroMapStyle;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.predict.PredictedTileKeys;
import cn.net.rms.confluxmap.core.store.ColumnStore;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.BiomeTileKeys;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.core.util.TileMath;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * Composes captured terrain and biome tiles, including incremental updates and snapshots.
 * The facade {@code TileService} and {@link TilePyramid} own demand and scheduling.
 */
public final class RealTileSource implements TileSource<TileKey> {
    private static final ThreadLocal<ComposeScratch> COMPOSE_SCRATCH =
        ThreadLocal.withInitial(ComposeScratch::new);

    private final RegionShadeCache shades = new RegionShadeCache();
    private final MapWorldService mapWorlds;
    private final ConfluxConfig config;
    private final DaylightModel daylightModel;
    /** The admission order the pyramid's scheduler dispatches this plane through. */
    private AdmissionPolicy<TileKey> admission;
    /**
     * Capture events park work here because {@code markStale} carries no payload.
     * Workers consume it once at compose start. Guarded by its own monitor.
     */
    private final Map<TileKey, DirtyWork> parkedWork = new HashMap<>();

    public RealTileSource(
        final MapWorldService mapWorlds,
        final ConfluxConfig config,
        final DaylightModel daylightModel
    ) {
        this.mapWorlds = mapWorlds;
        this.config = config;
        this.daylightModel = daylightModel;
    }

    /** Binds the admission policy the pyramid's scheduler dispatches this plane through. */
    public void bindAdmission(final RealAdmission bound) {
        this.admission = bound;
    }

    /**
     * Parks one capture event's incremental payload for {@code key}, merging with any earlier
     * parked work for the same tile ({@link DirtyWork#merge} semantics: a full
     * payload merged with anything stays full). Called only for keys with a node.
     */
    public void parkIncremental(final TileKey key, final DirtyWork work) {
        synchronized (parkedWork) {
            parkedWork.merge(key, work, DirtyWork::merge);
        }
    }

    /** Session clear: the parked payloads die with the nodes they serve. */
    public void resetIncremental() {
        shades.clear();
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
     * keeps no source-side stale set.
     */
    @Override
    public boolean isCurrent(final TileNode<TileKey> node) {
        return serves(node.key);
    }

    /**
     * The pyramid-driven compose. A node with a resident texture composes the parked incremental
     * payload a capture may have left, which rides {@link TileNode#pendingWork} into commit as
     * the incremental flag. A node without one accepts only full results (I1), so the parked
     * payload is discarded and the tile composes in full at once instead of an incremental pass
     * that commit drops and refetches.
     */
    @Override
    public TileUpdate compose(final TileNode<TileKey> node) {
        final DirtyWork parked = popIncremental(node.key);
        final DirtyWork work = node.gpu ? parked : null;
        node.pendingWork = work;
        return composeTile(node.key, work != null ? work : DirtyWork.full(currentSessionToken()));
    }

    private long currentSessionToken() {
        final MapWorld world = mapWorlds.current();
        return world == null ? 0L : world.session().token();
    }

    /** The admission order bound by {@link #bindAdmission}; the scheduler caches it at attach. */
    @Override
    public AdmissionPolicy<TileKey> admission() {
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
        final int regionX = TileMath.chunkToTile(chunkX);
        final int regionZ = TileMath.chunkToTile(chunkZ);
        final int localX = TileMath.chunkInTile(chunkX);
        final int localZ = TileMath.chunkInTile(chunkZ);
        final int minDx = localX == 0 ? -1 : 0;
        final int maxDx = localX == RegionColumns.CHUNKS - 1 ? 1 : 0;
        final int minDz = localZ == 0 ? -1 : 0;
        final int maxDz = localZ == RegionColumns.CHUNKS - 1 ? 1 : 0;
        final String layerId = layer.cacheId();
        final DirtyWork work = DirtyWork.chunk(token, chunkX, chunkZ, regionX, regionZ);
        for (int lod = 0; lod <= TileMath.MAX_LOD; lod++) {
            final TileKey center = tileKey(session, dimensionId, layerId, lod, regionX, regionZ);
            for (int dz = minDz; dz <= maxDz; dz++) {
                for (int dx = minDx; dx <= maxDx; dx++) {
                    if (dx == 0 && dz == 0) {
                        sink.accept(center, work);
                    } else {
                        sink.accept(
                            tileKey(session, dimensionId, layerId, lod, regionX + dx, regionZ + dz),
                            DirtyWork.chunk(token, chunkX, chunkZ, regionX + dx, regionZ + dz)
                        );
                    }
                }
            }
            sink.accept(BiomeTileKeys.toBiome(center), work);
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
        final String layerId = layer.cacheId();
        // Reuse the same 3x3 region claims at each LOD, in row-major order.
        final DirtyWork[] claims = new DirtyWork[9];
        for (int lod = 0; lod <= TileMath.MAX_LOD; lod++) {
            int index = 0;
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    final int x = regionX + dx;
                    final int z = regionZ + dz;
                    if (lod == 0) {
                        claims[index] = DirtyWork.regions(token, x, z);
                    }
                    sink.accept(tileKey(session, dimensionId, layerId, lod, x, z), claims[index++]);
                }
            }
            final TileKey center = tileKey(session, dimensionId, layerId, lod, regionX, regionZ);
            sink.accept(BiomeTileKeys.toBiome(center), claims[claims.length / 2]);
            coverage.add(center);
        }
    }

    private static TileKey tileKey(
        final SessionGuard.Session session,
        final DimensionId dimensionId,
        final String layerId,
        final int lod,
        final int regionX,
        final int regionZ
    ) {
        return new TileKey(
            session.world(), dimensionId, layerId, lod, regionX >> lod, regionZ >> lod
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
        final ColumnStore store = world.store(layer);
        // Keep block light even with daylight disabled, so a resident surface tile can be relit.
        final boolean carriesLight = !biomeMode && layer.type() == MapLayer.Type.SURFACE;
        final boolean applyDaylight = carriesLight && dynamicLighting;
        final ComposeSettings settings = new ComposeSettings(
            biomeMode, layer.cacheId(), layer.type(), config.mapColorStyle, XaeroMapStyle.shadowFor(key.dimension()),
            config.voidColumnColor.argb(), applyDaylight, applyDaylight ? requestedDaylightFactor : 1f, gamma
        );
        final RegionColumns region = key.lod() == 0 ? store.region(key.tileX(), key.tileZ()) : null;
        final TileUpdate.Rect patch = region == null ? null : work.lod0Rect();
        final TileUpdate.Rect bounds = patch == null ? DirtyWork.FULL_RECT : patch;
        final int[] pixels = new int[bounds.width() * bounds.height()];
        final byte[] light = carriesLight ? new byte[pixels.length] : null;
        final TileUpdate.Relight relight = carriesLight
            ? new TileUpdate.Relight(settings.daylightFactor, gamma, light, settings.style)
            : null;

        // Claim only resident regions. The texture cache preserves all other quadrants.
        final List<TileUpdate.Rect> changed;
        if (key.lod() != 0) {
            changed = composeLodN(store, key, settings, work.regions(), pixels, light);
        } else if (region == null) {
            changed = List.of();
        } else {
            composeRegion(store, region, settings, bounds, pixels, light, true);
            if (patch != null) {
                return TileUpdate.patch(key, pixels, patch, relight);
            }
            changed = List.of(bounds);
        }
        return TileUpdate.composed(key, pixels, changed, relight, work.regions() == null);
    }

    /** One consistent snapshot of rendering options for every region in the tile. */
    private record ComposeSettings(
        boolean biomeMode,
        String layerId,
        MapLayer.Type layerType,
        MapColorStyle style,
        XaeroMapStyle.Shadow shadow,
        int voidColor,
        boolean applyDaylight,
        float daylightFactor,
        float gamma
    ) {
    }

    /** Shade each resident region at full resolution to preserve relief across region seams. */
    private List<TileUpdate.Rect> composeLodN(
        final ColumnStore store,
        final TileKey key,
        final ComposeSettings settings,
        final Set<Long> dirtyRegions,
        final int[] outPixels,
        final byte[] outLight
    ) {
        final int lod = key.lod();
        final int regionsPerSide = 1 << lod;
        final int subSize = RegionColumns.SIZE >> lod;
        final boolean allowEviction = (dirtyRegions == null ? regionsPerSide * regionsPerSide : dirtyRegions.size())
            <= RegionShadeCache.CAPACITY;
        final int baseRegionX = key.tileX() << lod;
        final int baseRegionZ = key.tileZ() << lod;
        final List<TileUpdate.Rect> changed = new ArrayList<>();
        final ComposeScratch scratch = COMPOSE_SCRATCH.get();
        final int[] pixels = scratch.pixels;
        final byte[] light = outLight == null ? null : scratch.light;
        for (int dz = 0; dz < regionsPerSide; dz++) {
            for (int dx = 0; dx < regionsPerSide; dx++) {
                final int regionX = baseRegionX + dx;
                final int regionZ = baseRegionZ + dz;
                if (dirtyRegions != null
                    && !dirtyRegions.contains(DirtyWork.regionKey(regionX, regionZ))) {
                    continue;
                }
                final RegionColumns region = store.region(regionX, regionZ);
                if (region == null) {
                    continue;
                }
                composeRegion(store, region, settings, DirtyWork.FULL_RECT, pixels, light, allowEviction);
                downsampleInPlace(pixels, light, subSize);
                final TileUpdate.Rect rect = new TileUpdate.Rect(dx * subSize, dz * subSize, subSize, subSize);
                for (int row = 0; row < subSize; row++) {
                    final int dest = (rect.y() + row) * RegionColumns.SIZE + rect.x();
                    System.arraycopy(pixels, row * subSize, outPixels, dest, subSize);
                    if (light != null) {
                        System.arraycopy(light, row * subSize, outLight, dest, subSize);
                    }
                }
                changed.add(rect);
            }
        }
        return List.copyOf(changed);
    }

    /**
     * Each 2x2 block is read before writing its result at or behind its first source pixel.
     * Forward traversal therefore never overwrites unread data. Only worker scratch is compacted.
     * Round light at each level independently of the alpha-weighted color.
     */
    private static void downsampleInPlace(final int[] pixels, final byte[] light, final int targetSize) {
        for (int size = RegionColumns.SIZE; size > targetSize; size /= 2) {
            int dest = 0;
            for (int z = 0; z < size; z += 2) {
                for (int x = 0; x < size; x += 2) {
                    final int top = z * size + x;
                    final int bottom = top + size;
                    pixels[dest] = Argb.average4Weighted(
                        pixels[top], pixels[top + 1], pixels[bottom], pixels[bottom + 1]
                    );
                    if (light != null) {
                        final int sum = (light[top] & 0xFF) + (light[top + 1] & 0xFF)
                            + (light[bottom] & 0xFF) + (light[bottom + 1] & 0xFF);
                        light[dest] = (byte) ((sum + 2) >> 2);
                    }
                    dest++;
                }
            }
        }
    }

    /** Input indices remain region-relative. Output rows are packed directly into the requested bounds. */
    private void composeRegion(
        final ColumnStore store,
        final RegionColumns region,
        final ComposeSettings settings,
        final TileUpdate.Rect bounds,
        final int[] pixels,
        final byte[] light,
        final boolean allowEviction
    ) {
        final ComposeScratch scratch = COMPOSE_SCRATCH.get();
        final RegionColumns.TileRows rows = scratch.rows;
        if (settings.biomeMode) {
            region.copyBiomeRows(bounds.y(), bounds.height(), rows);
            composeBiomes(rows, bounds, pixels, settings.voidColor);
            return;
        }
        final RegionShadeCache.Neighborhood area = new RegionShadeCache.Neighborhood(
            settings.layerId, store, region
        );
        final boolean full = bounds.equals(DirtyWork.FULL_RECT);
        final RegionShadeCache.Style style = new RegionShadeCache.Style(
            settings.style, settings.shadow, settings.layerType, settings.voidColor
        );
        if (!full || !shades.load(area, style, rows, pixels)) {
            shadeTerrain(area, settings, bounds, pixels, scratch);
            if (full) {
                shades.save(area, style, rows, pixels, allowEviction);
            }
        }
        if (light != null) {
            for (int row = 0; row < bounds.height(); row++) {
                System.arraycopy(
                    rows.light, (bounds.y() + row) * RegionColumns.SIZE + bounds.x(),
                    light, row * bounds.width(), bounds.width()
                );
            }
        }
        if (isIdentityLighting(settings)) {
            return;
        }
        final int[] lighting = scratch.lighting(settings, pixels.length);
        int dest = 0;
        for (int z = bounds.y(); z < bounds.y() + bounds.height(); z++) {
            int idx = z * RegionColumns.SIZE + bounds.x();
            for (int x = 0; x < bounds.width(); x++, idx++, dest++) {
                if (rows.kind[idx] != SurfaceKind.UNKNOWN.ordinal() && rows.kind[idx] != SurfaceKind.VOID.ordinal()) {
                    pixels[dest] = lightColor(pixels[dest], rows.light[idx], settings, lighting);
                }
            }
        }
    }

    private static void shadeTerrain(
        final RegionShadeCache.Neighborhood area, final ComposeSettings settings, final TileUpdate.Rect bounds,
        final int[] pixels, final ComposeScratch scratch
    ) {
        final RegionColumns.TileRows rows = scratch.rows;
        final boolean xaero = settings.style == MapColorStyle.XAERO;
        // Include the one-row relief stencil above and below a partial update.
        final int first = Math.max(0, bounds.y() - 1);
        final int end = Math.min(RegionColumns.SIZE, bounds.y() + bounds.height() + 1);
        area.at(0, 0).copyTerrainRows(first, end - first, xaero, rows);
        final ReliefRows relief = new ReliefRows(area, bounds, rows, scratch.heights);
        int dest = 0;
        for (int z = bounds.y(); z < bounds.y() + bounds.height(); z++) {
            relief.advance(z);
            if (relief.empty()) {
                Arrays.fill(pixels, dest, dest + bounds.width(), Argb.TRANSPARENT);
                dest += bounds.width();
                continue;
            }
            for (int x = bounds.x(); x < bounds.x() + bounds.width(); x++, dest++) {
                final int idx = z * RegionColumns.SIZE + x;
                final byte kind = rows.kind[idx];
                if (kind == SurfaceKind.UNKNOWN.ordinal()) {
                    pixels[dest] = Argb.TRANSPARENT;
                } else if (kind == SurfaceKind.VOID.ordinal()) {
                    pixels[dest] = settings.voidColor;
                } else {
                    final boolean waterOrIce = ReliefRows.isWaterOrIce(kind);
                    final int base = Argb.multiply(rows.baseArgb[idx], rows.tintArgb[idx]);
                    final int overlay = rows.overlayArgb[idx];
                    pixels[dest] = xaero
                        ? composeXaeroColumn(idx, x + 1, rows, relief, settings.shadow, waterOrIce, base, overlay)
                        : composeConfluxColumn(idx, x + 1, rows, relief, settings.layerType, waterOrIce, base, overlay);
                }
            }
        }
    }

    private static void composeBiomes(
        final RegionColumns.TileRows rows, final TileUpdate.Rect bounds, final int[] pixels, final int voidColor
    ) {
        String last = null;
        int color = Argb.TRANSPARENT;
        for (int dest = 0, z = bounds.y(); z < bounds.y() + bounds.height(); z++) {
            int idx = z * RegionColumns.SIZE + bounds.x();
            for (int x = 0; x < bounds.width(); x++, idx++, dest++) {
                final byte kind = rows.kind[idx];
                if (kind == SurfaceKind.UNKNOWN.ordinal()) {
                    pixels[dest] = Argb.TRANSPARENT;
                } else if (kind == SurfaceKind.VOID.ordinal()) {
                    pixels[dest] = voidColor;
                } else {
                    // Captures commonly share a registry string across a run of columns.
                    if (rows.biomeId[idx] != last) {
                        last = rows.biomeId[idx];
                        color = BiomeColorPalette.color(last);
                    }
                    pixels[dest] = color;
                }
            }
        }
    }

    private static int composeConfluxColumn(
        final int idx, final int x, final RegionColumns.TileRows rows, final ReliefRows heights,
        final MapLayer.Type layerType, final boolean waterOrIce, final int base, final int overlay
    ) {
        // The nearly flat bedrock roof uses local relief only, without the fixed Y=80 wash.
        final boolean absoluteHeight = layerType != MapLayer.Type.NETHER_CEILING;
        final int height = absoluteHeight ? rows.surfaceY[idx] : ShadingPipeline.REFERENCE_HEIGHT;
        final double relief = heights.multiplier(x, false);
        if (!waterOrIce && Argb.alpha(overlay) == 255) {
            return shade(overlay, height, relief);
        }
        final int shadedBase = shade(base, height, relief);
        if (overlay == Argb.TRANSPARENT || (waterOrIce && Argb.alpha(shadedBase) == 255)) {
            return shadedBase;
        }
        if (!waterOrIce) {
            return ShadingPipeline.compositeOver(shade(overlay, height, relief), shadedBase);
        }
        final int depth = rows.fluidDepth[idx] & 0xFF;
        final int floorHeight = absoluteHeight ? height - depth : height;
        final int floor = shade(overlay, floorHeight, heights.multiplier(x, true));
        return ShadingPipeline.compositeOver(
            shadedBase, ShadingPipeline.applyBrightnessMultiplier(floor, ShadingPipeline.seafloorBrightness(depth))
        );
    }

    private static int shade(final int color, final int height, final double relief) {
        return ShadingPipeline.applyBrightnessMultiplier(HeightColors.apply(color, height), relief);
    }

    /** Each channel is rounded before relief. Tabulate that exact first step for common heights. */
    private static final class HeightColors {
        private static final int MIN_Y = -128;
        private static final int MAX_Y = 383;
        private static final byte[] CHANNELS = new byte[(MAX_Y - MIN_Y + 1) * 256];

        static {
            for (int y = MIN_Y; y <= MAX_Y; y++) {
                final double shade = ShadingPipeline.detailedHeightShade(y, ShadingPipeline.REFERENCE_HEIGHT);
                for (int value = 0; value < 256; value++) {
                    CHANNELS[(y - MIN_Y) * 256 + value] = (byte) ShadingPipeline.shadeChannel(value, shade);
                }
            }
        }

        static int apply(final int color, final int height) {
            if (height < MIN_Y || height > MAX_Y) {
                return ShadingPipeline.applyShade(color,
                    ShadingPipeline.detailedHeightShade(height, ShadingPipeline.REFERENCE_HEIGHT));
            }
            final int offset = (height - MIN_Y) * 256;
            return Argb.pack(
                Argb.alpha(color),
                CHANNELS[offset + Argb.red(color)] & 0xFF,
                CHANNELS[offset + Argb.green(color)] & 0xFF,
                CHANNELS[offset + Argb.blue(color)] & 0xFF
            );
        }
    }

    private static int composeXaeroColumn(
        final int idx, final int x, final RegionColumns.TileRows rows, final ReliefRows heights,
        final XaeroMapStyle.Shadow shadow, final boolean waterOrIce, final int base, final int overlay
    ) {
        if (!waterOrIce && Argb.alpha(overlay) == 255) {
            return overlay;
        }
        if (waterOrIce && (overlay == Argb.TRANSPARENT || Argb.alpha(base) == 255)) {
            return base;
        }
        final int depth = waterOrIce ? rows.fluidDepth[idx] & 0xFF : 0;
        final int height = rows.surfaceY[idx] - depth;
        final int terrain = heights.xaeroTerrain(x, waterOrIce, waterOrIce ? overlay : base, height, shadow);
        if (!waterOrIce) {
            return ShadingPipeline.compositeOver(overlay, terrain);
        }
        return ShadingPipeline.compositeOver(
            base, ShadingPipeline.applyBrightnessMultiplier(terrain, XaeroMapStyle.transparentFloorBrightness(depth))
        );
    }

    private static int lightColor(
        final int color, final byte light, final ComposeSettings settings, final int[] table
    ) {
        // Small patches may bypass the table. Preserve the original signed/unsigned
        // handling for light bytes outside the normal range.
        if (table == null || light < 0 || light > 15) {
            return applyLighting(color, light, settings);
        }
        final int offset = light << 8;
        return (color & 0xFF000000)
            | (table[offset + Argb.red(color)] & 0xFF0000)
            | (table[offset + Argb.green(color)] & 0xFF00)
            | (table[offset + Argb.blue(color)] & 0xFF);
    }

    private static int applyLighting(final int color, final byte light, final ComposeSettings settings) {
        final int level = light & 0xFF;
        final boolean xaero = settings.style == MapColorStyle.XAERO;
        if (settings.applyDaylight) {
            final float scale = xaero
                ? XaeroMapStyle.daylightScale(settings.daylightFactor, level)
                : ShadingPipeline.daylightScale(settings.daylightFactor, light);
            return Argb.scale(color, ShadingPipeline.applyGamma(scale, settings.gamma));
        }
        // End snapshots retain raw colors, while cave and Nether floor snapshots bake their tint.
        return switch (settings.layerType) {
            case SURFACE -> color;
            case NETHER_CEILING -> xaero ? color
                : LightTint.applyBlockLightOverAmbient(color, level, true, settings.gamma);
            case END_SURFACE -> LightTint.applyBlockLightTint(color, level, false, settings.gamma);
            case CAVE_AUTO, CAVE_SLICE, NETHER_CURRENT, NETHER_SLICE ->
                LightTint.applyGammaOverBakedLight(color, level, settings.layerType.isNetherFloor(), settings.gamma);
        };
    }

    private static boolean isIdentityLighting(final ComposeSettings settings) {
        if (settings.applyDaylight) {
            return settings.layerType == MapLayer.Type.SURFACE
                && settings.daylightFactor == 1f
                && Float.isFinite(settings.gamma);
        }
        return switch (settings.layerType) {
            case SURFACE -> true;
            case NETHER_CEILING -> settings.style == MapColorStyle.XAERO;
            case END_SURFACE -> false;
            case CAVE_AUTO, CAVE_SLICE, NETHER_CURRENT, NETHER_SLICE -> settings.gamma <= 0f;
        };
    }

    private record LightingKey(
        MapLayer.Type layerType,
        MapColorStyle style,
        boolean applyDaylight,
        float daylightFactor,
        float gamma
    ) {
        static LightingKey of(final ComposeSettings settings) {
            return new LightingKey(
                settings.layerType,
                settings.style,
                settings.applyDaylight,
                settings.daylightFactor,
                settings.gamma
            );
        }
    }

    /** Worker-local planes reused across compositions; no instance escapes into an upload. */
    private static final class ComposeScratch {
        final RegionColumns.TileRows rows = new RegionColumns.TileRows();
        final int[] pixels = new int[RegionColumns.SIZE * RegionColumns.SIZE];
        final byte[] light = new byte[RegionColumns.SIZE * RegionColumns.SIZE];
        final ReliefRows.Row[] heights = {new ReliefRows.Row(), new ReliefRows.Row(), new ReliefRows.Row()};
        private final int[] table = new int[16 * 256];
        private LightingKey previous;

        // Each channel depends only on its own byte and the block-light level. Feeding gray
        // through the original operators tabulates all three channels with identical rounding.
        int[] lighting(final ComposeSettings settings, final int pixelCount) {
            final LightingKey key = LightingKey.of(settings);
            if (key.equals(previous)) {
                return table;
            }
            if (pixelCount < table.length) {
                return null;
            }
            for (byte level = 0; level < 16; level++) {
                for (int value = 0; value < 256; value++) {
                    table[level * 256 + value] = applyLighting(value * 0x010101, level, settings);
                }
            }
            previous = key;
            return table;
        }
    }
}
