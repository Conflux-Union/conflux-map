package cn.net.rms.confluxmap.relief;

import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.export.MapExportBounds;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.store.ColumnStore;
import cn.net.rms.confluxmap.core.tile.ReliefMap;
import cn.net.rms.confluxmap.core.tile.TileService;
import cn.net.rms.confluxmap.core.tile.TurningSurface;
import cn.net.rms.confluxmap.relief.bake.*;
import cn.net.rms.confluxmap.relief.render.*;
import cn.net.rms.confluxmap.relief.render.gpu.MapCanvas;
import cn.net.rms.confluxmap.relief.render.gpu.MapTexture;
import cn.net.rms.confluxmap.relief.render.gpu.Sampling;
//#if MC>=260102
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
//#endif
//#if MC<=12111
//$$ import net.minecraft.client.MinecraftClient;
//#endif
//#if MC>=12001 && MC<=12111
//$$ import net.minecraft.client.gui.DrawContext;
//#endif
//#if MC<=11802
//$$ import cn.net.rms.confluxmap.mc.ui.GuiDraw;
//#endif

public final class ReliefViewport implements AutoCloseable {
    private MapViewport renderer = new MapViewport();
    private MapLevel owner;
    // Keep both surface caches warm across a drag. Neither path changes the bake or the disk style.
    private final TerrainPreview detailed = new TerrainPreview();
    private final TerrainPreview low = new TerrainPreview(true);
    private TerrainPreview preview = detailed;
    private boolean light;
    private final ReliefSelection selection = new ReliefSelection();
    private MapViewport.View view;
    private ReliefMap.Camera coordinatePlane;
    private TurningSurface surface;
    private MapTexture surfaceTexture;

    public boolean liveProjection() { return renderer.turning != null; }

    private void releaseSurface() {
        if (surfaceTexture != null) surfaceTexture.close();
        surfaceTexture = null;
        surface = null;
        renderer.turning = null;
    }

