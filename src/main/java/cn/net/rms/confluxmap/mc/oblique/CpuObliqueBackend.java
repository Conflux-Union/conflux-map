package cn.net.rms.confluxmap.mc.oblique;

import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.TileCacheKey;
import cn.net.rms.confluxmap.core.model.TileGridSpec;
import cn.net.rms.confluxmap.core.oblique.CardinalYaw;
import cn.net.rms.confluxmap.core.oblique.DaylightAtmosphere;
import cn.net.rms.confluxmap.core.oblique.MapProjection;
import cn.net.rms.confluxmap.core.oblique.ObliqueTileKey;
import cn.net.rms.confluxmap.core.oblique.ObliqueTileService;
import cn.net.rms.confluxmap.core.oblique.TickAccelerationLock;
import cn.net.rms.confluxmap.core.pyramid.DemandRegistry;
import cn.net.rms.confluxmap.core.pyramid.FramePlanner;
import cn.net.rms.confluxmap.core.store.ViewportPinRegistry;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.mc.render.GuiShapes;
import cn.net.rms.confluxmap.mc.render.MapTileRenderer;
import cn.net.rms.confluxmap.mc.render.ObliqueShadowTexturePool;
import cn.net.rms.confluxmap.mc.render.TextureBinds;
import cn.net.rms.confluxmap.mc.render.TileTextureManager;
import cn.net.rms.confluxmap.mc.snapshot.McChunkShellExtractor;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.client.world.ClientWorld;

/**
 * 0.2.0 Lite Mode 2.5D rendering backend (Sections 5.1, 5.2 & Step 4).
 *
 * <p>Zero custom shaders: renders time-invariant {@code 256x256} terrain base tiles through the
 * shared {@link FramePlanner}{@code <ObliqueTileKey>} + {@link TileTextureManager} pipeline with
 * 12-hour Vertex Color Tint, snapped integer shared tile edges (zero subpixel cracks), automatic
 * {@code LINEAR} minification filtering (eliminates GPU moiré stripes below 1:1 scale), and a
 * decoupled {@code 128x128 RGBA8} {@code LINEAR + CLAMP_TO_EDGE} shadow/AO/warm-glow overlay pass
 * with smooth {@code 0.25s} fade-in and whole-screen synchronized shadow-angle switching.
 */
public final class CpuObliqueBackend {
    /** Switch base tile filtering to LINEAR when minified below native 256px to prevent moire stripes. */
    private static final float BASE_LINEAR_THRESHOLD_PX = 255.5f;

    /** Read-only telemetry for the current 2.5D frame, consumed by the formal UI chrome. */
    public record FrameStats(
        DaylightAtmosphere.HourPreset activePreset,
        int displayShadowSlot,
        boolean tickAccelLocked,
        int lod,
        int visibleSlots,
        int readyShadowTiles
    ) {
    }

    private FramePlanner<ObliqueTileKey> mainPlanner = new FramePlanner<>();
    private FramePlanner<ObliqueTileKey> backdropPlanner = new FramePlanner<>();
    private FrameStats lastStats = new FrameStats(
        DaylightAtmosphere.presetForHour(14), DaylightAtmosphere.LOCKED_SHADOW_SLOT, false, 0, 0, 0
    );

    public FrameStats lastStats() {
        return lastStats;
    }

    public void resetPlanners() {
        mainPlanner = new FramePlanner<>();
        backdropPlanner = new FramePlanner<>();
    }

    /** Selects the oblique LOD {@code 0..6} for the current blocks-per-pixel {@code scale} and quality tier. */
    public static int selectObliqueLod(final double blocksPerPixel, final ConfluxConfig.MapQuality quality) {
        final double slope = quality == null ? 1.0 : quality.slope();
        // Native LOD 0 = 64u / 256px = 0.25 blocks/px. Bias slightly upward so LOD 0 covers up to ~0.40 bpp.
        final double scaled = blocksPerPixel * slope;
        if (scaled <= 0.40) return 0;
        if (scaled <= 0.80) return 1;
        if (scaled <= 1.60) return 2;
        if (scaled <= 3.20) return 3;
        if (scaled <= 6.40) return 4;
        if (scaled <= 12.80) return 5;
        return TileGridSpec.OBLIQUE_25D.maxLod();
    }

