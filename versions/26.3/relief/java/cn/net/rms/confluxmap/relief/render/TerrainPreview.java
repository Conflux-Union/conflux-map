package cn.net.rms.confluxmap.relief.render;

import cn.net.rms.confluxmap.core.store.ColumnStore;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import cn.net.rms.confluxmap.core.tile.ReliefMap;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.relief.Facing;
import cn.net.rms.confluxmap.relief.Projection;
import cn.net.rms.confluxmap.relief.bake.TileKey;
import cn.net.rms.confluxmap.relief.render.gpu.MapTexture;
import cn.net.rms.confluxmap.relief.render.gpu.MapCanvas;
import cn.net.rms.confluxmap.relief.render.gpu.Sampling;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Surface columns in world-aligned tiles. The coarse pass covers loading HD tiles.
 * Lightweight mode draws the columns themselves, with height steps and directional shade.
 * Only the GPU canvas turns with the player. No per-angle baking or disk files.
 */
public final class TerrainPreview implements AutoCloseable {
    private static final int SPAN = Projection.TILE_UNITS;
    private static final int COARSE_STEP = SPAN / 32;
    private static final int MAX_WORKERS = 2;
    private final Map<Long, Tile> tiles = new HashMap<>();
    private final boolean lightweight;
    private long revision;
    private int frame;
    private long lastKey;
    private Tile lastTile;

    public TerrainPreview() { this(false); }
    public TerrainPreview(boolean lightweight) { this.lightweight = lightweight; }
    boolean lightweight() { return lightweight; }

    private static final class Tile {
        int used, step;
        RegionColumns[] regions;
        int[] versions;
        MapTexture texture;
        Picture picture;
        CompletableFuture<Picture> task;

        boolean matches(ColumnStore store, Facing facing, int rx, int rz, int count, int step) {
            if (this.step != step || regions == null || regions.length != count) return false;
            for (int i=0; i<count; i++) {
                var region = store.region(facing.worldBlockX(rx, rz+i), facing.worldBlockZ(rx, rz+i));
                if (region != regions[i] || region != null && region.version() != versions[i]) return false;
            }
            return true;
        }

        void upload(Picture result) {
            if (texture != null && (result == null || result.size != picture.size)) {
                texture.close();
                texture = null;
            }
            picture = result;
            if (result != null) {
                if (texture == null) texture = MapTexture.create("Conflux terrain",result.size,1);
                texture.write(0,0,0,result.size,result.pixels);
            }
        }

        void close() {
            if (task != null) task.cancel(false);
            if (texture != null) texture.close();
        }
    }

    private static final class Picture {
        final int size, step;
        final int[] pixels, z;
        Picture(int step) {
            this.step = step;
            size = SPAN / step;
            pixels = new int[size * size];
            z = new int[pixels.length];
        }
        int index(double u,double v) {
            return (((int)Math.floor(v) & (SPAN-1))/step)*size + (((int)Math.floor(u) & (SPAN-1))/step);
        }
        void span(int x, int first, int end, int color, int depth) {
            int abgr = Argb.toAbgr(color);
            for (int row = Math.max(0,first); row < Math.min(end,size); row++) {
                int i = row * size + x;
                pixels[i] = abgr;
                z[i] = depth;
            }
        }
    }

    // Defer refreshes until every visible tile has had a first paint. Otherwise, while
    // exploring, constant changes to the centre region can starve the outer tiles.
    private record Refresh(Tile tile, Facing facing, int x, int v, int z0, int z1,
                           int step, int rz, int count) {
        boolean run(ColumnStore store, boolean lightweight) {
            RegionColumns[] regions = new RegionColumns[count];
            tile.regions = regions;
            tile.versions = new int[count];
            tile.step = step;
            boolean any = false;
            for (int n=0; n<count; n++) {
                var region = store.region(facing.worldBlockX(x>>8,rz+n),facing.worldBlockZ(x>>8,rz+n));
                if (region == null) continue;
                regions[n] = region;
                tile.versions[n] = region.version();
                any = true;
            }
            if (lightweight && any) {
                tile.task = CompletableFuture.supplyAsync(() -> project(regions,facing,x,v,z0,z1,step,true));
                return true;
            }
            if (lightweight && tile.texture != null) {
                // A deferred refresh may already have submitted this texture for this frame.
                tile.task = CompletableFuture.completedFuture(null);
                return true;
            }
            tile.upload(any ? project(regions,facing,x,v,z0,z1,step,false) : null);
            return false;
        }
    }

    private static Picture project(RegionColumns[] regions, Facing facing, int x, int v, int z0, int z1, int step,
                                   boolean shaded) {
        int size = SPAN / step;
        Picture picture = null;
        int[] previous = new int[size], previousColor = new int[size];
        java.util.Arrays.fill(previous, Integer.MIN_VALUE);
        for (int z = z0; z <= z1; z += step) {
            var region = regions[(z >> 8) - (z0 >> 8)];
            if (region == null) {
                java.util.Arrays.fill(previous, Integer.MIN_VALUE);
                continue;
            }
            for (int px = 0; px < size; px++) {
                int wx = x + px * step + step/2;
                long sample = region.reliefSampleAt(facing.worldBlockX(wx,z) & 255, facing.worldBlockZ(wx,z) & 255);
                if (sample == 0) {
                    previous[px] = Integer.MIN_VALUE;
                    continue;
                }
                int h = (int)(sample >> 32);
                int color = (int)sample;
                int start = (int)Math.floor((Projection.v(h+1,z)-v)/step);
                int end = (int)Math.floor((Projection.v(h+1,z+step)-v)/step) + 1;
                int prior = previous[px];
                if (shaded && prior != Integer.MIN_VALUE && prior > h) {
                    int wall = (int)Math.floor((Projection.v(prior+1,z)-v)/step);
                    if (wall < size && start > 0) {
                        if (picture == null) picture = new Picture(step);
                        picture.span(px,wall,start,Argb.scale(previousColor[px],.65f),z-step);
                    }
                    color = Argb.scale(color, .88f);
                }
                if (start < size && end > 0) {
                    if (picture == null) picture = new Picture(step);
                    picture.span(px,start,end,color,z);
                }
                previous[px] = h;
                previousColor[px] = (int)sample;
            }
        }
        return picture;
    }

