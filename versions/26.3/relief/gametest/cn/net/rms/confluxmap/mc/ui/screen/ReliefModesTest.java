package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.relief.ReliefSession;
import cn.net.rms.confluxmap.relief.bake.TileBaker;
import cn.net.rms.confluxmap.relief.render.gpu.GpuBakeCheck;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;

public final class ReliefModesTest implements FabricClientGameTest {
    private static boolean floor(FullscreenMapScreen screen,int x,int z) {
        var camera=screen.reliefCamera();
        var p=screen.reliefPoint(camera.screenX(x+.5),camera.screenY(z+.5,71));
        return p!=null && p.hasFaceY() && p.faceY()==70;
    }

    @Override public void runTest(ClientGameTestContext ctx) {
        var cfg=ConfluxMapClient.get().config();
        var before=cfg.copy();
        try (var fixture=ctx.worldBuilder().adjustSettings(settings -> settings.setAllowCommands(true)).create()) {
            var server=fixture.getServer();
            server.runCommand("gamemode creative @p");
            server.runCommand("fill -22 70 -12 22 79 12 minecraft:stone");
            server.runCommand("fill -20 71 -10 -2 78 10 minecraft:air");
            server.runCommand("fill 2 71 -10 20 78 10 minecraft:air");
            server.runCommand("fill -20 70 -10 -2 70 10 minecraft:bricks");
            server.runCommand("fill 2 70 -10 20 70 10 minecraft:moss_block");
            server.runCommand("tp @p -10.5 71 0.5");
            ctx.runOnClient(mc -> {
                cfg.reliefDefaultView=true;
                cfg.reliefCaves=true;
                cfg.reliefFog=true;
                cfg.reliefFogOfWar=false;
                cfg.reliefFancy=true;
                cfg.reliefGpuBaking=false;
            });
            ctx.waitFor(mc -> ReliefSession.map()!=null && ReliefSession.map().worldChunk(-1,0)!=null);
            ctx.setScreen(() -> new FullscreenMapScreen(null));
            var map=ctx.computeOnClient(mc -> (FullscreenMapScreen)mc.gui.screen());
            ctx.runOnClient(mc -> { map.jumpToCoordinates(0,0); map.setScaleForTest(.25); });
            ctx.waitFor(mc -> !GpuBakeCheck.wanted() && !TileBaker.fast() && floor(map,-10,0) && floor(map,10,0),2400);
            ctx.takeScreenshot("relief-caves-high-cpu");
            ctx.runOnClient(mc -> { cfg.reliefFancy=false; cfg.reliefGpuBaking=true; });
            ctx.waitFor(mc -> GpuBakeCheck.wanted() && TileBaker.fast() && floor(map,-10,0) && floor(map,10,0),2400);
            ctx.takeScreenshot("relief-caves-low-gpu");
            ReliefInteractionTest.caveDrag(ctx, map, true);
            ctx.runOnClient(mc -> cfg.reliefFogOfWar=true);
            ctx.waitFor(mc -> ReliefSession.map().fogOfWar() && floor(map,-10,0) && !floor(map,10,0),2400);
            ReliefInteractionTest.caveDrag(ctx, map, false);
            ctx.takeScreenshot("relief-caves-explored-only");
            ctx.runOnClient(mc -> map.jumpToCoordinates(20000,20000));
            ctx.waitTicks(4);
            ctx.takeScreenshot("relief-unknown-fog-on");
            ctx.runOnClient(mc -> cfg.reliefFog=false);
            ctx.waitTicks(4);
            ctx.takeScreenshot("relief-unknown-fog-off");
            server.runCommand("tp @p 0.5 82 0.5");
            ctx.runOnClient(mc -> {
                cfg.reliefCaves = false;
                cfg.reliefFogOfWar = false;
                map.jumpToCoordinates(0,0);
                map.setScaleForTest(1.0);
            });
            ctx.waitFor(mc -> cn.net.rms.confluxmap.relief.render.gpu.GpuTileBaker.drewFastTile()
                    || GpuBakeCheck.failed(), 2400);
            ctx.takeScreenshot("relief-low-surface");
            ctx.runOnClient(mc -> map.onClose());
            ctx.waitFor(mc -> mc.gui.screen() == null);
            server.runCommand("gamemode spectator @a");
            server.runCommand("execute in minecraft:the_end run tp @a 512.5 90 0.5");
            ctx.waitFor(mc -> mc.level != null && mc.level.dimension().equals(net.minecraft.world.level.Level.END)
                && mc.player != null && mc.player.getX() > 500 && mc.gui.screen() == null
                && ReliefSession.map() != null && ReliefSession.map().worldChunk(32,0) != null, 1200);
            server.runCommand("execute in minecraft:the_end run setblock 532 97 10 minecraft:stone");
            server.runCommand("execute in minecraft:the_end run summon minecraft:pig 532.5 98 10.5 {NoAI:1b}");
            ReliefInteractionTest.voidAndRadar(ctx);
        } finally {
            ctx.runOnClient(mc -> {
                cfg.reliefDefaultView=before.reliefDefaultView;
                cfg.reliefCaves=before.reliefCaves;
                cfg.reliefFog=before.reliefFog;
                cfg.reliefFogOfWar=before.reliefFogOfWar;
                cfg.reliefFancy=before.reliefFancy;
                cfg.reliefGpuBaking=before.reliefGpuBaking;
                cfg.radarEnabled=before.radarEnabled;
                cfg.radarShowPassive=before.radarShowPassive;
            });
        }
    }
}
