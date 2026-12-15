package cn.net.rms.confluxmap.relief;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.store.ColumnStore;
import cn.net.rms.confluxmap.relief.bake.BlockLooks;
import cn.net.rms.confluxmap.relief.bake.TileBaker;
import cn.net.rms.confluxmap.relief.bake.TileKey;
import cn.net.rms.confluxmap.relief.data.ChunkSnapshot;
import cn.net.rms.confluxmap.relief.render.MapLevel;
import cn.net.rms.confluxmap.relief.render.MapViewport;
import cn.net.rms.confluxmap.relief.render.SavedChunkImport;
import cn.net.rms.confluxmap.relief.render.gpu.GpuBakeCheck;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import net.fabricmc.loader.api.FabricLoader;
//#if MC>=260102
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
//#endif
//#if MC<=12111
//$$ import net.minecraft.client.MinecraftClient;
//$$ import net.minecraft.client.world.ClientWorld;
//$$ import net.minecraft.util.math.BlockPos;
//$$ import net.minecraft.world.chunk.WorldChunk;
//$$ import net.minecraft.world.chunk.ChunkStatus;
//#endif

/** Conflux session lifecycle around Diorama's MapLevel, snapshot queue and cave visibility. */
public final class ReliefSession {
    private static ReliefSession current;
    private static final java.util.Map<Path, java.util.concurrent.CompletableFuture<Void>> closing = new java.util.HashMap<>();
    private final Path dir;
    private static final int SWEEP_TICKS = 40;
    //#if MC>=260102
    private final ClientLevel level;
    //#endif
    //#if MC<=12111
    //$$ private final ClientWorld level;
    //#endif
    private final MapWorld owner;
    private final MapLevel map;
    private final CaveSight sight;
    private final LinkedHashMap<Long, int[]> changes = new LinkedHashMap<>();
    private SavedChunkImport savedChunks;
    private int ticks;
    private BlockPos lastEye;
    private boolean fancy, outlines, rounded, gpu;

    //#if MC>=260102
    private ReliefSession(ClientLevel level, MapWorld owner, ConfluxConfig config) {
    //#endif
    //#if MC<=12111
    //$$ private ReliefSession(ClientWorld level, MapWorld owner, ConfluxConfig config) {
    //#endif
        this.level = level;
        this.owner = owner;
        var session = owner.session();
        dir = FabricLoader.getInstance().getGameDir().resolve("confluxmap/cache")
            .resolve(session.world().serverId()).resolve(session.world().worldId())
            .resolve(session.dimension().fileName()).resolve("relief");
        //#if MC>=260102
        var roof = level.dimensionType().hasCeiling() ? level.getMinY() + level.dimensionType().logicalHeight() : MapLevel.NO_ROOF;
        //#endif
        //#if MC>=12001 && MC<=12111
        //$$ var roof = level.getDimension().hasCeiling() ? level.getBottomY() + level.getDimension().logicalHeight() : MapLevel.NO_ROOF;
        //#endif
        //#if MC<=11802
        //$$ var roof = level.getDimension().hasCeiling() ? level.getBottomY() + level.getDimension().getLogicalHeight() : MapLevel.NO_ROOF;
        //#endif
        var previous = closing.remove(dir);
        if (previous != null) previous.join();
        //#if MC>=260102
        this.map = new MapLevel(level.getMinY(), level.getMaxY() + 1, roof, dir, savedFacings(config));
        //#endif
        //#if MC>=12103 && MC<=12111
        //$$ this.map = new MapLevel(level.getBottomY(), level.getTopYInclusive() + 1, roof, dir, savedFacings(config));
        //#endif
        //#if MC<=12101
        //$$ this.map = new MapLevel(level.getBottomY(), (level.getTopY() - 1) + 1, roof, dir, savedFacings(config));
        //#endif
        this.sight = new CaveSight(level);
        configure(config, true);
    }

    private static java.util.EnumSet<Facing> savedFacings(ConfluxConfig config) {
        var set = java.util.EnumSet.noneOf(Facing.class);
        if (config.reliefSaveNorth) set.add(Facing.NORTH);
        if (config.reliefSaveEast) set.add(Facing.EAST);
        if (config.reliefSaveSouth) set.add(Facing.SOUTH);
        if (config.reliefSaveWest) set.add(Facing.WEST);
        return set;
    }

