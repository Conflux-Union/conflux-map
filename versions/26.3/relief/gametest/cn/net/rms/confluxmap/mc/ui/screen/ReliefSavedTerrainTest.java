package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.relief.Projection;
import cn.net.rms.confluxmap.relief.ReliefSession;
import cn.net.rms.confluxmap.relief.bake.BiomeTints;
import cn.net.rms.confluxmap.relief.bake.TileKey;
import cn.net.rms.confluxmap.relief.bake.TileBaker;
import cn.net.rms.confluxmap.relief.render.MapLevel;
import cn.net.rms.confluxmap.relief.data.ChunkSnapshot;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.zip.CRC32;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.world.level.ChunkPos;

/** Runs the same unvisited, already-generated platform on Conflux and the optional reference jar. */
public final class ReliefSavedTerrainTest implements FabricClientGameTest {
    private static final int CENTER = 4112;
    private static final int GROUND = 72;
    private static final int OFFSCREEN_X = CENTER + 384;
    private static final int STALE_COLOR = 0xff11ccaa;
    private static final boolean UPSTREAM = "upstream".equals(System.getProperty("confluxmap.relief.bench"));
    private static final boolean ORACLE = System.getProperty("confluxmap.relief.bench") != null;

    private static void fillEnabled(boolean enabled) {
        ConfluxMapClient.get().config().reliefFillFromSave = enabled && !UPSTREAM;
        if (ORACLE) {
            try {
                var settings = Class.forName("dev.diorama.Settings");
                settings.getField("mapSavedChunks").set(settings.getMethod("get").invoke(null), enabled && UPSTREAM);
            } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
        }
    }

    private static TileKey keyAt(int x, int z) {
        return new TileKey(TileKey.SURFACE, Math.floorDiv(x, Projection.TILE_UNITS),
            (int)Math.floor(Projection.v(GROUND + 1, z + .5) / Projection.TILE_UNITS));
    }

    private static int[] saved(TileKey key) {
        if (!UPSTREAM) return ReliefSession.map().savedMap().read(key);
        try {
            var session = Class.forName("dev.diorama.MapSession").getMethod("get").invoke(null);
            var map = session.getClass().getMethod("map").invoke(session);
            var store = map.getClass().getMethod("savedMap").invoke(map);
            var type = Class.forName("dev.diorama.bake.TileKey");
            var theirs = type.getConstructor(int.class, int.class, int.class).newInstance(key.layer(), key.tileU(), key.tileV());
            return (int[])store.getClass().getMethod("read", type).invoke(store, theirs);
        } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }

    private static Screen openMap() {
        if (!UPSTREAM) return new FullscreenMapScreen(null);
        try { return (Screen)Class.forName("dev.diorama.MapScreen").getConstructor().newInstance(); }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }

    private static void focus(Screen screen) {
        if (screen instanceof FullscreenMapScreen map) {
            map.jumpToCoordinates(CENTER, CENTER);
            map.setScaleForTest(.5);
        } else {
            try {
                screen.getClass().getMethod("lookAt", double.class, double.class, double.class, int.class)
                    .invoke(screen, CENTER + .5, Projection.v(GROUND+1, CENTER+.5), 2.0, TileKey.SURFACE);
            } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
        }
    }

    private static boolean sample(boolean report, long start) {
        var key = keyAt(CENTER, CENTER);
        int[] pixels = saved(key);
        if (pixels == null) return false;
        var crc = new CRC32();
        var colors = new HashSet<Integer>();
        for (int z = CENTER - 8; z <= CENTER + 8; z++) {
            for (int x = CENTER - 8; x <= CENTER + 8; x++) {
                if (!key.equals(keyAt(x, z))) throw new AssertionError("Fixture crosses a tile boundary");
                int px = (int)((x + .5 - key.minU()) * Projection.PIXELS_PER_UNIT);
                int py = (int)((Projection.v(GROUND + 1, z + .5) - key.minV()) * Projection.PIXELS_PER_UNIT);
                int color = pixels[py * Projection.TILE_PIXELS + px];
                if ((color >>> 24) == 0) return false;
                colors.add(color);
                for (int shift = 0; shift < 32; shift += 8) crc.update(color >>> shift);
            }
        }
        if (colors.size() < 3) return false;
        if (report) System.out.printf(Locale.ROOT, "RELIEF_SAVE mode=%s samples=289 colors=%d crc=%08x elapsed_ms=%.1f%n",
            UPSTREAM ? "upstream" : "port", colors.size(), crc.getValue(), (System.nanoTime()-start)/1e6);
        return true;
    }