    //#if MC>=260102
    public void draw(GuiGraphicsExtractor gui, ReliefMap.Camera camera, int quarter, float turn, boolean rotationEnabled,
    //#endif
    //#if MC>=12001 && MC<=12111
    //$$ public void draw(DrawContext gui, ReliefMap.Camera camera, int quarter, float turn, boolean rotationEnabled,
    //#endif
    //#if MC<=11802
    //$$ public void draw(GuiDraw gui, ReliefMap.Camera camera, int quarter, float turn, boolean rotationEnabled,
    //#endif
                     boolean dragging, ColumnStore store, TileService tiles,
                     int minY, int maxY, ConfluxConfig config, MapLayer layer) {
        MapLevel map = ReliefSession.map();
        Facing facing = Facing.NORTH.next(quarter);
        if (map != owner || facing != Projection.facing()) {
            if (map != owner) releaseSurface();
            ReliefSession.face(facing);
            renderer.close();
            renderer = new MapViewport();
            detailed.close();
            low.close();
            selection.close();
            view = null;
            owner = map;
        }
        if (map == null || BlockLooks.get() == null || camera.width() <= 0 || camera.height() <= 0) return;
        //#if MC>=260102
        var player = Minecraft.getInstance().player;
        //#endif
        //#if MC<=12111
        //$$ var player = MinecraftClient.getInstance().player;
        //#endif
        int cut = switch (layer.type()) {
            case CAVE_SLICE, NETHER_SLICE -> layer.param();
            case CAVE_AUTO, NETHER_CURRENT -> ReliefSession.caveLayer(player.getBlockY());
            default -> config.reliefCaves ? ReliefSession.caveLayer(player.getBlockY()) : TileKey.SURFACE;
        };
        //#if MC>=12101
        if (cut != TileKey.SURFACE) cut = Math.clamp(cut, minY, maxY);
        //#endif
        //#if MC==12006
        //$$ if (cut != TileKey.SURFACE) cut = net.minecraft.util.math.MathHelper.clamp(cut, minY, maxY);
        //#endif
        //#if MC<=12001
        //$$ if (cut != TileKey.SURFACE) cut = cn.net.rms.confluxmap.core.util.Clamp.clamp(cut, minY, maxY);
        //#endif
        boolean nextLight = (dragging || config.reliefQuality == ConfluxConfig.ReliefQuality.LOW)
            && cut == TileKey.SURFACE && !map.roofless();
        var terrain = layer.type() == MapLayer.Type.END_SURFACE ? ReliefSession.surfaceColumns() : store;
        // Keep the same projection throughout the gesture, including the magnetic snap at 0°.
        boolean live = nextLight && (dragging || turn != 0) && terrain != null;
        if (light != nextLight || live != liveProjection()) {
            selection.close();
            light = nextLight;
            preview = light ? low : detailed;
        }
        if (light && !live) preview.balanced(true);
        // A blank column still has X/Z. Keep protected, unexplored cave cells unpickable.
        coordinatePlane = cut != TileKey.SURFACE && map.fogOfWar() ? null : camera;
        view = new MapViewport.View(0,0,camera.width(),camera.height(),Projection.u(camera.x(), camera.z()),
            Projection.v(camera.x(), camera.referenceY(), camera.z()),1/camera.scale(),cut,false,false,turn);
        var ground = view.ground();
        renderer.fog = config.reliefFog;
        renderer.detailRadius = config.reliefAutoRange ? Double.POSITIVE_INFINITY : config.reliefRadius * 16.0;
        renderer.preview = cut == TileKey.SURFACE ? preview : null;
        map.takeFinished(3);
        if (live) {
            if (surface == null) surface = new TurningSurface();
            int oldSize = surface.size();
            if (surface.update(camera, turn - quarter * Math.PI / 2, terrain, minY, maxY,
                    config.reliefRotationLighting, MapStyle.get())) {
                if (surface.size() != oldSize) {
                    if (surfaceTexture != null) surfaceTexture.close();
                    surfaceTexture = MapTexture.create("Conflux turning terrain", surface.size(), 1);
                }
                surfaceTexture.write(0,0,0,surface.size(),surface.pixels());
            }
            tiles.setViewport(ReliefSession.surfaceLayer(), 0, surface.minRegionX(), surface.maxRegionX(),
                surface.minRegionZ(), surface.maxRegionZ());
            renderer.turning = surface;
            // The pixels already include yaw. Use an unturned canvas for both the image and fog.
            renderer.drawPreview = () -> MapCanvas.of(gui).rect(surfaceTexture, Sampling.CLAMP_CRISP,
                0,0,camera.width(),camera.height(),0,0,surface.fractionX(),surface.fractionY(),-1);
            renderer.draw(gui, map, new MapViewport.View(0,0,view.width(),view.height(),view.centerU(),view.centerV(),view.zoom(),cut));
            renderer.drawPreview = null;
            return;
        }
        // Returning to baked tiles ends live picking immediately. Reuse the world-space
        // lighting between drags until the user exits rotation or leaves the surface.
        renderer.turning = null;
        if (surface != null && (!rotationEnabled || cut != TileKey.SURFACE || !config.reliefRotationLighting))
            releaseSurface();
        if (cut == TileKey.SURFACE) {
            int x0 = (int)Math.floor(ground.minU()) >> 8;
            int x1 = (int)Math.floor(ground.minU() + ground.width() / ground.zoom()) >> 8;
            int z0 = (int)Math.floor(Projection.zAt(ground.minV(), minY)) >> 8;
            int z1 = (int)Math.ceil(Projection.zAt(ground.minV() + ground.height() / ground.zoom(), maxY + 1.0)) >> 8;
            int ax = facing.worldBlockX(x0, z0), az = facing.worldBlockZ(x0, z0);
            int bx = facing.worldBlockX(x1, z1), bz = facing.worldBlockZ(x1, z1);
            tiles.setViewport(ReliefSession.surfaceLayer(), 0, Math.min(ax,bx), Math.max(ax,bx), Math.min(az,bz), Math.max(az,bz));
        }
        renderer.drawPreview = () -> preview.draw(map,renderer.detailRadius,terrain,minY,maxY,ground.canvas(gui),ground,1);
        renderer.draw(gui,map,view);
        renderer.drawPreview = null;
    }