    public static void initialize() {
        //#if MC>=12108
        cn.net.rms.confluxmap.relief.render.DioramaPipelines.init();
        //#endif
        //#if MC>=260102
        net.fabricmc.fabric.api.event.registry.RegistryIdRemapCallback.event(net.minecraft.core.registries.BuiltInRegistries.BLOCK)
        //#endif
        //#if MC>=12001 && MC<=12111
        //$$ net.fabricmc.fabric.api.event.registry.RegistryIdRemapCallback.event(net.minecraft.registry.Registries.BLOCK)
        //#endif
        //#if MC<=11802
        //$$ net.fabricmc.fabric.api.event.registry.RegistryIdRemapCallback.event(net.minecraft.util.registry.Registry.BLOCK)
        //#endif
            .register(state -> BlockLooks.invalidate());
    }

    public static MapLevel map() { return current == null ? null : current.map; }

    static MapLayer surfaceLayer() {
        return current != null && DimensionId.END.equals(current.owner.session().dimension())
            ? MapLayer.END_SURFACE : MapLayer.SURFACE;
    }

    static ColumnStore surfaceColumns() {
        return current.owner.store(surfaceLayer());
    }

    // Independent masks and camera, shared dimension tiles, workers and saved terrain.
    private final MapViewport hud = new MapViewport();
    private final cn.net.rms.confluxmap.relief.render.TerrainPreview hudSurface =
        new cn.net.rms.confluxmap.relief.render.TerrainPreview(true);

    public static boolean lightweightHud() { return current != null && current.hud.preview != null; }
    public static int hudDetailTiles() { return current == null ? 0 : current.hudSurface.detailTiles(); }

    //#if MC>=260102
    public static boolean drawHud(net.minecraft.client.gui.GuiGraphicsExtractor gui, int x, int y, int size,
    //#endif
    //#if MC>=12001 && MC<=12111
    //$$ public static boolean drawHud(net.minecraft.client.gui.DrawContext gui, int x, int y, int size,
    //#endif
    //#if MC<=11802
    //$$ public static boolean drawHud(cn.net.rms.confluxmap.mc.ui.GuiDraw gui, int x, int y, int size,
    //#endif
                                  double px, double py, double pz, double scale, boolean circle, float angle,
                                  float alpha, ConfluxConfig config) {
        //#if MC>=260102
        if (current == null || BlockLooks.get() == null || current.level != Minecraft.getInstance().level || size <= 0)
        //#endif
        //#if MC<=12111
        //$$ if (current == null || BlockLooks.get() == null || current.level != MinecraftClient.getInstance().world || size <= 0)
        //#endif
            return false;
        if (Projection.facing() != Facing.NORTH) return false;
        var hud = current.hud;
        hud.fog = config.reliefFog;
        hud.opacity(alpha);
        int layer = config.reliefCaves ? caveLayer((int)Math.floor(py)) : TileKey.SURFACE;
        var view = new MapViewport.View(x, y, size, size, px,
            Projection.v(py, pz), 1.0 / scale, layer, circle, true, (float)Math.toRadians(angle));
        var session = current;
        boolean light = layer == TileKey.SURFACE && !session.map.roofless()
            && config.minimapReliefQuality == ConfluxConfig.ReliefQuality.LOW;
        if (light) {
            var ground = view.ground();
            var terrain = surfaceColumns();
            hud.preview = session.hudSurface;
            session.hudSurface.balanced(true);
            double limit = config.reliefAutoRange ? Double.POSITIVE_INFINITY : config.reliefRadius * 16.0;
            hud.drawPreview = () -> session.hudSurface.draw(session.map,limit,terrain,session.map.minY(),session.map.maxY(),
                ground.canvas(gui),ground,alpha);
        } else if (hud.preview != null) {
            hud.preview.close();
            hud.preview = null;
        }
        session.map.takeFinished(3);
        hud.draw(gui, session.map, view);
        hud.drawPreview = null;
        return true;
    }

    static void face(Facing facing) {
        if (Projection.facing() == facing || current == null) return;
        Projection.setFacing(facing);
        current.map.colorsChanged();
    }

