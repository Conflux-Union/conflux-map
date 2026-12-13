package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.core.export.MapExportBounds;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import cn.net.rms.confluxmap.relief.ReliefPngExport;
import cn.net.rms.confluxmap.relief.render.gpu.MapCanvas;
import cn.net.rms.confluxmap.relief.render.gpu.MapTexture;
import cn.net.rms.confluxmap.relief.render.gpu.Sampling;
import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.Component;
import org.slf4j.LoggerFactory;

/** Edits a terrain-only export. Preview and save share the very same rendered pixels. */
final class ReliefExportScreen extends ConfluxScreen {
    private static final String KEY = "confluxmap.relief.png.";
    private static final int EDGE = 256;
    private final FullscreenMapScreen parent;
    private final ReliefPngExport request;
    private final MapExportDesktopActions desktop = MapExportDesktopActions.system();
    private final String[] coordinates;
    private final Button[] resolutions = new Button[3];
    private final EditBox[] inputs = new EditBox[4];
    private int density = 4, left, top, panel;
    private volatile int generation, progress;
    private Button refresh, save;
    private Component status;
    private boolean rendering, saving;
    private BufferedImage image;
    private MapTexture preview;
    private Path output;

    ReliefExportScreen(FullscreenMapScreen parent, ReliefPngExport request, MapExportBounds b) {
        super(Component.translatable(KEY+"title"));
        this.parent = parent;
        this.request = request;
        coordinates = new String[]{""+b.minX(), ""+b.minZ(), ""+b.maxX(), ""+b.maxZ()};
    }

    @Override protected void init() {
        clearWidgets();
        panel = Math.min(218, width/2 - 12);
        left = width/2 - panel - 4;
        top = Math.max(4, (height-174)/2);
        for (int i=0; i<4; i++) {
            int field = i;
            var input = new EditBox(font, left + (i%2)*(panel/2+2), top+36+(i/2)*23, panel/2-3, 19,
                Component.literal((i%2 == 0 ? "X" : "Z") + (i/2+1)));
            input.setMaxLength(10);
            input.setValue(coordinates[i]);
            input.setResponder(value -> { coordinates[field] = value; changed(); });
            inputs[i] = addRenderableWidget(input);
        }
        for (int i=0; i<3; i++) {
            int value = 1 << i;
            resolutions[i] = addRenderableWidget(Widgets.button(left+i*(panel/3+1), top+97, panel/3-2, 20,
                Component.literal(value+"×"), b -> { density = value; changed(); start(); }));
        }
        int w = (2*panel+8)/3;
        refresh = addRenderableWidget(Widgets.button(left, top+149, w-2, 20, Component.translatable(KEY+"preview"), b -> start()));
        save = addRenderableWidget(Widgets.button(left+w+1, top+149, w-2, 20, Component.translatable(KEY+"save"),
            b -> { if (output == null) saveImage(); else desktop.openDirectory(output); }));
        addRenderableWidget(Widgets.button(left+2*w+2, top+149, w-2, 20, Component.translatable("gui.back"), b -> onClose()));
        if (generation == 0) start();
        else controls();
    }

    private MapExportBounds bounds() {
        int[] values = new int[4];
        for (int i=0; i<4; i++) {
            try {
                values[i] = Integer.parseInt(coordinates[i]);
            } catch (NumberFormatException invalid) {
                return null;
            }
            if (Math.abs((long)values[i]) > 30_000_000) return null;
        }
        return MapExportBounds.between(values[0], values[1], values[2], values[3]);
    }

    private void changed() {
        generation++;
        rendering = false;
        release();
        output = null;
        var b = bounds();
        status = Component.translatable(b == null ? KEY+"invalid" : !request.fits(b,density) ? "confluxmap.map.relief.export_limit" : KEY+"changed");
        controls();
    }

    private void controls() {
        var b = bounds();
        refresh.active = !rendering && !saving && b != null && request.fits(b,density);
        save.active = ready();
        save.setMessage(Component.translatable(output == null ? KEY+"save" : "confluxmap.screen.map_export.open_folder"));
        for (int i=0; i<3; i++) resolutions[i].active = !saving && (1 << i) != density;
        for (var input : inputs) input.setEditable(!saving);
    }

    boolean ready() { return image != null && !saving; }