    /**
     * Renders one 2.5D Lite Mode map frame (Pass 1: tinted base terrain, Pass 2: decoupled
     * soft shadow/AO/night-glow overlay) and publishes active viewport &amp; eviction pins.
     */
    public FrameStats render(
        final MatrixStack matrices,
        final MapProjection projection,
        final SessionGuard.Session session,
        final MapLayer baseLayer,
        final ConfluxConfig config,
        final ObliqueTileService obliqueService,
        final TileTextureManager textures,
        final ObliqueShadowTexturePool shadowPool,
        final boolean updateViewport
    ) {
        final int lod = selectObliqueLod(projection.blocksPerPixel(), config.mapQuality);
        final int span = TileGridSpec.OBLIQUE_25D.spanUnits(lod);
        final CardinalYaw yaw = projection.yaw();

        // Determine visible oblique tile grid bounds
        final double uMin = projection.screenToObliqueU(0.0);
        final double uMax = projection.screenToObliqueU(projection.viewportWidth());
        final double vMin = projection.screenToObliqueV(0.0);
        final double vMax = projection.screenToObliqueV(projection.viewportHeight());
        final int minU = Math.floorDiv((int) Math.floor(uMin), span);
        final int maxU = Math.floorDiv((int) Math.ceil(uMax) - 1, span);
        final int minV = Math.floorDiv((int) Math.floor(vMin), span);
        final int maxV = Math.floorDiv((int) Math.ceil(vMax) - 1, span);

        final List<ObliqueTileKey> visibleSlots = new ArrayList<>(
            Math.max(1, (maxU - minU + 1) * (maxV - minV + 1))
        );
        for (int vt = minV; vt <= maxV; vt++) {
            for (int ut = minU; ut <= maxU; ut++) {
                visibleSlots.add(new ObliqueTileKey(
                    session.world(), session.dimension(), baseLayer, yaw, lod, ut, vt
                ));
            }
        }

        // Resolve daylight atmosphere & tick-acceleration 14:00 lock
        final ClientWorld mcWorld = MinecraftClient.getInstance().world;
        final long nowMs = System.nanoTime() / 1_000_000L;
        final long dayTime = mcWorld != null ? McChunkShellExtractor.currentDayTime(mcWorld) : 8000L;
        final float tickRate = mcWorld != null ? McChunkShellExtractor.currentTickRate(mcWorld) : 20.0f;
        final boolean sprinting = mcWorld != null && McChunkShellExtractor.isTickSprinting(mcWorld);
        final boolean tickAccelLocked = obliqueService.tickAccelerationLock().update(
            nowMs, dayTime, tickRate, sprinting
        );

        final DaylightAtmosphere.HourPreset activePreset;
        if (config.obliqueAutoDaylight) {
            activePreset = tickAccelLocked
                ? TickAccelerationLock.LOCKED_PRESET
                : DaylightAtmosphere.presetForDayTime(dayTime);
        } else {
            activePreset = DaylightAtmosphere.presetForHour(config.obliqueManualHour);
        }

        // Publish viewport + eviction-pin region bounds + visible detail keys
        if (updateViewport) {
            final MapProjection.WorldBlockBounds wb = projection.visibleWorldBlockBounds(-64.0, 320.0);
            final ViewportPinRegistry.RegionBounds regionBounds = new ViewportPinRegistry.RegionBounds(
                baseLayer.type(),
                Math.floorDiv(wb.minX(), 256) - 1,
                Math.floorDiv(wb.maxX(), 256) + 1,
                Math.floorDiv(wb.minZ(), 256) - 1,
                Math.floorDiv(wb.maxZ(), 256) + 1
            );
            obliqueService.setShadowsEnabled(config.obliqueShowShadows);
            obliqueService.setViewport(
                baseLayer, yaw, lod, minU, maxU, minV, maxV,
                (float) projection.centerU(), (float) projection.centerV(),
                lod <= 1 ? visibleSlots : List.of(),
                regionBounds
            );
            shadowPool.beginFrame();
        }

        final FramePlanner.TextureLookup<ObliqueTileKey> lookup = lookupFor(textures);
        // Plan frame with seamless ancestor/descendant stand-in stitching
        final FramePlanner<ObliqueTileKey> planner = updateViewport ? mainPlanner : backdropPlanner;
        final FramePlanner.FramePlan<ObliqueTileKey> plan = planner.plan(
            visibleSlots, List.of(), lookup, obliqueService::isTileCurrent
        );
        if (updateViewport) {
            for (final ObliqueTileKey key : plan.requests()) {
                if (!lookup.resident(key) || !obliqueService.isTileCurrent(key)) {
                    textures.request(key);
                }
            }
            // Also request 1-tile ring at LOD 0-2 if visible slots are mostly satisfied
            if (plan.misses().isEmpty() && lod <= 2 && visibleSlots.size() <= 64) {
                final List<ObliqueTileKey> ring = new ArrayList<>();
                for (int ut = minU - 1; ut <= maxU + 1; ut++) {
                    addIfNotResident(ring, lookup, session, baseLayer, yaw, lod, ut, minV - 1);
                    addIfNotResident(ring, lookup, session, baseLayer, yaw, lod, ut, maxV + 1);
                }
                for (int vt = minV; vt <= maxV; vt++) {
                    addIfNotResident(ring, lookup, session, baseLayer, yaw, lod, minU - 1, vt);
                    addIfNotResident(ring, lookup, session, baseLayer, yaw, lod, maxU + 1, vt);
                }
                if (!ring.isEmpty()) {
                    obliqueService.demandTiles(ring, DemandRegistry.RING);
                }
            }
        }

        final int displaySlot = obliqueService.resolveSynchronizedShadowSlot(activePreset);
        final int baseTint = activePreset.baseTintRgb();
        final float tileScreenPx = (float) (span * projection.pxPerUnit());
        // Minifying 256x256 base tiles below native 1:1 with NEAREST causes horizontal moire stripes;
        // switching to hardware LINEAR during minification eliminates them completely!
        final boolean useLinearBase = tileScreenPx < BASE_LINEAR_THRESHOLD_PX;

        // Pass 1: Time-invariant 256x256 base terrain tiles with 12-hour Vertex Color Tint
        TextureBinds.beginTexturedQuads();
        MapTileRenderer.draw(
            plan,
            key -> textures.bind(key, useLinearBase),
            TextureBinds::beginTexturedQuads,
            op -> {
                final float x0 = projection.snappedTileEdgeX(op.blockX());
                final float y0 = projection.snappedTileEdgeY(op.blockZ());
                final float x1 = projection.snappedTileEdgeX(op.blockX() + op.sizeBlocks());
                final float y1 = projection.snappedTileEdgeY(op.blockZ() + op.sizeBlocks());
                final float w = x1 - x0;
                final float h = y1 - y0;
                if (w > 0f && h > 0f) {
                    GuiShapes.drawTintedQuad(
                        matrices, x0, y0, w, h,
                        op.u0(), op.v0(), op.u1(), op.v1(), baseTint
                    );
                }
            }
        );

        // Pass 2: Decoupled 128x128 RGBA8 soft shadow, AO, and warm night-glow overlay (LOD 0-1 only)
        int readyShadows = 0;
        if (config.obliqueShowShadows && lod <= 1) {
            for (final FramePlanner.DrawOp<ObliqueTileKey> op : plan.real()) {
                final ObliqueTileKey key = op.source();
                if (key.lod() > 1) {
                    continue;
                }
                final float fadeAlpha = shadowPool.bindAndFadeAlpha(
                    key, obliqueService, activePreset, displaySlot
                );
                if (fadeAlpha <= 0.001f) {
                    continue;
                }
                readyShadows++;
                final float x0 = projection.snappedTileEdgeX(op.blockX());
                final float y0 = projection.snappedTileEdgeY(op.blockZ());
                final float x1 = projection.snappedTileEdgeX(op.blockX() + op.sizeBlocks());
                final float y1 = projection.snappedTileEdgeY(op.blockZ() + op.sizeBlocks());
                final float w = x1 - x0;
                final float h = y1 - y0;
                if (w > 0f && h > 0f) {
                    final int shadowTint = Argb.scaleAlpha(0xFFFFFFFF, fadeAlpha);
                    GuiShapes.drawTintedQuad(
                        matrices, x0, y0, w, h,
                        op.u0(), op.v0(), op.u1(), op.v1(), shadowTint
                    );
                }
            }
        }

        final FrameStats stats = new FrameStats(
            activePreset, displaySlot, tickAccelLocked, lod, visibleSlots.size(), readyShadows
        );
        if (updateViewport) {
            this.lastStats = stats;
        }
        return stats;
    }