    public static void close() {
        leaveWorld();
        pendingWrites().join();
        closing.clear();
    }

    public static java.util.concurrent.CompletableFuture<Void> pendingWrites() {
        return java.util.concurrent.CompletableFuture.allOf(closing.values().toArray(java.util.concurrent.CompletableFuture[]::new));
    }

    private static void leaveWorld() {
        if (current != null) {
            long started = System.nanoTime();
            if (current.savedChunks != null) current.savedChunks.stop();
            current.map.saveSeen();
            current.hud.close();
            current.hudSurface.close();
            var path = current.dir;
            closing.values().removeIf(java.util.concurrent.CompletableFuture::isDone);
            closing.put(path, current.map.retire().whenComplete((ignored, error) -> {
                if (error != null) Diorama.LOGGER.error("Failed to finish 2.5D map writes", error);
                else Diorama.LOGGER.info("2.5D cache finished in {} ms", (System.nanoTime()-started)/1_000_000);
            }));
            Diorama.LOGGER.info("2.5D map detached in {} ms", (System.nanoTime()-started)/1_000_000);
            Projection.setFacing(Facing.NORTH);
            current = null;
        }
    }

    public static void dirty(int x, int z) {
        if (current != null) current.changes.put(key(x, z), null);
    }

    /** A full packet can replace an existing biome palette as well as fill a missing one. */
    public static void chunkLoaded(int cx, int cz) {
        if (current == null) return;
        dirty(cx, cz);
        current.refreshTintBorders(cx, cz);
    }

    public static void biomesChanged(int cx, int cz) {
        //#if MC>=260102
        if (current == null || !current.level.getChunkSource().hasChunk(cx, cz)) return;
        //#endif
        //#if MC<=12111
        //$$ if (current == null || !current.level.getChunkManager().isChunkLoaded(cx, cz)) return;
        //#endif
        dirty(cx, cz);
        current.refreshTintBorders(cx, cz);
    }