    private void start() {
        var b = bounds();
        if (b == null || !request.fits(b,density)) { changed(); return; }
        int job = ++generation;
        int resolution = density;
        release();
        output = null;
        desktop.resetForExport();
        progress = 0;
        rendering = true;
        controls();
        CompletableFuture.supplyAsync(() -> request.render(b, resolution,
            percent -> { if (job == generation) progress = percent; }, () -> job != generation))
            .whenCompleteAsync((result, error) -> {
                if (job != generation) return;
                rendering = false;
                if (error != null) failed(error);
                else if (result == null) status = Component.translatable("confluxmap.map.relief.export_empty");
                else {
                    image = result;
                    upload();
                    status = Component.translatable(KEY+"size",image.getWidth(),image.getHeight());
                }
                controls();
            }, Minecraft.getInstance());
    }

    private void upload() {
        int[] pixels = new int[EDGE*EDGE];
        for (int y=0; y<EDGE; y++) for (int x=0; x<EDGE; x++) {
            int c = image.getRGB(x*image.getWidth()/EDGE, y*image.getHeight()/EDGE);
            pixels[y*EDGE+x] = (c & 0xff00ff00) | (c & 255) << 16 | (c >>> 16 & 255);
        }
        preview = MapTexture.create("Conflux PNG preview",EDGE,1);
        preview.write(0,0,0,EDGE,pixels);
    }

    private void failed(Throwable error) {
        LoggerFactory.getLogger(ReliefExportScreen.class).error("Could not export 2.5D terrain", error);
        status = Component.translatable("confluxmap.map.relief.export_failed");
    }

    private void saveImage() {
        if (!ready()) return;
        var snapshot = image;
        int job = generation;
        saving = true;
        status = Component.translatable("confluxmap.map.relief.export_busy");
        controls();
        CompletableFuture.supplyAsync(() -> request.save(snapshot)).whenCompleteAsync((path,error) -> {
            if (error != null) failed(error);
            if (generation != job) return;
            saving = false;
            if (path != null) {
                output = path;
                status = Component.translatable("confluxmap.map.relief.export_done",path.getFileName().toString());
            }
            controls();
        }, Minecraft.getInstance());
    }

    private void release() {
        if (preview != null) preview.close();
        preview = null;
        image = null;
    }

    @Override public void tick() {
        super.tick();
        if (!request.active()) requestClose(null);
    }

    @Override public boolean isPauseScreen() { return false; }
    @Override public void onClose() { requestClose(parent); }
    @Override public void removed() { generation++; release(); super.removed(); }

    @Override protected void renderContents(GuiDraw draw, int mx, int my, float delta) {
        int right = width/2 + 4;
        centered(draw,getTitle(),width/2,top,width-8,0xffffffff);
        centered(draw,Component.translatable(KEY+"range"),left+panel/2,top+21,panel,0xffeeeeee);
        centered(draw,Component.translatable(KEY+"density"),left+panel/2,top+84,panel,0xffeeeeee);
        centered(draw,Component.translatable(KEY+"angle",request.angle(),
            Component.translatable(KEY+(request.cave() ? "cave" : "surface"))),right+panel/2,top+21,panel,0xffeeeeee);
        draw.fill(right,top+35,right+panel,top+119,0x990a0c12);
        if (preview != null) {
            float scale = Math.min((panel-4f)/image.getWidth(),80f/image.getHeight());
            float w = scale*image.getWidth(), h = scale*image.getHeight();
            float x = right+(panel-w)/2, y = top+77-h/2;
            MapCanvas.of(draw.context()).rect(preview,Sampling.CLAMP_CRISP,x,y,x+w,y+h,0,0,1,1,-1);
        } else {
            centered(draw,Component.translatable(KEY+"note"),right+panel/2,top+73,panel,0xffaaaaaa);
        }
        var label = rendering ? Component.translatable(KEY+"preparing", progress) : status;
        if (desktop.openState() == MapExportDesktopActions.OpenState.FAILED)
            label = Component.translatable("confluxmap.screen.map_export.open_folder_failed");
        if (label != null) centered(draw,label,width/2,top+129,width-8,output != null ? 0xff99ff99 : 0xffeeeeee);
    }

    private void centered(GuiDraw draw, Component text, int x, int y, int w, int color) {
        String line = font.plainSubstrByWidth(text.getString(),w);
        draw.drawTextWithShadow(font,line,x-font.width(line)/2,y,color);
    }
}
