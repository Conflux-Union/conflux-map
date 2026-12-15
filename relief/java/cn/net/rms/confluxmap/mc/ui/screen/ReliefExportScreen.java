package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.core.export.MapExportBounds;
import cn.net.rms.confluxmap.core.export.MapExportRequest;
import cn.net.rms.confluxmap.core.export.MapExportResolution;
import cn.net.rms.confluxmap.core.export.MapExportStatus;
import cn.net.rms.confluxmap.core.export.MapExportStatus.State;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import cn.net.rms.confluxmap.relief.ReliefPngExport;
import cn.net.rms.confluxmap.relief.render.gpu.MapCanvas;
import cn.net.rms.confluxmap.relief.render.gpu.MapTexture;
import cn.net.rms.confluxmap.relief.render.gpu.Sampling;
import java.awt.image.BufferedImage;
import java.util.concurrent.CompletableFuture;
//#if MC>=260102
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
//#endif
//#if MC<=12111
//$$ import net.minecraft.client.MinecraftClient;
//$$ import net.minecraft.text.Text;
//#endif
import org.slf4j.LoggerFactory;

/** Same controls and completion flow as flat PNGs, with a preview of the actual projected pixels. */
final class ReliefExportScreen extends MapExportScreen {
    private static final String KEY = "confluxmap.relief.png.";
    private static final int EDGE = 256;
    private static final int INPUT_SETTLE_TICKS = 4;
    private final ReliefPngExport terrain;
    private MapExportStatus state = MapExportStatus.idle();
    private MapExportRequest prepared;
    private MapExportRequest sourceRequest;
    private CompletableFuture<BufferedImage> source;
    private volatile int generation, sourceGeneration, progress;
    private int settle;
    private String error;
    private BufferedImage image;
    private MapTexture preview;

    ReliefExportScreen(FullscreenMapScreen parent, ReliefPngExport terrain, MapExportBounds bounds) {
        super(parent,bounds,MapExportResolution.ONE_BLOCK);
        this.terrain = terrain;
    }

    @Override boolean angled() { return true; }
    @Override MapExportStatus status() { return state; }
    @Override String invalidSizeKey() { return "confluxmap.map.relief.export_limit"; }
    @Override ImageSize imageSize(MapExportBounds selection, MapExportResolution quality) {
        if (image != null && prepared.bounds().equals(selection) && prepared.resolution() == quality)
            return new ImageSize(image.getWidth(),image.getHeight());
        var upper = terrain.size(selection,quality);
        return new ImageSize(upper.width(),upper.height());
    }

    @Override boolean canSubmit() {
        var b = parsedBounds();
        return image != null && b != null && b.equals(prepared.bounds()) && prepared.equals(requestFor(b));
    }

    boolean ready() { return editing() && image != null; }

    @Override public void tick() {
        if (!terrain.active()) {
            requestClose(null);
            return;
        }
        if (editing()) {
            var selection = parsedBounds();
            if (selection != null) {
                try {
                    terrain.size(selection,quality());
                } catch (IllegalArgumentException invalid) {
                    selection = null; // The common form disables Export and displays the size warning.
                }
            }
            var next = selection == null ? null : requestFor(selection);
            if (!java.util.Objects.equals(prepared,next)) {
                boolean sameSource = source != null && next != null && sourceRequest.bounds().equals(next.bounds())
                    && sourceRequest.annotations().equals(next.annotations());
                if (sameSource) clearPreview();
                else reset();
                prepared = next;
                settle = sameSource ? 1 : INPUT_SETTLE_TICKS;
            }
            if (prepared != null && settle > 0 && --settle == 0) prepare(prepared);
        }
        super.tick();
    }

    private void prepare(MapExportRequest request) {
        int job = generation;
        if (source == null) {
            int token = sourceGeneration;
            var base = terrain.sourceFor(request);
            sourceRequest = base;
            source = CompletableFuture.supplyAsync(() -> terrain.render(base,
                percent -> { if (token == sourceGeneration) progress = percent; }, () -> token != sourceGeneration));
        }
        int factor = request.resolution().blocksPerPixel()/sourceRequest.resolution().blocksPerPixel();
        source.thenApplyAsync(raw -> raw == null || job != generation ? null
                : ReliefPngExport.reduce(raw,factor,() -> job != generation))
            .whenCompleteAsync((result, failure) -> {
                if (job != generation) return;
                if (failure != null) error = failureMessage(failure);
                //#if MC>=260102
                else if (result == null) error = Component.translatable("confluxmap.map.relief.export_empty").getString();
                //#endif
                //#if MC>=12001 && MC<=12111
                //$$ else if (result == null) error = Text.translatable("confluxmap.map.relief.export_empty").getString();
                //#endif
                //#if MC<=11802
                //$$ else if (result == null) error = new net.minecraft.text.TranslatableText("confluxmap.map.relief.export_empty").getString();
                //#endif
                else {
                    image = result;
                    upload();
                }
            //#if MC>=260102
            }, Minecraft.getInstance());
            //#endif
            //#if MC<=12111
            //$$ }, MinecraftClient.getInstance());
            //#endif
    }