    public void draw(MapLevel level, double detailRadius, ColumnStore store, int minY, int maxY,
                     MapCanvas canvas, MapViewport.View view, float opacity) {
        frame++;
        var facing = Projection.facing();
        lastTile = null;
        lastKey = Long.MIN_VALUE;
        int loX = floor(view.minU()), loV = floor(view.minV());
        int hiX = floor(view.minU() + view.width()/view.zoom()), hiV = floor(view.minV() + view.height()/view.zoom());
        int step = lightweight ? Math.clamp(Integer.highestOneBit((int)(1/view.zoom())),1,COARSE_STEP) : COARSE_STEP;
        int tint = Math.round(opacity * 255) << 24 | 0xFFFFFF;
        var circle = view.round() ? Circle.in(view) : null;
        int busy = 0;
        var deferred = new java.util.ArrayList<Refresh>(MAX_WORKERS);
        for (Tile tile : tiles.values()) {
            if (tile.task == null) continue;
            if (tile.task.isDone()) {
                tile.upload(tile.task.join());
                tile.task = null;
                revision++;
            } else busy++;
        }
        long deadline = System.nanoTime() + 4_000_000L;
        // The centre should be ready first. Walk concentric rings without sorting or allocating a work list.
        int cx = floor(view.centerU()), cv = floor(view.centerV());
        int rings = Math.max(Math.max(cx-loX,hiX-cx),Math.max(cv-loV,hiV-cv));
        for (int ring=0; ring<=rings; ring++) {
            for (int j=Math.max(loV,cv-ring); j<=Math.min(hiV,cv+ring); j++) {
                int stride = Math.abs(j-cv) == ring ? 1 : ring*2;
                for (int i=cx-ring; i<=cx+ring; i+=stride) {
                    if (i<loX || i>hiX) continue;
                    if (!lightweight) {
                        var detail = level.peek(new TileKey(view.layer(), i, j));
                        if (detail != null && detail.fullyCovered()
                            && Math.abs((i+.5)*SPAN-view.centerU())+SPAN*.5 <= detailRadius
                            && Math.abs((j+.5)*SPAN-view.centerV())+SPAN*.5 <= detailRadius*Projection.sin()) continue;
                    }
                    int x = i * SPAN, v = j * SPAN;
                    long key = key(i,j);
                    Tile tile = tiles.get(key);
                    if ((tile == null || tile.task == null) && busy < MAX_WORKERS && System.nanoTime() < deadline) {
                        int z0 = Math.floorDiv((int)Math.floor(Projection.zAt(v,minY)),step)*step - step;
                        int z1 = (int)Math.ceil(Projection.zAt(v+SPAN,maxY+1.0)) + step;
                        int rz = z0 >> 8, count = (z1 >> 8) - rz + 1;
                        if (tile == null) { tile = new Tile(); tiles.put(key,tile); }
                        if (!tile.matches(store,facing,x>>8,rz,count,step)) {
                            var update = new Refresh(tile,facing,x,v,z0,z1,step,rz,count);
                            if (lightweight && tile.regions != null) {
                                if (deferred.size() < MAX_WORKERS) deferred.add(update);
                            } else if (update.run(store,lightweight)) busy++;
                            else revision++;
                        }
                    }
                    if (tile == null) continue;
                    tile.used = frame;
                    if (tile.texture == null) continue;
                    float ax = view.screenX(x), ay = view.screenY(v), bx = view.screenX(x+SPAN), by = view.screenY(v+SPAN);
                    if (circle == null) canvas.rect(tile.texture, Sampling.CLAMP_CRISP,ax,ay,bx,by,0,0,1,1,tint);
                    else {
                        var part = circle.clip(ax,ay,bx,by,0,0,1,1);
                        if (part != null) canvas.quad(tile.texture,Sampling.CLAMP_CRISP,part.corners(),part.uvs(),tint);
                    }
                }
            }
        }
        for (var refresh : deferred) {
            if (busy >= MAX_WORKERS) break;
            if (refresh.run(store,true)) busy++;
            else revision++;
        }
        tiles.values().removeIf(tile -> { if (tile.used == frame) return false; tile.close(); return true; });
    }

    private static int floor(double u) { return (int)Math.floor(u/SPAN); }
    private static long key(int i, int j) { return ((long)i << 32) | (j & 0xffffffffL); }
    boolean known(double u,double v) {
        long k = key(floor(u),floor(v));
        if (lastKey != k) { lastKey = k; lastTile = tiles.get(k); }
        Picture image = lastTile == null ? null : lastTile.picture;
        return image != null && image.pixels[image.index(u,v)] != 0;
    }
    public ReliefMap.Point pick(double u,double v) {
        int z = groundZ(u,v);
        return z == Integer.MIN_VALUE ? null : new ReliefMap.Point((int)Math.floor(u),z);
    }
    int groundZ(double u, double v) {
        return known(u,v) ? lastTile.picture.z[lastTile.picture.index(u,v)] : Integer.MIN_VALUE;
    }
    public long revision() { return revision; }
    @Override public void close() { tiles.values().forEach(Tile::close); tiles.clear(); lastTile = null; revision++; }
}