    private static boolean same(ChunkSnapshot.Tints a, ChunkSnapshot.Tints b) {
        return Arrays.equals(a.grass(), b.grass()) && Arrays.equals(a.foliage(), b.foliage())
            && Arrays.equals(a.dryFoliage(), b.dryFoliage()) && Arrays.equals(a.water(), b.water());
    }

    private static void tintEdges(ClientGameTestContext ctx, TestSingleplayerContext world) {
        var server = world.getServer();
        server.runCommand("fill 0 70 0 31 70 15 minecraft:grass_block");
        server.runCommand("fillbiome 0 52 0 15 84 15 minecraft:plains");
        server.runCommand("fillbiome 16 52 0 31 84 15 minecraft:swamp");
        ctx.waitFor(mc -> mc.level.getChunkSource().hasChunk(1,0)
            && mc.level.getBiome(new net.minecraft.core.BlockPos(24,70,8)).is(net.minecraft.world.level.biome.Biomes.SWAMP), 600);
        var expected = ctx.computeOnClient(mc -> {
            var chunk = mc.level.getChunk(0,0);
            var full = BiomeTints.of(ChunkSnapshot.take(chunk, mc.level));
            mc.level.getChunkSource().drop(new ChunkPos(1,0));
            var partial = ChunkSnapshot.take(chunk, mc.level);
            var missing = BiomeTints.of(partial);
            if (partial.hasBiomesAround(1,0) || Arrays.equals(missing.grass(), full.grass())
                || Arrays.equals(missing.foliage(), full.foliage()) || Arrays.equals(missing.water(), full.water()))
                throw new AssertionError("Fixture did not reproduce stale biome colours");
            ReliefSession.map().put(partial, null, 0, 0);
            return full;
        });
        var swamp = new java.util.concurrent.atomic.AtomicReference<ClientboundLevelChunkWithLightPacket>();
        server.runOnServer(s -> {
            var level = s.overworld();
            var packet = new ClientboundLevelChunkWithLightPacket(level.getChunk(1,0), level.getLightEngine(), null, null);
            swamp.set(packet);
            s.getPlayerList().getPlayers().getFirst().connection.send(packet);
        });
        ctx.waitFor(mc -> {
            var current = ReliefSession.map().worldChunk(0,0);
            return current.hasBiomesAround(1,0) && same(BiomeTints.of(current), expected);
        }, 600);
        server.runCommand("fillbiome 16 52 0 31 84 15 minecraft:badlands");
        ctx.waitFor(mc -> {
            var full = BiomeTints.of(ChunkSnapshot.take(mc.level.getChunk(0,0), mc.level));
            return !same(full, expected) && same(full, BiomeTints.of(ReliefSession.map().worldChunk(0,0)));
        }, 600);
        // Replay a full chunk after the client has already captured a different, non-missing palette.
        server.runOnServer(s -> s.getPlayerList().getPlayers().getFirst().connection.send(swamp.get()));
        ctx.waitFor(mc -> mc.level.getBiome(new net.minecraft.core.BlockPos(24,70,8))
            .is(net.minecraft.world.level.biome.Biomes.SWAMP), 400);
        ctx.waitTicks(60);
        ctx.runOnClient(mc -> {
            var live = BiomeTints.of(ChunkSnapshot.take(mc.level.getChunk(0,0), mc.level));
            var cached = BiomeTints.of(ReliefSession.map().worldChunk(0,0));
            int mismatch = 0;
            for (int i=0; i<256; i++) if (live.grass()[i] != cached.grass()[i]
                || live.water()[i] != cached.water()[i] || live.foliage()[i] != cached.foliage()[i]
                || live.dryFoliage()[i] != cached.dryFoliage()[i]) mismatch++;
            System.out.println("RELIEF_TINT full-replacement mismatched columns=" + mismatch);
            if (!same(live, expected) || mismatch != 0) throw new AssertionError("Full chunk replacement left a stale biome edge");
        });
        System.out.println("RELIEF_TINT late-neighbour, biome-only and full packet matched all 256 columns in four tint channels");
    }