    private void upload() {
        int[] pixels = new int[EDGE*EDGE];
        for (int y=0; y<EDGE; y++) for (int x=0; x<EDGE; x++) {
            int c = image.getRGB((int)((long)x*image.getWidth()/EDGE), (int)((long)y*image.getHeight()/EDGE));
            pixels[y*EDGE+x] = (c & 0xff00ff00) | (c & 255) << 16 | (c >>> 16 & 255);
        }
        preview = MapTexture.create("Conflux PNG preview",EDGE,1);
        preview.write(0,0,0,EDGE,pixels);
    }

    private static String failureMessage(Throwable failure) {
        LoggerFactory.getLogger(ReliefExportScreen.class).error("Could not export 2.5D terrain",failure);
        //#if MC>=260102
        return Component.translatable("confluxmap.map.relief.export_failed").getString();
        //#endif
        //#if MC>=12001 && MC<=12111
        //$$ return Text.translatable("confluxmap.map.relief.export_failed").getString();
        //#endif
        //#if MC<=11802
        //$$ return new net.minecraft.text.TranslatableText("confluxmap.map.relief.export_failed").getString();
        //#endif
    }

    @Override void startJob(MapExportRequest request) {
        if (!request.equals(prepared) || image == null) {
            //#if MC>=260102
            state = new MapExportStatus(State.FAILED,0,0,null,Component.translatable(KEY+"changed").getString());
            //#endif
            //#if MC>=12001 && MC<=12111
            //$$ state = new MapExportStatus(State.FAILED,0,0,null,Text.translatable(KEY+"changed").getString());
            //#endif
            //#if MC<=11802
            //$$ state = new MapExportStatus(State.FAILED,0,0,null,new net.minecraft.text.TranslatableText(KEY+"changed").getString());
            //#endif
            return;
        }
        int job = generation;
        var snapshot = image;
        state = new MapExportStatus(State.ENCODING,0,0,null,null);
        CompletableFuture.supplyAsync(() -> terrain.save(snapshot, () -> job != generation))
            .whenCompleteAsync((path,failure) -> {
                if (job != generation) return;
                state = failure == null ? new MapExportStatus(State.COMPLETED,1,1,path,null)
                    : new MapExportStatus(State.FAILED,0,0,null,failureMessage(failure));
            //#if MC>=260102
            }, Minecraft.getInstance());
            //#endif
            //#if MC<=12111
            //$$ }, MinecraftClient.getInstance());
            //#endif
    }

    @Override void cancelJob() {
        reset();
        state = new MapExportStatus(State.CANCELLED,0,0,null,null);
    }

    private void reset() {
        sourceGeneration++;
        source = null;
        sourceRequest = null;
        progress = 0;
        clearPreview();
    }

    private void clearPreview() {
        generation++;
        prepared = null;
        image = null;
        error = null;
        if (preview != null) preview.close();
        preview = null;
    }

    @Override public void removed() {
        reset();
        super.removed();
    }

    @Override protected void renderContents(GuiDraw draw, int mx, int my, float delta) {
        super.renderContents(draw,mx,my,delta);
        if (!editing() || prepared == null) return;
        String message = error != null ? error : preview == null
            //#if MC>=260102
            ? Component.translatable(KEY+"preparing",progress).getString()
            : Component.translatable(KEY+"angle",terrain.angle(),
                Component.translatable(KEY+(terrain.cave() ? "cave" : "surface"))).getString();
            //#endif
            //#if MC>=12001 && MC<=12111
            //$$ ? Text.translatable(KEY+"preparing",progress).getString()
            //$$ : Text.translatable(KEY+"angle",terrain.angle(),
                //$$ Text.translatable(KEY+(terrain.cave() ? "cave" : "surface"))).getString();
            //#endif
            //#if MC<=11802
            //$$ ? new net.minecraft.text.TranslatableText(KEY+"preparing",progress).getString()
            //$$ : new net.minecraft.text.TranslatableText(KEY+"angle",terrain.angle(),
                //$$ new net.minecraft.text.TranslatableText(KEY+(terrain.cave() ? "cave" : "surface"))).getString();
            //#endif
        // Keep the shared coordinate fields and controls in place even at minimum GUI height.
        drawCentered(draw,message,height >= 266 ? 214 : 9,error == null ? 0xffdddddd : 0xffff7777);
        if (preview == null || height < 318) return;
        float scale = Math.min(276f/image.getWidth(), Math.min(160,height-270)/(float)image.getHeight());
        float w = scale*image.getWidth(), h = scale*image.getHeight();
        float x = (width-w)/2, y = 232;
        draw.fill((int)x-2,(int)y-2,(int)Math.ceil(x+w)+2,(int)Math.ceil(y+h)+2,0x990a0c12);
        //#if MC>=12001
        MapCanvas.of(draw.context()).rect(preview,Sampling.CLAMP_CRISP,x,y,x+w,y+h,0,0,1,1,-1);
        //#endif
        //#if MC<=11802
        //$$ MapCanvas.of(draw).rect(preview,Sampling.CLAMP_CRISP,x,y,x+w,y+h,0,0,1,1,-1);
        //#endif
    }
}