    public ReliefMap.Point pick(double x,double y) {
        var map = ReliefSession.map();
        if (map == null || map != owner || view == null || !Double.isFinite(x) || !Double.isFinite(y)
                || x < 0 || y < 0 || x >= view.width() || y >= view.height()) return null;
        if (liveProjection()) return surface.pick(x,y);
        if (view.turn() != 0) {
            double dx = x - view.width() * .5, dy = y - view.height() * .5;
            double cos = Math.cos(view.turn()), sin = Math.sin(view.turn());
            x = view.width() * .5 + cos * dx + sin * dy;
            y = view.height() * .5 + cos * dy - sin * dx;
        }
        double u = view.minU() + x/view.zoom(), v = view.minV() + y/view.zoom();
        var key = new TileKey(view.layer(),(int)Math.floor(u/Projection.TILE_UNITS),(int)Math.floor(v/Projection.TILE_UNITS));
        var tile = map.peek(key);
        int cells = Projection.COVERAGE_CELLS;
        if (preview.useDetail(u,v)
                && (light || Math.abs(u-view.centerU()) <= renderer.detailRadius && Math.abs(v-view.centerV()) <= renderer.detailRadius*Projection.sin())
                && tile != null && tile.coverage((int)((u-key.minU()) / key.units()*cells),(int)((v-key.minV())/key.units()*cells)) > 0) {
            var pos = MapPick.standingSpot(map,BlockLooks.get(),u,v,view.layer(),map.fogOfWar());
            if (pos == null && view.layer() == TileKey.SURFACE) {
                var store = map.savedMap();
                if (store != null) {
                    pos = tile.savedSpot(store, key, u, v);
                }
            }
            if (pos != null) {
                var world = Projection.facing().worldPos(pos);
                return new ReliefMap.Point(world.getX(), world.getZ(), world.getY()-1);
            }
        }
        var coarse = view.layer() == TileKey.SURFACE ? preview.pick(u,v) : null;
        if (coarse == null && coordinatePlane == null) return null;
        // Do not invent a landing height. Conflux resolves it after the destination loads.
        int tx = (int)Math.floor(u);
        int tz = coarse != null ? coarse.z() : (int)Math.floor(Projection.zAt(v, coordinatePlane.referenceY()));
        Facing facing = Projection.facing();
        return new ReliefMap.Point(facing.worldBlockX(tx,tz), facing.worldBlockZ(tx,tz));
    }
    //#if MC>=260102
    public int[] drawSelection(GuiGraphicsExtractor gui, MapExportBounds bounds, int grid, int fill, int border) {
    //#endif
    //#if MC>=12001 && MC<=12111
    //$$ public int[] drawSelection(DrawContext gui, MapExportBounds bounds, int grid, int fill, int border) {
    //#endif
    //#if MC<=11802
    //$$ public int[] drawSelection(GuiDraw gui, MapExportBounds bounds, int grid, int fill, int border) {
    //#endif
        if (view == null || owner == null || owner != ReliefSession.map()) return null;
        if (liveProjection()) {
            selection.drawTurning(MapCanvas.of(gui), view, surface, bounds, Argb.toAbgr(grid),
                Argb.toAbgr(fill), Argb.toAbgr(border));
            return bounds == null || selection.labelX() < 0 ? null : new int[]{selection.labelX(), selection.labelY()};
        }
        var ground = view.ground();
        selection.draw(ground.canvas(gui), owner, ground, renderer.preview, coordinatePlane,
            bounds == null ? null : Projection.facing().bounds(bounds), Argb.toAbgr(grid),
            Argb.toAbgr(fill), Argb.toAbgr(border));
        if (bounds == null || selection.labelX() < 0) return null;
        double u = ground.minU() + selection.labelX() / ground.zoom();
        double v = ground.minV() + selection.labelY() / ground.zoom();
        return new int[]{Math.round(view.screenX(u,v)), Math.round(view.screenY(u,v))};
    }

    public ReliefPngExport exportRequest() {
        return view != null && owner != null && owner == ReliefSession.map()
            ? new ReliefPngExport(owner, view) : null;
    }

    @Override public void close() {
        releaseSurface();
        renderer.close();
        detailed.close();
        low.close();
        selection.close();
        if (owner == ReliefSession.map()) ReliefSession.face(Facing.NORTH);
    }
}