    /** Same terrain pixels and writer, two fresh stores. Compare the part that stalls the render thread. */
    private static void compareClose(ClientGameTestContext ctx) {
        var pixels = ctx.computeOnClient(mc -> saved(keyAt(CENTER,CENTER)));
        var keys = java.util.stream.IntStream.range(0, 8).mapToObj(i -> new TileKey(TileKey.SURFACE, i, 0)).toList();
        var tiles = keys.stream().map(key -> TileBaker.image(key, pixels.clone())).toList();
        for (boolean async : new boolean[]{false,true}) {
            var folder = net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir()
                .resolve("close-probe").resolve(java.util.UUID.randomUUID().toString());
            var store = ctx.computeOnClient(mc -> new MapLevel(-64,320,MapLevel.NO_ROOF,folder));
            var job = ctx.computeOnClient(mc -> {
                tiles.forEach(store.savedMap()::baked);
                long start = System.nanoTime();
                java.util.concurrent.CompletableFuture<Void> completion;
                if (async) completion = store.retire();
                else {
                    store.close(false);
                    completion = java.util.concurrent.CompletableFuture.completedFuture(null);
                }
                System.out.printf(Locale.ROOT,"CLOSE_PROBE async=%s tiles=%d render_ms=%.2f%n",
                    async, tiles.size(), (System.nanoTime()-start)/1e6);
                return completion;
            });
            ctx.waitFor(mc -> job.isDone(), 1200);
            job.join();
            var reopened = MapLevel.saved(folder);
            try {
                for (var key : keys) if (!Arrays.equals(reopened.savedMap().read(key), pixels))
                    throw new AssertionError("Lost tile on close " + key + " async=" + async);
            } finally {
                reopened.close();
            }
        }
    }

