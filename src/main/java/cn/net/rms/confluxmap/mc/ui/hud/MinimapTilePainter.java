package cn.net.rms.confluxmap.mc.ui.hud;

import cn.net.rms.confluxmap.bridge.GameBridge;
import cn.net.rms.confluxmap.bridge.PlayerView;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.pyramid.DemandRegistry;
import cn.net.rms.confluxmap.core.pyramid.FramePlanner;
import cn.net.rms.confluxmap.core.tile.TileService;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.core.util.ChunkViewport;
import cn.net.rms.confluxmap.core.util.TileMath;
import cn.net.rms.confluxmap.mc.render.MapTileRenderer;
import cn.net.rms.confluxmap.mc.render.TextureBinds;
import cn.net.rms.confluxmap.mc.render.TileTextureManager;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import cn.net.rms.confluxmap.mc.world.LayerSelector;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.client.util.math.MatrixStack;

/**
 * Owns the minimap's tile state: the per-frame texture lifecycle, the capture
 * viewport publication that keeps chunk snapshots flowing for exactly the area
 * the minimap shows, and the tile quads themselves.
 */
final class MinimapTilePainter {
    static final int MAX_MINIMAP_TILE_LOD = 2;

    private final TileService tiles;
    private final TileTextureManager textures;
    private final GameBridge gameBridge;
    private final LayerSelector layerSelector;
    private final Consumer<ChunkViewport> captureViewportPublisher;
    /** The minimap is its own render surface, so its stand-in memory stays separate from the screens'. */
    private final FramePlanner planner = new FramePlanner();

    MinimapTilePainter(
        final TileService tiles,
        final TileTextureManager textures,
        final GameBridge gameBridge,
        final LayerSelector layerSelector,
        final Consumer<ChunkViewport> captureViewportPublisher
    ) {
        this.tiles = tiles;
        this.textures = textures;
        this.gameBridge = gameBridge;
        this.layerSelector = layerSelector;
        this.captureViewportPublisher = captureViewportPublisher;
    }

    /**
     * The HUD callback fires once per rendered frame regardless of whether a
     * {@link net.minecraft.client.gui.screen.Screen} is open (the HUD layer draws
     * before the screen layer, it just ends up covered). That makes this the <b>owner</b>
     * call of {@link TileTextureManager#beginFrame()}'s per-frame protocol; a screen open
     * this frame joins it through {@link TileTextureManager#joinFrame()} instead of rolling
     * the frame a second time, and carries the frame work itself in the frames this call is
     * skipped (a hidden GUI on 26.1+) - see {@link TileTextureManager#joinFrame()} for the
     * exact contract.
     */
    void beginFrame() {
        textures.beginFrame();
    }

    void setViewpoint(final int blockX, final int blockZ) {
        tiles.setViewpoint(blockX, blockZ);
    }

    /** No minimap surface this frame: release the GPU tile viewport and capture claim. */
    void clearViewport() {
        tiles.clearViewport(DemandRegistry.MINIMAP);
    }

    /** Publishes an empty capture viewport so stale chunks stop flowing in. */
    void publishEmptyViewport() {
        captureViewportPublisher.accept(null);
    }

    void reliefViewport(PlayerView player, int size, float scale, boolean circle, float angle) {
        clearViewport();
        captureViewportPublisher.accept(captureViewport(player.x(), player.z(), size,
            (float)(scale / cn.net.rms.confluxmap.core.tile.ReliefMap.Z_SCALE),
            circle ? ConfluxConfig.Shape.CIRCLE : ConfluxConfig.Shape.SQUARE, angle));
    }

