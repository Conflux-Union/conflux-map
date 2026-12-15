package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.export.MapExportBounds;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.tile.ReliefMap;
import cn.net.rms.confluxmap.core.tile.TileService;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;

final class ReliefMapView implements AutoCloseable {
    private final cn.net.rms.confluxmap.relief.ReliefViewport viewport = new cn.net.rms.confluxmap.relief.ReliefViewport();

    void draw(GuiDraw draw, ReliefMap.Camera camera, int facing, float turn, boolean rotationEnabled, boolean dragging, MapWorld world,
              TileService tiles, int minY, int maxY, ConfluxConfig config, MapLayer layer) {
        //#if MC>=12000
        //$$ viewport.draw(draw.context(), camera, facing, turn, rotationEnabled, dragging, world.store(MapLayer.SURFACE), tiles, minY, maxY, config, layer);
        //#else
        viewport.draw(draw, camera, facing, turn, rotationEnabled, dragging, world.store(MapLayer.SURFACE), tiles, minY, maxY, config, layer);
        //#endif
    }
    boolean liveProjection() {
        return viewport.liveProjection();
    }
    ReliefMap.Point pick(double x, double y) {
        return viewport.pick(x,y);
    }
    int[] drawSelection(GuiDraw draw, MapExportBounds bounds, int grid, int fill, int border) {
        //#if MC>=12000
        //$$ return viewport.drawSelection(draw.context(), bounds, grid, fill, border);
        //#else
        return viewport.drawSelection(draw, bounds, grid, fill, border);
        //#endif
    }
    void export(FullscreenMapScreen parent, MapExportBounds bounds) {
        var request = viewport.exportRequest();
        if (request != null) cn.net.rms.confluxmap.compat.MinecraftAccess.setScreen(
            net.minecraft.client.MinecraftClient.getInstance(), new ReliefExportScreen(parent, request, bounds));
    }

    @Override public void close() {
        viewport.close();
    }
}
