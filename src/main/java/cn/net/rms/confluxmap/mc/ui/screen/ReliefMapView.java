package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.export.MapExportBounds;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.store.ColumnStore;
import cn.net.rms.confluxmap.core.tile.ReliefMap;
import cn.net.rms.confluxmap.core.tile.TileService;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;

final class ReliefMapView implements AutoCloseable {
    //#if MC==260300
    //$$ private final cn.net.rms.confluxmap.relief.ReliefViewport viewport = new cn.net.rms.confluxmap.relief.ReliefViewport();
    //#endif

    void draw(GuiDraw draw, ReliefMap.Camera camera, int facing, float turn, boolean rotationEnabled, boolean dragging, ColumnStore store,
              TileService tiles, int minY, int maxY, ConfluxConfig config, MapLayer layer) {
        //#if MC==260300
        //$$ viewport.draw(draw.context(), camera, facing, turn, rotationEnabled, dragging, store, tiles, minY, maxY, config, layer);
        //#endif
    }
    boolean liveProjection() {
        //#if MC==260300
        //$$ return viewport.liveProjection();
        //#else
        return false;
        //#endif
    }
    ReliefMap.Point pick(double x, double y) {
        //#if MC==260300
        //$$ return viewport.pick(x,y);
        //#else
        return null;
        //#endif
    }
    int[] drawSelection(GuiDraw draw, MapExportBounds bounds, int grid, int fill, int border) {
        //#if MC==260300
        //$$ return viewport.drawSelection(draw.context(), bounds, grid, fill, border);
        //#else
        return null;
        //#endif
    }
    void export(FullscreenMapScreen parent, MapExportBounds bounds) {
        //#if MC==260300
        //$$ var request = viewport.exportRequest();
        //$$ if (request != null) cn.net.rms.confluxmap.compat.MinecraftAccess.setScreen(
        //$$     net.minecraft.client.Minecraft.getInstance(), new ReliefExportScreen(parent, request, bounds));
        //#endif
    }

    @Override public void close() {
        //#if MC==260300
        //$$ viewport.close();
        //#endif
    }
}