    @Override public void runTest(ClientGameTestContext ctx) {
        var cfg = ConfluxMapClient.get().config();
        var previous = cfg.copy();
        int previousBlend = ctx.computeOnClient(mc -> mc.options.biomeBlendRadius().get());
        ctx.runOnClient(mc -> {
            fillEnabled(false);
            cfg.reliefDefaultView = true;
            cfg.reliefAutoRange = true;
            cfg.reliefCaves = false;
            cfg.reliefFogOfWar = false;
            mc.options.biomeBlendRadius().set(5);
        });
        try (var world = ctx.worldBuilder().create()) {
            var server = world.getServer();
            server.runCommand("gamemode creative @p");
            server.runCommand("fill -3 72 -3 3 72 3 minecraft:bricks");
            server.runCommand("tp @p 0.5 73 0.5");
            ctx.waitFor(mc -> ReliefSession.map() != null && ReliefSession.map().worldChunk(0,0) != null, 1200);
            if (!ORACLE) tintEdges(ctx, world);
            server.runCommand("forceload add 4080 4080 4159 4159");
            server.waitFor(s -> s.overworld().getChunkSource().getChunkNow(255,255) != null
                && s.overworld().getChunkSource().getChunkNow(259,259) != null, 2400);
            server.runCommand("fill 4080 72 4080 4159 72 4159 minecraft:moss_block");
            server.runCommand("fill 4096 72 4096 4110 72 4130 minecraft:red_concrete");
            server.runCommand("fill 4113 72 4096 4130 72 4130 minecraft:blue_concrete");
            if (!ORACLE) {
                server.runCommand("forceload add " + OFFSCREEN_X + " " + CENTER);
                server.waitFor(s -> s.overworld().getChunkSource().getChunkNow(OFFSCREEN_X>>4, CENTER>>4) != null, 2400);
                server.runCommand("fill " + (OFFSCREEN_X-3) + " 72 " + (CENTER-3) + " "
                    + (OFFSCREEN_X+3) + " 72 " + (CENTER+3) + " minecraft:orange_concrete");
            }
            server.runCommand("forceload remove all");
            server.waitFor(s -> s.overworld().getChunkSource().getChunkNow(CENTER>>4,CENTER>>4) == null, 2400);
            server.runOnServer(s -> s.saveEverything(true,true,true));
            ctx.setScreen(ReliefSavedTerrainTest::openMap);
            ctx.runOnClient(mc -> focus(mc.gui.screen()));
            ctx.waitTicks(5);
            long start = System.nanoTime();
            ctx.runOnClient(mc -> {
                if (mc.level.getChunkSource().hasChunk(CENTER>>4,CENTER>>4) || saved(keyAt(CENTER,CENTER)) != null)
                    throw new AssertionError("Remote fixture was already mapped");
                if (!ORACLE) {
                    // Older Conflux builds kept complete pictures without import timestamps or reliable biome borders.
                    var pixels = new int[Projection.TILE_PIXELS * Projection.TILE_PIXELS];
                    Arrays.fill(pixels, STALE_COLOR);
                    var far = keyAt(OFFSCREEN_X, CENTER);
                    var store = ReliefSession.map().savedMap();
                    store.baked(cn.net.rms.confluxmap.relief.bake.TileBaker.image(far, pixels));
                    if (store.read(far)[0] != STALE_COLOR) throw new AssertionError("Legacy picture was not seeded");
                }
                fillEnabled(true);
            });
            ctx.waitFor(mc -> sample(true, start), 4800);
            if (!UPSTREAM) {
                ctx.waitFor(mc -> {
                    var map = (FullscreenMapScreen)mc.gui.screen();
                    var cam = map.reliefCamera();
                    var p = map.reliefPoint(cam.screenX(CENTER+.5), cam.screenY(CENTER+.5,GROUND+1));
                    return p != null && p.hasFaceY() && p.faceY() == GROUND && p.x() == CENTER && Math.abs(p.z()-CENTER)<=1;
                }, 1200);
            }
            ctx.takeScreenshot(UPSTREAM ? "diorama-generated-terrain" : "conflux-generated-terrain");
            if (!ORACLE) {
                // Keep looking at the first platform. The second one must reach disk without a viewport request.
                var far = keyAt(OFFSCREEN_X, CENTER);
                ctx.waitFor(mc -> {
                    var cam = ((FullscreenMapScreen)mc.gui.screen()).reliefCamera();
                    if (cam.screenX(OFFSCREEN_X) <= cam.width()) throw new AssertionError("Fixture is inside viewport");
                    var store = ReliefSession.map().savedMap();
                    var spot = cn.net.rms.confluxmap.relief.bake.TileSpots.spot(far, store.spots(far),
                        OFFSCREEN_X + .5, Projection.v(GROUND + 1, CENTER + .5));
                    if (spot == null || spot.getY() != GROUND + 1) return false;
                    int px = (int)((OFFSCREEN_X + .5 - far.minU()) * Projection.PIXELS_PER_UNIT);
                    int py = (int)((Projection.v(GROUND+1, CENTER+.5) - far.minV()) * Projection.PIXELS_PER_UNIT);
                    int drawn = store.read(far)[py * Projection.TILE_PIXELS + px];
                    return (drawn >>> 24) != 0 && drawn != STALE_COLOR;
                }, 4800);
                System.out.println("RELIEF_SAVE corrected a complete legacy tile offscreen without panning or visiting");
            }
            ctx.runOnClient(mc -> fillEnabled(false));
            ctx.waitTicks(5);
            if (!ctx.computeOnClient(mc -> sample(false, start) && !mc.level.getChunkSource().hasChunk(CENTER>>4,CENTER>>4)
                    && saved(keyAt(CENTER*3,CENTER*3)) == null))
                throw new AssertionError("Saved coverage, unknown land or client chunk residency changed");
            if (!ORACLE) compareClose(ctx);
            server.runOnServer(s -> {
                if (s.overworld().getChunkSource().getChunkNow(CENTER>>4,CENTER>>4) != null)
                    throw new AssertionError("Map reloaded test chunks into the server world");
                int unknownRegion = (CENTER * 3) >> 9;
                var regions = net.minecraft.world.level.dimension.DimensionType.getStorageFolder(s.overworld().dimension(),
                    s.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT)).resolve("region");
                if (Files.exists(regions.resolve("r." + unknownRegion + "." + unknownRegion + ".mca")))
                    throw new AssertionError("Map created an unexplored region");
            });
        } finally {
            ctx.runOnClient(mc -> {
                fillEnabled(previous.reliefFillFromSave);
                mc.options.biomeBlendRadius().set(previousBlend);
                cfg.reliefDefaultView = previous.reliefDefaultView;
                cfg.reliefAutoRange = previous.reliefAutoRange;
                cfg.reliefCaves = previous.reliefCaves;
                cfg.reliefFogOfWar = previous.reliefFogOfWar;
            });
        }
    }
}