    /**
     * Tiles are drawn as full LOD-scaled tile quads ({@code 256 << lod} blocks per edge)
     * positioned relative to the player, in a coordinate space whose origin is the minimap
     * center (the caller has already translated/rotated the matrix). Clipping crops the
     * excess. {@code alpha} carries the HUD fade; the circle caller passes 1 and lets the
     * canvas composite's disk tint fade the tiles once, instead of twice.
     */
    void drawTiles(
        final MatrixStack matrices,
        final int size,
        final boolean circle,
        final float mapAngle,
        final PlayerView player,
        final float blocksPerPixel,
        final double windowScaleFactor,
        final float alpha
    ) {
        final float pxPerBlock = 1f / blocksPerPixel;
        final int tint = Argb.scaleAlpha(0xFFFFFFFF, alpha);
        final double coverageFactor = captureCoverageFactor(
            circle ? ConfluxConfig.Shape.CIRCLE : ConfluxConfig.Shape.SQUARE,
            mapAngle
        );
        final float coverRadius = (float) (size / 2f * blocksPerPixel * coverageFactor + 8f);
        captureViewportPublisher.accept(captureViewport(
            player.x(),
            player.z(),
            size,
            blocksPerPixel,
            circle ? ConfluxConfig.Shape.CIRCLE : ConfluxConfig.Shape.SQUARE,
            mapAngle
        ));

        final int lod = minimapTileLod(blocksPerPixel, windowScaleFactor);
        final int firstTileX = TileMath.blockToTile((int) Math.floor(player.x() - coverRadius), lod);
        final int lastTileX = TileMath.blockToTile((int) Math.ceil(player.x() + coverRadius), lod);
        final int firstTileZ = TileMath.blockToTile((int) Math.floor(player.z() - coverRadius), lod);
        final int lastTileZ = TileMath.blockToTile((int) Math.ceil(player.z() + coverRadius), lod);
        final MapLayer layer = layerSelector.current().layer();
        final String layerId = layer.cacheId();
        tiles.setViewport(
            DemandRegistry.MINIMAP, layer, lod, firstTileX, lastTileX, firstTileZ, lastTileZ
        );

        final List<TileKey> realSlots = new ArrayList<>();
        for (int tileZ = firstTileZ; tileZ <= lastTileZ; tileZ++) {
            for (int tileX = firstTileX; tileX <= lastTileX; tileX++) {
                realSlots.add(new TileKey(
                    gameBridge.session().world(), gameBridge.session().dimension(),
                    layerId, lod, tileX, tileZ
                ));
            }
        }
        final FramePlanner.FramePlan plan = planner.plan(
            realSlots,
            List.of(),
            textures,
            // No predicted plane on the minimap, so the planner never consults freshness.
            key -> true
        );
        // A resident-but-incomplete tile is already queued for an incremental recomposition by its
        // missing region's arrival, so only an absent tile may trigger a full recompose request.
        for (final TileKey key : plan.requests()) {
            if (!textures.resident(key)) {
                textures.request(key);
            }
        }

        MapTileRenderer.draw(plan, textures::bind, TextureBinds::beginTexturedQuads, op -> {
            final float screenX = (float) ((op.blockX() - player.x()) * pxPerBlock);
            final float screenY = (float) ((op.blockZ() - player.z()) * pxPerBlock);
            final float quadSize = op.sizeBlocks() * pxPerBlock;
            GuiDraw.drawTexturedQuad(
                matrices, screenX, screenY, quadSize, quadSize,
                op.u0(), op.v0(), op.u1(), op.v1(), tint
            );
        });
    }

    static int minimapTileLod(final float blocksPerPixel, final double windowScaleFactor) {
        if (blocksPerPixel <= 4f) {
            return 0;
        }
        final double physicalBlocksPerPixel = blocksPerPixel / Math.max(1.0, windowScaleFactor);
        return Math.min(MAX_MINIMAP_TILE_LOD, TileMath.lodForScale(physicalBlocksPerPixel));
    }

    static ChunkViewport captureViewport(
        final double centerX,
        final double centerZ,
        final int size,
        final double blocksPerPixel,
        final ConfluxConfig.Shape shape,
        final double mapAngleDegrees
    ) {
        final double diameter = size * blocksPerPixel
            * captureCoverageFactor(shape, mapAngleDegrees)
            + 16.0;
        return ChunkViewport.covering(centerX, centerZ, 1, 1, diameter);
    }

    private static double captureCoverageFactor(
        final ConfluxConfig.Shape shape, final double mapAngleDegrees
    ) {
        if (shape == ConfluxConfig.Shape.CIRCLE) {
            return 1.0;
        }
        final double radians = Math.toRadians(mapAngleDegrees);
        return Math.abs(Math.cos(radians)) + Math.abs(Math.sin(radians));
    }
}