    private void refreshTintBorders(int cx, int cz) {
        int reach = ChunkSnapshot.BIOME_REACH;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                var neighbour = map.worldChunk(cx + dx, cz + dz);
                if (neighbour == null) continue;
                // Presence alone says nothing about which palette this snapshot blended.
                // Coalesce full and biome-only packets in the same per-chunk change box.
                int x = neighbour.chunkX << 4;
                int z = neighbour.chunkZ << 4;
                //#if MC>=260102
                merge(dx < 0 ? x + 16 - reach : x, level.getMinY(), dz < 0 ? z + 16 - reach : z,
                    dx > 0 ? x + reach - 1 : x + 15, level.getMaxY(), dz > 0 ? z + reach - 1 : z + 15,
                //#endif
                //#if MC<=12111
                //$$ merge(dx < 0 ? x + 16 - reach : x, level.getBottomY(), dz < 0 ? z + 16 - reach : z,
                //#endif
                    //#if MC>=12103 && MC<=12111
                    //$$ dx > 0 ? x + reach - 1 : x + 15, level.getTopYInclusive(), dz > 0 ? z + reach - 1 : z + 15,
                    //#endif
                    //#if MC<=12101
                    //$$ dx > 0 ? x + reach - 1 : x + 15, (level.getTopY() - 1), dz > 0 ? z + reach - 1 : z + 15,
                    //#endif
                    MapLevel.CHANGED_SURFACE);
            }
        }
    }

    public static int fillProgress() {
        var job = current == null ? null : current.savedChunks;
        return job == null || job.chunksLeft() == 0 ? -1 : job.percentDone();
    }

    public static void dirty(int x, int y, int z) {
        if (current != null) current.merge(x, y, z, x, y, z, MapLevel.CHANGED_SURFACE | MapLevel.CHANGED_BLOCK_LIGHT);
    }

    private void merge(int x0, int y0, int z0, int x1, int y1, int z1, int flags) {
        long key = key(x0 >> 4, z0 >> 4);
        int[] box = changes.get(key);
        if (box == null) {
            if (!changes.containsKey(key)) changes.put(key, new int[]{x0, y0, z0, x1, y1, z1, flags});
            return;
        }
        box[0] = Math.min(box[0], x0);
        box[1] = Math.min(box[1], y0);
        box[2] = Math.min(box[2], z0);
        box[3] = Math.max(box[3], x1);
        box[4] = Math.max(box[4], y1);
        box[5] = Math.max(box[5], z1);
        box[6] |= flags;
    }

    //#if MC>=260102
    public static void lightApplied(ClientLevel level, int cx, int cz, int highest) {
    //#endif
    //#if MC<=12111
    //$$ public static void lightApplied(ClientWorld level, int cx, int cz, int highest) {
    //#endif
        if (current == null || current.level != level) return;
        var chunk = current.map.worldChunk(cx, cz);
        if (chunk == null) return; // The initial snapshot takes the complete light data.
        int flags = current.map.roofless() ? MapLevel.CHANGED_SURFACE_LIGHT : 0;
        //#if MC>=260102
        if (highest >= 0 && ((level.getMinSectionY() + highest) * 16 - 1) >= chunk.floorY) flags |= MapLevel.CHANGED_BLOCK_LIGHT;
        //#endif
        //#if MC<=12111
        //$$ if (highest >= 0 && ((level.getBottomSectionCoord() + highest) * 16 - 1) >= chunk.floorY) flags |= MapLevel.CHANGED_BLOCK_LIGHT;
        //#endif
        int x = cx << 4, z = cz << 4;
        //#if MC>=260102
        current.merge(x, level.getMinY(), z, x+15, level.getMaxY(), z+15, flags);
        //#endif
        //#if MC>=12103 && MC<=12111
        //$$ current.merge(x, level.getBottomY(), z, x+15, level.getTopYInclusive(), z+15, flags);
        //#endif
        //#if MC<=12101
        //$$ current.merge(x, level.getBottomY(), z, x+15, (level.getTopY() - 1), z+15, flags);
        //#endif
    }

    public static int caveLayer(int feet) {
        return Math.floorDiv(feet + 7, 4) * 4;
    }

    private static long key(int x, int z) { return ((long)x << 32) | (z & 0xffffffffL); }

    //#if MC>=260102
    public static void tick(Minecraft mc) {
    //#endif
    //#if MC<=12111
    //$$ public static void tick(MinecraftClient mc) {
    //#endif
        var mod = ConfluxMapClient.get();
        MapWorld owner = mod.mapWorlds().current();
        //#if MC>=260102
        if (current != null && (current.owner != owner || current.level != mc.level || !mod.companionSession().worldMapAllowed())) leaveWorld();
        //#endif
        //#if MC>=260200
        if (owner == null || mc.player == null || mc.level == null || !mod.companionSession().worldMapAllowed() || mc.gui.overlay() != null) return;
        //#endif
        //#if MC==260102
        //$$ if (owner == null || mc.player == null || mc.level == null || !mod.companionSession().worldMapAllowed() || mc.getOverlay() != null) return;
        //#endif
        //#if MC>=260102
        if (current == null) current = new ReliefSession(mc.level, owner, mod.config());
        //#endif
        //#if MC<=12111
        //$$ if (current != null && (current.owner != owner || current.level != mc.world || !mod.companionSession().worldMapAllowed())) leaveWorld();
        //$$ if (owner == null || mc.player == null || mc.world == null || !mod.companionSession().worldMapAllowed() || mc.getOverlay() != null) return;
        //$$ if (current == null) current = new ReliefSession(mc.world, owner, mod.config());
        //#endif
        current.update(mc, mod.config());
    }

    private void configure(ConfluxConfig config, boolean initial) {
        // Both views share one baker. A low preview reuses the detailed style that is already loaded.
        //#if MC>=260200
        var quality = Minecraft.getInstance().gui.screen() == null && config.minimapEnabled
        //#endif
        //#if MC==260102
        //$$ var quality = Minecraft.getInstance().screen == null && config.minimapEnabled
        //#endif
        //#if MC<=12111
        //$$ var quality = MinecraftClient.getInstance().currentScreen == null && config.minimapEnabled
        //#endif
            && ConfluxMapClient.get().fullscreenMapViewState().minimapRelief(owner.session().dimension(),
                config.minimapFollowRelief, config.minimapRelief, config.reliefDefaultView)
            ? config.minimapReliefQuality : config.reliefQuality;
        boolean nextFancy = quality == ConfluxConfig.ReliefQuality.LOW
            ? (initial ? config.reliefQuality != ConfluxConfig.ReliefQuality.MEDIUM : fancy)
            : quality == ConfluxConfig.ReliefQuality.HIGH;
        if (initial || fancy != nextFancy || outlines != config.reliefOutlines || rounded != config.reliefRoundedFog) {
            fancy = nextFancy;
            outlines = config.reliefOutlines;
            rounded = config.reliefRoundedFog;
            TileBaker.setFast(!fancy);
            MapStyle.set(MapStyle.DEFAULT.withOutline(outlines ? MapStyle.DEFAULT.outline() : 0).withRoundedFog(rounded));
            map.colorsChanged();
        }
        if (!initial && !gpu && config.reliefGpuBaking && GpuBakeCheck.failed()) GpuBakeCheck.retry();
        gpu = config.reliefGpuBaking;
        map.savedFacings(savedFacings(config));
        map.setFogOfWar(config.reliefFogOfWar);
        map.setDepthCaves(true);
    }

    //#if MC>=260102
    private void update(Minecraft mc, ConfluxConfig config) {
    //#endif
    //#if MC<=12111
    //$$ private void update(MinecraftClient mc, ConfluxConfig config) {
    //#endif
        configure(config, false);
        if (BlockLooks.get() == null || BlockLooks.isStale()) {
            boolean reloaded = BlockLooks.get() != null;
            BlockLooks.build();
            map.colorsChanged();
            if (reloaded) {
                for (var chunk : map.chunksNow().values()) dirty(chunk.chunkX, chunk.chunkZ);
            }
        }
        //#if MC>=260102
        boolean fill = config.reliefFillFromSave && mc.getSingleplayerServer() != null && map.importFolder() != null;
        //#endif
        //#if MC<=12111
        //$$ boolean fill = config.reliefFillFromSave && mc.getServer() != null && map.importFolder() != null;
        //#endif
        if (fill && savedChunks == null) {
            savedChunks = SavedChunkImport.start(map, level);
        } else if (!fill && savedChunks != null) {
            savedChunks.stop();
            savedChunks = null;
        }
        //#if MC>=260102
        int cx = mc.player.blockPosition().getX() >> 4;
        int cz = mc.player.blockPosition().getZ() >> 4;
        int radius = mc.options.renderDistance().get() + 1;
        //#endif
        //#if MC<=12111
        //$$ int cx = mc.player.getBlockPos().getX() >> 4;
        //$$ int cz = mc.player.getBlockPos().getZ() >> 4;
        //#endif
        //#if MC>=12001 && MC<=12111
        //$$ int radius = mc.options.getViewDistance().getValue() + 1;
        //#endif
        //#if MC<=11802
        //$$ int radius = mc.options.viewDistance + 1;
        //#endif
        if (ticks % SWEEP_TICKS == 0) {
            for (int ring = 0; ring <= radius; ring++) {
                for (int dz = -ring; dz <= ring; dz++) {
                    for (int dx = -ring; dx <= ring; dx++) {
                        if (Math.max(Math.abs(dx), Math.abs(dz)) != ring) continue;
                        int x = cx + dx, z = cz + dz;
                        long key = key(x,z);
                        //#if MC>=260102
                        if (!changes.containsKey(key) && map.worldChunk(x,z) == null && level.getChunkSource().hasChunk(x,z)) changes.put(key, null);
                        //#endif
                        //#if MC<=12111
                        //$$ if (!changes.containsKey(key) && map.worldChunk(x,z) == null && level.getChunkManager().isChunkLoaded(x,z)) changes.put(key, null);
                        //#endif
                    }
                }
            }
            map.packFar(cx, cz, radius + 2);
        }
        long stop = System.nanoTime() + 4_000_000;
        var it = changes.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            long key = entry.getKey();
            int x = (int)(key >> 32), z = (int)key;
            int[] changed = entry.getValue();
            it.remove();
            //#if MC>=260102
            LevelChunk chunk = level.getChunkSource().getChunk(x, z, ChunkStatus.FULL, false);
            //#endif
            //#if MC<=12111
            //$$ WorldChunk chunk = level.getChunkManager().getChunk(x, z, ChunkStatus.FULL, false);
            //#endif
            if (chunk != null) map.put(ChunkSnapshot.take(chunk, level), map.worldChunk(x,z) == null ? null : changed, cx, cz);
            if (System.nanoTime() >= stop) break;
        }
        //#if MC>=260102
        var eye = BlockPos.containing(mc.player.getEyePosition());
        if ((config.reliefFogOfWar || !level.canSeeSky(eye)) && (!eye.equals(lastEye) || ticks % SWEEP_TICKS == 0)) {
        //#endif
        //#if MC>=12001 && MC<=12111
        //$$ var eye = BlockPos.ofFloored(mc.player.getEyePos());
        //#endif
        //#if MC<=11802
        //$$ var eye = new BlockPos(mc.player.getEyePos());
        //#endif
        //#if MC<=12111
        //$$ if ((config.reliefFogOfWar || !level.isSkyVisible(eye)) && (!eye.equals(lastEye) || ticks % SWEEP_TICKS == 0)) {
        //#endif
            lastEye = eye;
            //#if MC>=260102
            int[] box = sight.spread(BlockLooks.get(), mc.player.getEyePosition(), map.seen());
            //#endif
            //#if MC<=12111
            //$$ int[] box = sight.spread(BlockLooks.get(), mc.player.getEyePos(), map.seen());
            //#endif
            if (box[0] != Integer.MAX_VALUE) map.revealed(box[0],box[1],box[2],box[3],box[4],box[5]);
        }
        //#if MC>=260200
        if (mc.gui.screen() == null && (config.reliefCaves || map.roofless()
        //#endif
        //#if MC==260102
        //$$ if (mc.screen == null && (config.reliefCaves || map.roofless()
        //#endif
        //#if MC<=12111
        //$$ if (mc.currentScreen == null && (config.reliefCaves || map.roofless()
        //#endif
            || config.reliefQuality != ConfluxConfig.ReliefQuality.LOW && !lightweightHud())) warmOpeningView(mc, config);
        map.update();
        if (++ticks % 600 == 0) map.saveSeen();
    }

    /** Warm only the known 1x opening viewport. Visible requests always outrank these tiles. */
    //#if MC>=260102
    private void warmOpeningView(Minecraft mc, ConfluxConfig config) {
    //#endif
    //#if MC<=12111
    //$$ private void warmOpeningView(MinecraftClient mc, ConfluxConfig config) {
    //#endif
        double u = mc.player.getX();
        double v = Projection.v(mc.player.getY(), mc.player.getZ());
        //#if MC>=260102
        int chunkRadius = config.reliefAutoRange ? mc.options.renderDistance().get() : config.reliefRadius;
        double halfWidth = Math.min(chunkRadius * 16.0, mc.getWindow().getGuiScaledWidth() * 0.5);
        double halfHeight = Math.min(chunkRadius * 16.0 * Projection.sin(), mc.getWindow().getGuiScaledHeight() * 0.5);
        //#endif
        //#if MC>=12001 && MC<=12111
        //$$ int chunkRadius = config.reliefAutoRange ? mc.options.getViewDistance().getValue() : config.reliefRadius;
        //#endif
        //#if MC<=11802
        //$$ int chunkRadius = config.reliefAutoRange ? mc.options.viewDistance : config.reliefRadius;
        //#endif
        //#if MC<=12111
        //$$ double halfWidth = Math.min(chunkRadius * 16.0, mc.getWindow().getScaledWidth() * 0.5);
        //$$ double halfHeight = Math.min(chunkRadius * 16.0 * Projection.sin(), mc.getWindow().getScaledHeight() * 0.5);
        //#endif
        int layer = config.reliefCaves ? caveLayer(mc.player.getBlockY()) : TileKey.SURFACE;
        int span = Projection.TILE_UNITS;
        for (int z = (int)Math.floor((v - halfHeight) / span); z <= Math.floor((v + halfHeight) / span); z++) {
            for (int x = (int)Math.floor((u - halfWidth) / span); x <= Math.floor((u + halfWidth) / span); x++) {
                var tile = new TileKey(layer, x, z);
                double distance = Math.hypot(tile.minU() + span * 0.5 - u, tile.minV() + span * 0.5 - v);
                map.want(tile, MapLevel.OUTSIDE_VIEW + distance);
            }
        }
    }
}