    /**
     * Snapshots the resident 2.5D texture keys once per frame into a {@link FramePlanner}
     * lookup. 2.5D base tiles upload as full-tile updates, so a resident key is always complete.
     */
    private static FramePlanner.TextureLookup<ObliqueTileKey> lookupFor(
        final TileTextureManager textures
    ) {
        final Set<ObliqueTileKey> residents = new HashSet<>();
        final Set<ObliqueTileKey> ancestors = new HashSet<>();
        final int maxLod = TileGridSpec.OBLIQUE_25D.maxLod();
        for (final TileCacheKey key : textures.residentAllTexturesForTest()) {
            if (!(key instanceof ObliqueTileKey)) {
                continue;
            }
            final ObliqueTileKey oblique = (ObliqueTileKey) key;
            residents.add(oblique);
            ObliqueTileKey ancestor = oblique;
            while (ancestor.lod() < maxLod) {
                ancestor = ancestor.parentKey();
                ancestors.add(ancestor);
            }
        }
        return new FramePlanner.TextureLookup<>() {
            @Override
            public boolean resident(final ObliqueTileKey key) {
                return residents.contains(key);
            }

            @Override
            public boolean complete(final ObliqueTileKey key) {
                return residents.contains(key);
            }

            @Override
            public boolean hasResidentDescendants(final ObliqueTileKey key) {
                return ancestors.contains(key);
            }
        };
    }

    private static void addIfNotResident(
        final List<ObliqueTileKey> out,
        final FramePlanner.TextureLookup<ObliqueTileKey> lookup,
        final SessionGuard.Session session,
        final MapLayer baseLayer,
        final CardinalYaw yaw,
        final int lod,
        final int ut,
        final int vt
    ) {
        final ObliqueTileKey key = new ObliqueTileKey(
            session.world(), session.dimension(), baseLayer, yaw, lod, ut, vt
        );
        if (!lookup.resident(key)) {
            out.add(key);
        }
    }
}
