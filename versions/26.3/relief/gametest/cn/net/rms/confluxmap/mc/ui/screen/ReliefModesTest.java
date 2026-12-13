package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.core.config.ConfluxConfig.ReliefQuality;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.relief.ReliefSession;
import cn.net.rms.confluxmap.relief.Facing;
import cn.net.rms.confluxmap.relief.Projection;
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
                cfg.reliefSaveWest=true;
                cfg.reliefDefaultView=true;
                cfg.reliefCaves=true;
                cfg.reliefFog=true;
                cfg.reliefFogOfWar=false;
                cfg.reliefQuality=ReliefQuality.HIGH;
                cfg.reliefGpuBaking=false;
            });
            ctx.waitFor(mc -> ReliefSession.map()!=null && ReliefSession.map().worldChunk(-1,0)!=null);
            ctx.setScreen(() -> new FullscreenMapScreen(null));
            var map=ctx.computeOnClient(mc -> (FullscreenMapScreen)mc.gui.screen());
            ctx.runOnClient(mc -> { map.jumpToCoordinates(0,0); map.setScaleForTest(.25); });
            ctx.waitFor(mc -> !GpuBakeCheck.wanted() && !TileBaker.fast() && floor(map,-10,0) && floor(map,10,0),2400);
            ctx.takeScreenshot("relief-caves-high-cpu");
            ctx.runOnClient(mc -> { cfg.reliefQuality=ReliefQuality.MEDIUM; cfg.reliefGpuBaking=true; });
            ctx.waitFor(mc -> GpuBakeCheck.wanted() && TileBaker.fast() && floor(map,-10,0) && floor(map,10,0),2400);
            ctx.takeScreenshot("relief-caves-medium-gpu");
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
            // Two walls on the same ray. A screen-space spin would keep showing the same face.
            server.runCommand("fill -5 81 -5 -5 94 5 minecraft:red_concrete");
            server.runCommand("fill 4 81 -5 4 94 5 minecraft:blue_concrete");
            ctx.waitFor(mc -> !mc.level.getBlockState(new net.minecraft.core.BlockPos(-5, 90, 0)).isAir()
                && !mc.level.getBlockState(new net.minecraft.core.BlockPos(4, 90, 0)).isAir());
            ctx.runOnClient(mc -> map.setScaleForTest(.25));
            ctx.clickScreenButton("confluxmap.map.relief.rotate");
            ctx.waitFor(mc -> map.rotation.enabled());
            for (Facing facing : new Facing[]{Facing.EAST, Facing.WEST}) {
                ctx.runOnClient(mc -> {
                    ReliefInteractionTest.dragBy(map, facing == Facing.EAST ? 91 : 179);
                    // The screen can have opened over the original superflat floor (Y=-60).
                    // Center the same ray through the walls regardless of the reference height.
                    double along = Projection.zAt(Projection.v(84, 0), map.reliefCamera().referenceY());
                    map.centerX = facing.worldX(.5, along);
                    map.centerZ = facing.worldZ(.5, along);
                });
                int front = facing == Facing.EAST ? -5 : 4;
                ctx.waitFor(mc -> {
                    if (Projection.facing() != facing) return false;
                    var p = map.reliefPoint(map.width * .5, map.height * .5);
                    return p != null && p.hasFaceY() && p.x() == front;
                }, 1200);
                ctx.waitTicks(15);
                ctx.takeScreenshot("walls-" + facing.id());
                ctx.runOnClient(mc -> {
                    if ((ReliefSession.map().savedMap() == null) != (facing == Facing.EAST))
                        throw new AssertionError("Unexpected persistent store for " + facing);
                });
                System.out.println("FACING_WALL " + facing + " x=" + front);
            }
            ctx.runOnClient(mc -> map.onClose());
            ctx.waitFor(mc -> mc.gui.screen() == null);
            if (Projection.facing() != Facing.NORTH) throw new AssertionError("Fullscreen facing leaked into the HUD");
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
                cfg.reliefSaveWest=before.reliefSaveWest;
                cfg.reliefDefaultView=before.reliefDefaultView;
                cfg.reliefCaves=before.reliefCaves;
                cfg.reliefFog=before.reliefFog;
                cfg.reliefFogOfWar=before.reliefFogOfWar;
                cfg.reliefQuality=before.reliefQuality;
                cfg.reliefGpuBaking=before.reliefGpuBaking;
                cfg.radarEnabled=before.radarEnabled;
                cfg.radarShowPassive=before.radarShowPassive;
            });
        }
    }
}
