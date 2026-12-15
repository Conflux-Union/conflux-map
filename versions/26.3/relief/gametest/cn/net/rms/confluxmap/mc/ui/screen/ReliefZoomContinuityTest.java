package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.relief.Projection;
import cn.net.rms.confluxmap.relief.ReliefSession;
import cn.net.rms.confluxmap.relief.bake.TileKey;
import cn.net.rms.confluxmap.relief.render.MapLevel;
import cn.net.rms.confluxmap.relief.render.MapMemory;
import cn.net.rms.confluxmap.relief.render.MapViewport;
import cn.net.rms.confluxmap.relief.bake.TileBaker;
import cn.net.rms.confluxmap.relief.bake.TileImage;
import cn.net.rms.confluxmap.relief.render.MapTile;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import javax.imageio.ImageIO;
import java.util.Set;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;

/** Real wheel input over ordinary generated terrain; checks the mask consumed by the fog shader on every rebuild. */
public final class ReliefZoomContinuityTest implements FabricClientGameTest, MapViewport.MaskWatch {
    private FullscreenMapScreen screen;
    private double minU, minV, maxU, maxV;
    private int sampled, lost, builds;
    private final Set<Integer> levels = new HashSet<>();

    @Override public void started() {}
    @Override public void finished() {}
    @Override public void remembered(MapMemory memory, int lod, double u, double v, double texel, float[] values) {}

    @Override public void sampled(MapLevel map, int layer, int lod, double u0, double v0, double texel,
                                  boolean coarse, boolean near, int nearU, int nearV, int[] mask) {
        var cam = screen.reliefCamera();
        double centerV = Projection.v(cam.referenceY(), cam.z());
        int size = (int)Math.sqrt(mask.length);
        int holes = 0;
        for (int j = 0; j < size; j++) {
            double v = v0 + (j + .5) * texel;
            if (v < minV || v > maxV || Math.abs(v-centerV) > cam.height()*.45*cam.scale()) continue;
            for (int i = 0; i < size; i++) {
                double u = u0 + (i+.5)*texel;
                if (u < minU || u > maxU || Math.abs(u-cam.x()) > cam.width()*.45*cam.scale()) continue;
                var key = new TileKey(layer,(int)Math.floor(u/Projection.TILE_UNITS),(int)Math.floor(v/Projection.TILE_UNITS));
                var tile = map.peek(key);
                if (tile == null || tile.texture() == null || tile.coverage((int)((u-key.minU())/2),(int)((v-key.minV())/2)) < 1) continue;
                sampled++;
                if ((mask[j*size+i] & 255) == 0) holes++;
            }
        }
        if (holes > 0 && lost == 0) System.out.printf("ZOOM_FIRST_HOLE lod=%d scale=%.3f samples=%d%n",lod,cam.scale(),holes);
        lost += holes;
        builds++;
        levels.add(lod);
    }

    private MapViewport.View view() {
        var c = screen.reliefCamera();
        return new MapViewport.View(0, 0, screen.width, screen.height, c.x(), Projection.v(c.referenceY(),c.z()), 1/c.scale(), TileKey.SURFACE);
    }

    private void scroll(int direction, int count) {
        for (int i=0; i<count; i++) screen.mouseScrolled(screen.width*.5, screen.height*.5, 0, direction);
    }

    private static void upload(MapTile tile, TileImage image) {
        try {
            var method = MapTile.class.getDeclaredMethod("upload", TileImage.class);
            method.setAccessible(true);
            method.invoke(tile, image);
        } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }

    private static int background(Path screenshot, int[] area) {
        try {
            var image = ImageIO.read(screenshot.toFile());
            int x = area[0]*image.getWidth()/area[2], y = area[1]*image.getHeight()/area[3];
            int matches = 0;
            for (int j=y-8; j<y+8; j++) for (int i=x-8; i<x+8; i++)
                if ((image.getRGB(i,j) & 0xffffff) == 0x8c99ab) matches++;
            return matches;
        } catch (java.io.IOException e) { throw new AssertionError(e); }
    }

    /** Freeze the normal overview at the legal intermediate state where one of its four inputs is pending. */
    private void pendingQuadrant(ClientGameTestContext ctx) {
        var child = new TileKey(TileKey.SURFACE, -1, -1);
        var parent = child.parent();
        ctx.runOnClient(mc -> {
            screen.jumpToCoordinates(0,0);
            screen.setScaleForTest(1);
            while (MapViewport.lodFor(ReliefSession.map(), view()) == 0 && screen.reliefCamera().scale() < 4) scroll(-1,1);
            if (MapViewport.lodFor(ReliefSession.map(), view()) != 1) throw new AssertionError("Expected first overview");
        });
        ctx.waitFor(mc -> {
            var map=ReliefSession.map();
            var tile=map.peek(parent);
            var detail=map.peek(child);
            return tile != null && detail != null && tile.coverage(48,48)==1 && detail.coverage(32,32)==1;
        },1800);
        var store = ctx.computeOnClient(mc -> ReliefSession.map().savedMap());
        int[] full = store.read(parent);
        int[] partial = full.clone();
        int size = Projection.TILE_PIXELS;
        for (int y=size/2; y<size; y++) Arrays.fill(partial,y*size+size/2,(y+1)*size,0);
        var complete = TileBaker.image(parent,full);
        var pending = TileBaker.image(parent,partial);
        double scale = ctx.computeOnClient(mc -> screen.reliefCamera().scale());
        try {
            ctx.runOnClient(mc -> screen.setScaleForTest(1));
            ctx.waitTick();
            ctx.runOnClient(mc -> {
                upload(ReliefSession.map().peek(parent), pending);
                while (screen.reliefCamera().scale()<scale-1e-6) scroll(-1,1);
            });
            ctx.waitTick();
            ctx.takeScreenshot("zoom-normal-pending-fog");
            ctx.runOnClient(mc -> ConfluxMapClient.get().config().reliefFog=false);
            ctx.waitTicks(2);
            int[] area = ctx.computeOnClient(mc -> {
                if (ReliefSession.map().peek(parent).coverage(48,48)!=0) throw new AssertionError("Pending overview refreshed before capture");
                return new int[]{(int)view().screenX(-64), (int)view().screenY(-64), screen.width, screen.height};
            });
            int blank = background(ctx.takeScreenshot("zoom-normal-pending-terrain"),area);
            System.out.printf("ZOOM_PENDING blank_pixels=%d/256 hidden_samples=%d%n",blank,lost);
            if (blank != 0) throw new AssertionError("Real terrain replaced by background during zoom");
        } finally {
            ctx.runOnClient(mc -> {
                upload(ReliefSession.map().peek(parent), complete);
                ConfluxMapClient.get().config().reliefFog=true;
            });
        }
    }

