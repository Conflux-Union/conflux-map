package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.relief.Projection;
import cn.net.rms.confluxmap.relief.ReliefSession;
import cn.net.rms.confluxmap.relief.bake.TileKey;
import java.lang.reflect.*;
import java.util.Locale;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

/** Drives both real map screens; the comparison jar is test-only and optional. */
public final class ReliefBenchmark implements FabricClientGameTest {
    private static final boolean PORT = "port".equals(System.getProperty("confluxmap.relief.bench"));
    private static final String MODE = PORT ? "port" : "upstream";
    private static final String REF = "dev.diorama.";
    private static final String PKG = PORT ? "cn.net.rms.confluxmap.relief." : REF;
    private Screen screen;
    private Object level;
    private Constructor<?> key;
    private Method peek, coverage;
    private double scale, u, v;
    private int ground = 120;

    private static Object call(String name, String method) {
        try { return Class.forName(name).getMethod(method).invoke(null); }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }

    private boolean snapshotsReady() {
        var port = ReliefSession.map();
        var original = call(REF+"MapSession","get");
        if (original == null || port == null || port.chunkCount() < 1600) return false;
        var roof = port.worldChunk(0,0);
        if (roof == null || roof.surface(0,0) < 119) return false;
        try {
            var theirMap = original.getClass().getMethod("map").invoke(original);
            if ((int)theirMap.getClass().getMethod("chunkCount").invoke(theirMap) < 1600) return false;
            var theirRoof = theirMap.getClass().getMethod("worldChunk",int.class,int.class).invoke(theirMap,0,0);
            return theirRoof != null && (int)theirRoof.getClass().getMethod("surface",int.class,int.class).invoke(theirRoof,0,0) == roof.surface(0,0);
        } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }

    private void open(ClientGameTestContext ctx) {
        ctx.setScreen(() -> {
            try {
                return PORT ? new FullscreenMapScreen(null) : (Screen) Class.forName(REF+"MapScreen").getConstructor().newInstance();
            } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
        });
        ctx.runOnClient(mc -> {
            screen = mc.gui.screen();
            try {
                Object session = call(REF+"MapSession","get");
                level = PORT ? ReliefSession.map() : session.getClass().getMethod("map").invoke(session);
                Class<?> tileKey = Class.forName(PKG+"bake.TileKey");
                key = tileKey.getConstructor(int.class,int.class,int.class);
                peek = level.getClass().getMethod("peek",tileKey);
                coverage = Class.forName(PKG+"render.MapTile").getMethod("coverage",int.class,int.class);
            } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
            setScale(1);
        });
    }

    private void setScale(double blocksPerPixel) {
        scale = blocksPerPixel;
        if (PORT) {
            var map = (FullscreenMapScreen)screen;
            map.jumpToCoordinates(0,0);
            map.setScaleForTest(scale);
            var cam = map.reliefCamera();
            u = cam.x(); v = Projection.v(cam.referenceY(),cam.z());
        } else {
            try {
                u=.5; v=Projection.v(ground,.5);
                Class<?> c = screen.getClass();
                for (var setting : new Object[][]{{"following",false},{"zoom",1/scale},{"centerU",u},{"centerV",v},{"layer",TileKey.SURFACE}}) {
                    Field f = c.getDeclaredField((String)setting[0]); f.setAccessible(true); f.set(screen,setting[1]);
                }
            } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
        }
    }

    /** The same 63 sample locations on visible level-zero tiles; previews never count towards HD. */
    private boolean extracted() {
        try {
            Object view = PORT ? field(field(field(screen,"relief"),"viewport"),"view") : field(screen,"lastView");
            return view != null && Math.abs((double)view.getClass().getMethod("zoom").invoke(view) - 1/scale) < 1e-6;
        } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }

    private static Object field(Object target,String name) throws ReflectiveOperationException {
        Field f=target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private int count() {
        int n = 0;
        try {
            for (int y = 0; y < 7; y++) for (int x = 0; x < 9; x++) {
                double pu=u+((x+.5)/9-.5)*screen.width*scale, pv=v+((y+.5)/7-.5)*screen.height*scale;
                int tu=(int)Math.floor(pu/128), tv=(int)Math.floor(pv/128);
                Object tile=peek.invoke(level,key.newInstance(TileKey.SURFACE,tu,tv));
                if (tile != null && (float)coverage.invoke(tile,(int)((pu-tu*128)/2),(int)((pv-tv*128)/2)) > .5f) n++;
            }
        } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
        return n;
    }

    private void measure(ClientGameTestContext ctx,String phase,long started) {
        long[] first={-1};
        ctx.waitFor(mc -> {
            if (!extracted()) return false;
            int n=count();
            if (n > 0 && first[0] < 0) first[0]=System.nanoTime();
            if (n < 57) return false;
            System.out.printf(Locale.ROOT,"RELIEF_BENCH mode=%s phase=%s gui=%dx%d scale=%.3f first_ms=%.1f hd90_ms=%.1f points=%d/63%n",
                MODE,phase,screen.width,screen.height,scale,(first[0]-started)/1e6,(System.nanoTime()-started)/1e6,n);
            return true;
        },3600);
    }

    /** Opens on a new ordinary world, before waiting for snapshots, bakes, or disk cache. */
    private void naturalWorld(ClientGameTestContext ctx) {
        try (var world = ctx.worldBuilder().setUseConsistentSettings(false).adjustSettings(settings -> {
            settings.setSeed("146008555");
            settings.setWorldType(settings.getNormalPresetList().get(0));
        }).create()) {
            var server = world.getServer();
            server.runOnServer(s -> {
                s.getPlayerList().setViewDistance(24);
                ground = s.overworld().getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE,0,0);
            });
            server.runCommand("gamemode creative @p");
            server.runCommand("time set noon");
            server.runCommand("weather clear");
            server.runCommand("tp @p 0.5 "+ground+" 0.5");
            ctx.waitFor(mc -> mc.player != null && Math.abs(mc.player.getX()-.5)<1 && Math.abs(mc.player.getZ()-.5)<1
                && ReliefSession.map()!=null && call(REF+"MapSession","get")!=null,1200);
            long started = System.nanoTime();
            open(ctx);
            measure(ctx,"new-world",started);
            ctx.waitFor(mc -> count()>=60,3600);
            ctx.waitTicks(12);
            ctx.takeScreenshot(MODE+"-natural-1x");
        }
    }

    @Override public void runTest(ClientGameTestContext ctx) {
        ctx.runOnClient(mc -> { mc.options.renderDistance().set(24); mc.options.guiScale().set(4); mc.resizeGui(); ConfluxMapClient.get().config().reliefDefaultView=true; });
        if (Boolean.getBoolean("confluxmap.relief.natural")) {
            naturalWorld(ctx);
            return;
        }
        try (var fixture=ctx.worldBuilder().create()) {
            var server=fixture.getServer();
            server.runOnServer(s -> s.getPlayerList().setViewDistance(24));
            server.runCommand("gamemode creative @p");
            server.runCommand("tp @p 0.5 110 0.5");
            server.waitFor(s -> s.overworld().hasChunk(-20,-16) && s.overworld().hasChunk(20,16),1800);
            for (int z=-256;z<256;z+=32) server.runCommand("fill -320 109 "+z+" 320 109 "+(z+31)+" minecraft:grass_block");
            server.runCommand("fill -15 110 -10 15 118 10 minecraft:bricks");
            server.runCommand("fill -16 119 -11 16 119 11 minecraft:deepslate_tiles");
            server.runCommand("fill -50 109 -25 -30 109 20 minecraft:water");
            server.runCommand("tp @p 0.5 120 0.5");
            ctx.waitFor(mc -> snapshotsReady(),2400);
            long start=System.nanoTime();
            open(ctx);
            measure(ctx,"cold",start);
            ctx.takeScreenshot(MODE+"-cold-1x");
            ctx.runOnClient(mc -> mc.gui.setScreen(null));
            start=System.nanoTime();
            open(ctx);
            measure(ctx,"reopen",start);
            for (double zoom : new double[]{0.6,0.35,1.0}) {
                start=System.nanoTime();
                ctx.runOnClient(mc -> setScale(zoom));
                measure(ctx,"zoom-"+zoom,start);
            }
            ctx.takeScreenshot(MODE+"-zoom-return");
            // Reproduce the reported 1.26x -> 1x transition with no intervening wait for baking.
            ctx.runOnClient(mc -> setScale(1/1.2593));
            ctx.waitFor(mc -> extracted());
            ctx.runOnClient(mc -> setScale(1.0));
            ctx.waitFor(mc -> extracted());
            ctx.takeScreenshot(MODE+"-immediate-1x");
        }
    }
}
