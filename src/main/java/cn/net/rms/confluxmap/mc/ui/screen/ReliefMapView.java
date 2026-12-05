package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.compat.NativeImages;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.store.ColumnStore;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import cn.net.rms.confluxmap.core.tile.ReliefMap;
import cn.net.rms.confluxmap.core.tile.TileService;
import cn.net.rms.confluxmap.mc.render.TextureBinds;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import cn.net.rms.confluxmap.core.tile.ReliefGeometry;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.minecraft.client.texture.NativeImageBackedTexture;

/** Screen-owned CPU baker. Only the client thread uploads or retires the texture. */
final class ReliefMapView implements AutoCloseable {
    private record Revision(RegionColumns region, int version) {}
    private record Request(ReliefMap.Camera camera, List<Revision> regions, int minY, int maxY, long detailRevision,
                           ReliefMap.Style style) {}
    //#if MC==260300
    //$$ private final ReliefChunkCapture capture = new ReliefChunkCapture();
    //#endif
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "Conflux Map relief");
        thread.setDaemon(true);
        return thread;
    });
    private CompletableFuture<ReliefMap.Frame> pending;
    private Request last;
    private long nextCheck;
    private ReliefMap.Frame frame;
    private NativeImageBackedTexture texture;
    private ColumnStore source;
    private ReliefMap.Camera display;

    void draw(GuiDraw draw, ReliefMap.Camera camera, ColumnStore store,
              TileService tiles, int minY, int maxY, ConfluxConfig config) {
        display = camera;
        if (store != source) {
            if (pending != null) pending.cancel(false);
            pending = null;
            frame = null;
            last = null;
            nextCheck = 0;
            source = store;
        }
        if (pending != null && pending.isDone()) {
            ReliefMap.Frame ready = pending.join();
            pending = null;
            if (ready != null) upload(ready);
        }
        long detailRevision = 0;
        double guiScale = 1;
        //#if MC==260300
        //$$ capture.update(camera, config.reliefAutoRange, config.reliefRadius);
        //$$ detailRevision = capture.revision();
        //$$ guiScale = net.minecraft.client.Minecraft.getInstance().getWindow().getGuiScale();
        //#endif
        long now = System.nanoTime();
        if (pending == null && now >= nextCheck) {
            nextCheck = now + 125_000_000L;
            double reduction = Math.max(1 / guiScale, Math.max(camera.width() / 1280.0, camera.height() / 800.0));
            var raster = new ReliefMap.Camera(camera.x(), camera.z(), camera.referenceY(), camera.scale() * reduction,
                (int) Math.ceil(camera.width() / reduction), (int) Math.ceil(camera.height() / reduction));
            int x0 = (int) Math.floor(raster.worldX(0)) >> 8;
            int x1 = (int) Math.floor(raster.worldX(raster.width())) >> 8;
            int z0 = ((int) Math.floor(raster.worldZ(0, minY)) - 1) >> 8;
            int z1 = ((int) Math.ceil(raster.worldZ(raster.height(), maxY + 1.0)) + 1) >> 8;
            tiles.setViewport(MapLayer.SURFACE, 0, x0, x1, z0, z1);
            List<Revision> versions = new ArrayList<>();
            for (int z = z0; z <= z1; z++) {
                for (int x = x0; x <= x1; x++) {
                    RegionColumns region = store.region(x, z);
                    if (region != null) versions.add(new Revision(region, region.version()));
                }
            }
            var style = new ReliefMap.Style(config.reliefFancy, config.reliefOutlines, config.reliefRoundedFog);
            Request request = new Request(raster, versions, minY, maxY, detailRevision, style);
            if (!request.equals(last)) {
                last = request;
                //#if MC==260300
                //$$ var geometry = capture.snapshot();
                //#else
                Map<Long, ReliefGeometry.Tile> geometry = Map.of();
                //#endif
                pending = CompletableFuture.supplyAsync(() -> ReliefMap.render(raster, store, minY, maxY, geometry, style), worker);
            }
        }
        if (frame == null) return;
        var image = frame.camera;
        float scale = (float) (image.scale() / camera.scale());
        draw.flushGui();
        TextureBinds.beginTexturedQuads();
        //#if MC>=12108
        //$$ TextureBinds.bindTexture(texture.getGlTextureView());
        //#elseif MC>=12105
        //$$ TextureBinds.bindTexture(texture.getGlTexture());
        //#else
        TextureBinds.bindTexture(texture.getGlId());
        //#endif
        GuiDraw.drawTexturedQuad(draw.matrices(), (float) left(), (float) top(),
            image.width() * scale, image.height() * scale, 0, 0, 1, 1, 0xFFFFFFFF);
    }

    private double left() {
        return display.screenX(frame.camera.worldX(0));
    }

    private double top() {
        return display.screenY(frame.camera.worldZ(0, display.referenceY()), display.referenceY());
    }

    ReliefMap.Point pick(double x, double y) {
        if (frame == null) return null;
        double factor = display.scale() / frame.camera.scale();
        return frame.pick((x - left()) * factor, (y - top()) * factor);
    }

    private void upload(ReliefMap.Frame ready) {
        int width = ready.camera.width(), height = ready.camera.height();
        if (frame == null || frame.camera.width() != width || frame.camera.height() != height) {
            if (texture != null) texture.close();
            //#if MC>=12105
            //$$ texture = new NativeImageBackedTexture("Conflux Map relief", width, height, false);
            //#else
            texture = new NativeImageBackedTexture(width, height, false);
            //#endif
        }
        var image = texture.getImage();
        for (int y = 0; y < height; y++)
            for (int x = 0; x < width; x++) NativeImages.setArgb(image, x, y, ready.colors[y * width + x]);
        texture.upload();
        frame = ready;
    }

    @Override
    public void close() {
        worker.shutdownNow();
        //#if MC==260300
        //$$ capture.close();
        //#endif
        if (texture != null) texture.close();
    }
}