    @Override public void runTest(ClientGameTestContext ctx) {
        var config = ConfluxMapClient.get().config();
        var before = config.copy();
        int distance = ctx.computeOnClient(mc -> mc.options.renderDistance().get());
        int guiScale = ctx.computeOnClient(mc -> mc.options.guiScale().get());
        ctx.runOnClient(mc -> {
            mc.options.renderDistance().set(20);
            mc.options.guiScale().set(2);
            mc.resizeGui();
            config.reliefDefaultView = true;
            config.reliefAutoRange = true;
            config.reliefFog = true;
            config.reliefCaves = false;
        });
        try (var fixture = ctx.worldBuilder().setUseConsistentSettings(false).adjustSettings(settings -> {
            settings.setSeed("146008555");
            settings.setWorldType(settings.getNormalPresetList().getFirst());
        }).create()) {
            var server = fixture.getServer();
            int height = server.computeOnServer(s -> {
                if (!(s.overworld().getChunkSource().getGenerator() instanceof NoiseBasedChunkGenerator))
                    throw new AssertionError("Expected normal terrain generator");
                s.getPlayerList().setViewDistance(20);
                return s.overworld().getHeight(Heightmap.Types.WORLD_SURFACE, 0, 0);
            });
            server.runCommand("gamemode creative @p");
            server.runCommand("tp @p 0.5 " + height + " 0.5");
            ctx.waitFor(mc -> mc.player != null && Math.abs(mc.player.getX()-.5) < 1 && ReliefSession.map()!=null,1200);
            ctx.setScreen(() -> new FullscreenMapScreen(null));
            screen = ctx.computeOnClient(mc -> (FullscreenMapScreen)mc.gui.screen());
            ctx.runOnClient(mc -> {
                screen.jumpToCoordinates(0,0);
                screen.setScaleForTest(1);
                var camera = screen.reliefCamera();
                double centerV = Projection.v(camera.referenceY(), camera.z());
                minU = -150; maxU = 150; minV = centerV-96; maxV = centerV+96;
                MapViewport.watchMasksForTests(this);
            });
            // Scroll once during the initial stream as well as repeatedly after the centre is detailed.
            for (int direction : new int[]{-1,1}) {
                for (int step=0; step<7; step++) {
                    ctx.runOnClient(mc -> scroll(direction,1));
                    ctx.waitTick();
                }
            }
            ctx.waitFor(mc -> {
                for (double z = minV+32; z <= maxV-32; z+=16) for (double x=minU+40; x<=maxU-40; x+=16) {
                    var k = new TileKey(TileKey.SURFACE,(int)Math.floor(x/128),(int)Math.floor(z/128));
                    var tile = ReliefSession.map().peek(k);
                    if (tile == null || tile.coverage((int)((x-k.minU())/2),(int)((z-k.minV())/2)) < 1) return false;
                }
                return true;
            },3600);
            ctx.takeScreenshot("zoom-normal-before");
            for (int pass=0; pass<3; pass++) {
                for (int direction : new int[]{-1, 1}) {
                    for (int step=0; step<7; step++) {
                        ctx.runOnClient(mc -> screen.mouseScrolled(screen.width*.52,screen.height*.48,0,direction));
                        ctx.waitTick();
                        if (pass==0 && step==5 && direction<0) ctx.takeScreenshot("zoom-normal-transition");
                    }
                }
            }
            ctx.takeScreenshot("zoom-normal-return");
            System.out.printf("ZOOM_NORMAL builds=%d levels=%s known_samples=%d hidden_samples=%d%n",builds,levels,sampled,lost);
            pendingQuadrant(ctx);
            if (levels.size()<2 || sampled==0 || lost!=0) throw new AssertionError("Zoom lost known terrain or never crossed levels");
        } finally {
            ctx.runOnClient(mc -> {
                MapViewport.watchMasksForTests(null);
                config.reliefDefaultView=before.reliefDefaultView;
                config.reliefAutoRange=before.reliefAutoRange;
                config.reliefFog=before.reliefFog;
                config.reliefCaves=before.reliefCaves;
                mc.options.renderDistance().set(distance);
                mc.options.guiScale().set(guiScale);
                mc.resizeGui();
            });
        }
    }
}
