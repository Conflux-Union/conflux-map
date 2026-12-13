package cn.net.rms.confluxmap.relief;

import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.export.MapExportBounds;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.store.ColumnStore;
import cn.net.rms.confluxmap.core.tile.ReliefMap;
import cn.net.rms.confluxmap.core.tile.TileService;
import cn.net.rms.confluxmap.relief.bake.*;
import cn.net.rms.confluxmap.relief.render.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;

public final class ReliefViewport implements AutoCloseable {
    private MapViewport renderer = new MapViewport();
    private MapLevel owner;
    private final TerrainPreview preview = new TerrainPreview();
    private final ReliefSelection selection = new ReliefSelection();
    private MapViewport.View view;

    public void draw(GuiGraphicsExtractor gui, ReliefMap.Camera camera, ColumnStore store, TileService tiles,
                     int minY, int maxY, ConfluxConfig config, MapLayer layer) {
        MapLevel map = ReliefSession.map();
        if (map != owner) {
            renderer.close();
            renderer = new MapViewport();
            preview.close();
            selection.close();
            view = null;
            owner = map;
        }
        if (map == null || BlockLooks.get() == null) return;
        var player = Minecraft.getInstance().player;
        int cut = switch (layer.type()) {
            case CAVE_SLICE, NETHER_SLICE -> layer.param();
            case CAVE_AUTO, NETHER_CURRENT -> ReliefSession.caveLayer(player.getBlockY());
            default -> config.reliefCaves ? ReliefSession.caveLayer(player.getBlockY()) : TileKey.SURFACE;
        };
        if (cut != TileKey.SURFACE) cut = Math.clamp(cut, minY, maxY);
        view = new MapViewport.View(0,0,camera.width(),camera.height(),camera.x(),
            Projection.v(camera.referenceY(),camera.z()),1/camera.scale(),cut);
        int x0 = (int)Math.floor(camera.worldX(0)) >> 8, x1 = (int)Math.floor(camera.worldX(camera.width())) >> 8;
        int z0 = (int)Math.floor(camera.worldZ(0,minY)) >> 8, z1 = (int)Math.ceil(camera.worldZ(camera.height(),maxY+1.0)) >> 8;
        if (cut == TileKey.SURFACE) tiles.setViewport(MapLayer.SURFACE,0,x0,x1,z0,z1);
        renderer.fog = config.reliefFog;
        renderer.detailRadius = config.reliefAutoRange ? Double.POSITIVE_INFINITY : config.reliefRadius * 16.0;
        renderer.preview = cut == TileKey.SURFACE ? preview : null;
        renderer.drawPreview = () -> preview.draw(map,renderer.detailRadius,store,minY,maxY,view.canvas(gui),view);
        map.takeFinished(3);
        renderer.draw(gui,map,view);
        renderer.drawPreview = null;
    }

    public ReliefMap.Point pick(double x,double y) {
        var map = ReliefSession.map();
        if (map == null || map != owner || view == null || x < 0 || y < 0 || x >= view.width() || y >= view.height()) return null;
        double u = view.minU() + x/view.zoom(), v = view.minV() + y/view.zoom();
        var key = new TileKey(view.layer(),(int)Math.floor(u/Projection.TILE_UNITS),(int)Math.floor(v/Projection.TILE_UNITS));
        var tile = map.peek(key);
        int cells = Projection.COVERAGE_CELLS;
        if (Math.abs(u-view.centerU()) <= renderer.detailRadius && Math.abs(v-view.centerV()) <= renderer.detailRadius*Projection.sin()
                && tile != null && tile.coverage((int)((u-key.minU()) / key.units()*cells),(int)((v-key.minV())/key.units()*cells)) > 0) {
            var pos = MapPick.standingSpot(map.world(),BlockLooks.get(),u,v,view.layer(),map.fogOfWar());
            if (pos == null && view.layer() == TileKey.SURFACE) {
                var store = map.savedMap();
                if (store != null) {
                    var spot = tile.savedSpot(store, key, u, v);
                    if (spot != null) pos = Projection.facing().worldPos(spot);
                }
            }
            if (pos != null) return new ReliefMap.Point(pos.getX(),pos.getZ(),pos.getY()-1);
        }
        return view.layer() == TileKey.SURFACE ? preview.pick(u,v) : null;
    }
    public int[] drawSelection(GuiGraphicsExtractor gui, MapExportBounds bounds, int grid, int fill, int border) {
        if (view == null || owner == null || owner != ReliefSession.map()) return null;
        selection.draw(view.canvas(gui), owner, view, renderer.preview, bounds, Argb.toAbgr(grid),
            Argb.toAbgr(fill), Argb.toAbgr(border));
        return bounds == null || selection.labelX() < 0 ? null : new int[]{selection.labelX(), selection.labelY()};
    }

    @Override public void close() { renderer.close(); preview.close(); selection.close(); }
}
