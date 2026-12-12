package cn.net.rms.confluxmap.core.pyramid;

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

/**
 * The real plane's compose machinery: the three composeTile paths, the LOD
 * downsample/stitch pipeline, the incremental {@link DirtyWork} payload, the capture events'
 * consumer computation, and the demand-free direct compose path behind the facade's
 * {@code snapshotTile}. Scheduling and demand live in the facade {@code TileService} and its
 * {@link TilePyramid}; this class only composes.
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
     * Per-key parked incremental payloads from capture events: {@code TilePyramid.markStale}
     * carries no payload, so the capture path parks the computed {@link DirtyWork} here and
     * {@link #compose} pops it into {@link TileNode#pendingWork} at compose start, so a compose
     * reads its payload once. Guarded by its own monitor; cleared with the session.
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
     * keeps no source-side stale set.
     */
    @Override
    public boolean isCurrent(final TileNode node) {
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
    public TileUpdate compose(final TileNode node) {
        final DirtyWork parked = popIncremental(node.key);
        if (!node.gpu) {
            node.pendingWork = null;
            return composeTile(node.key, DirtyWork.full(currentSessionToken()));
        }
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
        final ColumnStore store = world.store(layer);
        // Keep block light even with daylight disabled, so a resident surface tile can be relit.
        final boolean carriesLight = !biomeMode && layer.type() == MapLayer.Type.SURFACE;
        final boolean applyDaylight = carriesLight && dynamicLighting;
        final ComposeSettings settings = new ComposeSettings(
            biomeMode, layer.type(), config.mapColorStyle, XaeroMapStyle.shadowFor(key.dimension()),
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
            composeRegion(store, region, settings, bounds, pixels, light);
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
    private static List<TileUpdate.Rect> composeLodN(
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
        final int baseRegionX = key.tileX() << lod;
        final int baseRegionZ = key.tileZ() << lod;
        final List<TileUpdate.Rect> changed = new ArrayList<>();
        final ComposeScratch scratch = COMPOSE_SCRATCH.get();
        final int[] pixels = scratch.outputPixels;
        final byte[] light = outLight == null ? null : scratch.outputLight;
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
                composeRegion(store, region, settings, DirtyWork.FULL_RECT, pixels, light);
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
    private static void composeRegion(
        final ColumnStore store,
        final RegionColumns region,
        final ComposeSettings settings,
        final TileUpdate.Rect bounds,
        final int[] pixels,
        final byte[] light
    ) {
        final RegionColumns.TileRows rows = COMPOSE_SCRATCH.get().rows;
        final boolean xaero = settings.style == MapColorStyle.XAERO;
        if (settings.biomeMode) {
            region.copyBiomeRows(bounds.y(), bounds.height(), rows);
        } else {
            // Include the one-row relief stencil above and below a partial update.
            final int first = Math.max(0, bounds.y() - 1);
            final int end = Math.min(RegionColumns.SIZE, bounds.y() + bounds.height() + 1);
            region.copyTerrainRows(first, end - first, xaero, rows);
        }
        final RegionNeighborhood neighborhood = settings.biomeMode ? null : RegionNeighborhood.around(store, region);
        int dest = 0;
        for (int z = bounds.y(); z < bounds.y() + bounds.height(); z++) {
            if (light != null) {
                System.arraycopy(rows.light, z * RegionColumns.SIZE + bounds.x(), light, dest, bounds.width());
            }
            for (int x = bounds.x(); x < bounds.x() + bounds.width(); x++, dest++) {
                final int idx = z * RegionColumns.SIZE + x;
                final byte kind = rows.kind[idx];
                if (kind == SurfaceKind.UNKNOWN.ordinal()) {
                    pixels[dest] = Argb.TRANSPARENT;
                } else if (kind == SurfaceKind.VOID.ordinal()) {
                    pixels[dest] = settings.voidColor;
                } else if (settings.biomeMode) {
                    pixels[dest] = BiomeColorPalette.color(rows.biomeId[idx]);
                } else {
                    final boolean waterOrIce = kind == SurfaceKind.WATER.ordinal() || kind == SurfaceKind.ICE.ordinal();
                    final int base = Argb.multiply(rows.baseArgb[idx], rows.tintArgb[idx]);
                    final int overlay = rows.overlayArgb[idx];
                    final int color = xaero
                        ? composeXaeroColumn(x, z, rows, neighborhood, settings.shadow, waterOrIce, base, overlay)
                        : composeConfluxColumn(x, z, rows, neighborhood, settings.layerType, waterOrIce, base, overlay);
                    pixels[dest] = applyLighting(color, rows.light[idx], settings);
                }
            }
        }
    }

    private static int composeConfluxColumn(
        final int x, final int z, final RegionColumns.TileRows rows, final RegionNeighborhood neighborhood,
        final MapLayer.Type layerType, final boolean waterOrIce, final int base, final int overlay
    ) {
        final int idx = z * RegionColumns.SIZE + x;
        // The nearly flat bedrock roof uses local relief only, without the fixed Y=80 wash.
        final boolean absoluteHeight = layerType != MapLayer.Type.NETHER_CEILING;
        final double height = absoluteHeight
            ? ShadingPipeline.detailedHeightShade(rows.surfaceY[idx], ShadingPipeline.REFERENCE_HEIGHT)
            : 0.0;
        final double relief = reliefMultiplier(x, z, false, rows, neighborhood);
        final int shadedBase = shade(base, height, relief);
        if (overlay == Argb.TRANSPARENT) {
            return shadedBase;
        }
        if (!waterOrIce) {
            return ShadingPipeline.compositeOver(shade(overlay, height, relief), shadedBase);
        }
        if (Argb.alpha(shadedBase) == 255) {
            return shadedBase;
        }
        final int depth = rows.fluidDepth[idx] & 0xFF;
        final double floorHeight = absoluteHeight
            ? ShadingPipeline.detailedHeightShade(rows.surfaceY[idx] - depth, ShadingPipeline.REFERENCE_HEIGHT)
            : 0.0;
        final int floor = shade(overlay, floorHeight, reliefMultiplier(x, z, true, rows, neighborhood));
        return ShadingPipeline.compositeOver(
            shadedBase, ShadingPipeline.applyBrightnessMultiplier(floor, ShadingPipeline.seafloorBrightness(depth))
        );
    }

    private static int shade(final int color, final double height, final double relief) {
        return ShadingPipeline.applyBrightnessMultiplier(ShadingPipeline.applyShade(color, height), relief);
    }

    private static int composeXaeroColumn(
        final int x, final int z, final RegionColumns.TileRows rows, final RegionNeighborhood neighborhood,
        final XaeroMapStyle.Shadow shadow, final boolean waterOrIce, final int base, final int overlay
    ) {
        if (waterOrIce && (overlay == Argb.TRANSPARENT || Argb.alpha(base) == 255)) {
            return base;
        }
        final int idx = z * RegionColumns.SIZE + x;
        final int depth = waterOrIce ? rows.fluidDepth[idx] & 0xFF : 0;
        final int height = rows.surfaceY[idx] - depth;
        final int north = reliefHeight(x, z - 1, waterOrIce, rows, neighborhood);
        final int northWest = reliefHeight(x - 1, z - 1, waterOrIce, rows, neighborhood);
        final int south = reliefHeight(x, z + 1, waterOrIce, rows, neighborhood);
        final int southEast = reliefHeight(x + 1, z + 1, waterOrIce, rows, neighborhood);
        final int terrain = XaeroMapStyle.applyTerrain(
            waterOrIce ? overlay : base, height,
            ShadingPipeline.filledShoulderWithSentinels(north, south, height),
            ShadingPipeline.filledShoulderWithSentinels(northWest, southEast, height),
            1, true, shadow
        );
        if (!waterOrIce) {
            return ShadingPipeline.compositeOver(overlay, terrain);
        }
        return ShadingPipeline.compositeOver(
            base, ShadingPipeline.applyBrightnessMultiplier(terrain, XaeroMapStyle.transparentFloorBrightness(depth))
        );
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

    private static double reliefMultiplier(
        final int x,
        final int z,
        final boolean bathymetry,
        final RegionColumns.TileRows rows,
        final RegionNeighborhood neighborhood
    ) {
        final int centerHeight = reliefHeight(x, z, bathymetry, rows, neighborhood);
        if (centerHeight == ShadingPipeline.NO_HEIGHT) {
            return 1.0;
        }
        // Region-edge columns lose shoulders to absent neighbour regions; filling them from
        // the axial opposite keeps slope shading alive to the last column instead of
        // collapsing the whole pixel flat (a one-texel bright band on region borders).
        final int litWest = reliefHeight(x - 1, z, bathymetry, rows, neighborhood);
        final int litSouth = reliefHeight(x, z + 1, bathymetry, rows, neighborhood);
        final int litDiagonal = reliefHeight(x - 1, z + 1, bathymetry, rows, neighborhood);
        final int darkEast = reliefHeight(x + 1, z, bathymetry, rows, neighborhood);
        final int darkNorth = reliefHeight(x, z - 1, bathymetry, rows, neighborhood);
        final int darkDiagonal = reliefHeight(x + 1, z - 1, bathymetry, rows, neighborhood);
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
        final RegionColumns.TileRows rows,
        final RegionNeighborhood neighborhood
    ) {
        if (x >= 0 && x < RegionColumns.SIZE && z >= 0 && z < RegionColumns.SIZE) {
            final int index = z * RegionColumns.SIZE + x;
            final short value = rows.surfaceY[index];
            // Void/unknown columns never provide relief height, matching RegionColumns.reliefYAt
            // and surfaceYAt: legacy cached void columns still carry a fabricated pivot-relative
            // Y, which must shade as an absent neighbor rather than a fake cliff.
            final byte k = rows.kind[index];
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
            return (int) value - (rows.fluidDepth[index] & 0xFF);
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
        static RegionNeighborhood around(final ColumnStore store, final RegionColumns center) {
            final int x = center.regionX;
            final int z = center.regionZ;
            return new RegionNeighborhood(
                center,
                store.region(x, z - 1), store.region(x + 1, z - 1),
                store.region(x + 1, z), store.region(x + 1, z + 1),
                store.region(x, z + 1), store.region(x - 1, z + 1),
                store.region(x - 1, z), store.region(x - 1, z - 1)
            );
        }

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

        final RegionColumns.TileRows rows = new RegionColumns.TileRows();
        final int[] outputPixels = new int[PIXELS];
        final byte[] outputLight = new byte[PIXELS];
    }
}
