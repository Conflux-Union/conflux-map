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
    // Include the full shadow footprint in tile invalidation, including across region seams.
    private static final int SHADOW_STEPS = 6;
    private final Map<Long, Tile> tiles = new HashMap<>();
    private final boolean lightweight;
    private BalancedSurface near;
    private long revision;
    private int frame;
    private long lastKey;
    private Tile lastTile;

    public TerrainPreview() { this(false); }
    public TerrainPreview(boolean lightweight) { this.lightweight = lightweight; }
    boolean lightweight() { return lightweight; }

    public void balanced(boolean enabled) {
        if ((near != null) == enabled) return;
        if (near != null) near.close();
        near = enabled ? new BalancedSurface() : null;
        revision++;
    }

    public int detailTiles() { return near == null ? 0 : near.drawn(); }
    boolean needsDetail(int i,int j) { return !lightweight || near != null && near.intersects(i,j); }
    public boolean useDetail(double u, double v) {
        return !lightweight || near != null && (near.detailed(u,v) || !known(u,v) && near.covers(u,v));
    }
    boolean covered(double u,double v) { return known(u,v) || near != null && near.covers(u,v); }

    private static final class Tile {
        int used, step, density;
        RegionColumns[] regions;
        int[] versions;
        MapTexture texture;
        Picture picture;
        CompletableFuture<Picture> task;

        boolean matches(ColumnStore store, Facing facing, int rx, int rz, int count, int rows, int step, int density) {
            if (this.density != density || this.step != step || regions == null || regions.length != count) return false;
            for (int i=0; i<count; i++) {
                int u = rx + i / rows, z = rz + i % rows;
                var region = store.region(facing.worldBlockX(u,z), facing.worldBlockZ(u,z));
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
        final int size, step, density;
        final int[] pixels, z;
        Picture(int step, int density) {
            this.step = step;
            this.density = density;
            size = SPAN * density / step;
            pixels = new int[size * size];
            z = new int[pixels.length];
        }
        int index(double u,double v) {
            int mask = SPAN * density - 1;
            return (((int)Math.floor(v*density) & mask)/step)*size + (((int)Math.floor(u*density) & mask)/step);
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
                           int step, int density, int rx, int rz, int rows, int count) {
        boolean run(ColumnStore store, boolean lightweight) {
            RegionColumns[] regions = new RegionColumns[count];
            tile.regions = regions;
            tile.versions = new int[count];
            tile.step = step;
            tile.density = density;
            boolean any = false;
            for (int n=0; n<count; n++) {
                int u = rx + n / rows, z = rz + n % rows;
                var region = store.region(facing.worldBlockX(u,z),facing.worldBlockZ(u,z));
                if (region == null) continue;
                regions[n] = region;
                tile.versions[n] = region.version();
                any |= u == (x >> 8);
            }
            if (lightweight && any) {
                tile.task = CompletableFuture.supplyAsync(() -> projectSurface(regions));
                return true;
            }
            if (lightweight && tile.texture != null) {
                // A deferred refresh may already have submitted this texture for this frame.
                tile.task = CompletableFuture.completedFuture(null);
                return true;
            }
            tile.upload(any ? project(regions,facing,x,v,z0,z1,step) : null);
            return false;
        }

        // A sliding strip holds just the neighbouring columns required for the slope normal,
        // skylight and the short shadows cast from the upper left. Reused for every rotation.
        private Picture projectSurface(RegionColumns[] regions) {
            int cells = SPAN / step;
            int stride = cells + SHADOW_STEPS + 1;
            long[][] strip = new long[SHADOW_STEPS + 2][stride];
            Picture result = null;
            double scale = (double)density / step;
            for (int z = z0 - SHADOW_STEPS * step; z <= z1 + step; z += step) {
                long[] line = strip[0];
                System.arraycopy(strip,1,strip,0,strip.length - 1);
                strip[strip.length - 1] = line;
                for (int i=0; i<stride; i++) {
                    int u = x + (i - SHADOW_STEPS) * step + step/2;
                    RegionColumns region = regions[((u >> 8) - rx) * rows + (z >> 8) - rz];
                    line[i] = region == null ? 0 : region.reliefSampleAt(
                        facing.worldBlockX(u,z) & 255, facing.worldBlockZ(u,z) & 255);
                }
                if (z <= z0) continue;
                int depth = z - step;
                long[] current = strip[SHADOW_STEPS];
                long[] north = strip[SHADOW_STEPS-1];
                for (int i=SHADOW_STEPS; i<stride-1; i++) {
                    long sample = current[i];
                    if (sample == 0) continue;
                    int h = height(sample);
                    int start = (int)Math.floor((Projection.v(h+1,depth)-v)*scale);
                    int end = (int)Math.floor((Projection.v(h+1,z)-v)*scale);
                    int wall = north[i] == 0 ? start : Math.min(start,
                        (int)Math.floor((Projection.v(height(north[i])+1,depth)-v)*scale));
                    if (wall >= cells*density || end < 0) continue;
                    if (result == null) result = new Picture(step,density);
                    int west = delta(current[i-1],h), east = delta(current[i+1],h);
                    int back = delta(north[i],h), front = delta(line[i],h);
                    // Bounded slopes keep single tall trunks from blackening neighbouring blocks.
                    //#if MC>=12101
                    float slope = Math.clamp((east-west + front-back)*.07f/step,-.16f,.16f);
                    //#endif
                    //#if MC==12006
                    //$$ float slope = net.minecraft.util.math.MathHelper.clamp((east-west + front-back)*.07f/step,-.16f,.16f);
                    //#endif
                    //#if MC<=12001
                    //$$ float slope = cn.net.rms.confluxmap.core.util.Clamp.clamp((east-west + front-back)*.07f/step,-.16f,.16f);
                    //#endif
                    float occlusion = Math.min(.18f, .045f * (above(west)+above(east)+above(back)+above(front))/step);
                    float shadow = 0;
                    for (int d=1; d<=SHADOW_STEPS; d++) {
                        long[] upstream = strip[SHADOW_STEPS-d];
                        int rise = Math.max(delta(upstream[i-d],h), delta(upstream[i-d/2],h));
                        if (rise > 0) {
                            float reach = (SHADOW_STEPS+1-d)/(float)SHADOW_STEPS;
                            //#if MC>=12101
                            shadow = Math.max(shadow,reach * Math.clamp((rise - .65f*d*step)*.11f,0f,.32f));
                            //#endif
                            //#if MC==12006
                            //$$ shadow = Math.max(shadow,reach * net.minecraft.util.math.MathHelper.clamp((rise - .65f*d*step)*.11f,0f,.32f));
                            //#endif
                            //#if MC<=12001
                            //$$ shadow = Math.max(shadow,reach * cn.net.rms.confluxmap.core.util.Clamp.clamp((rise - .65f*d*step)*.11f,0f,.32f));
                            //#endif
                        }
                    }
                    float sun = 1.04f + slope - occlusion - shadow;
                    int color = lit((int)sample,sun);
                    int side = wall < start ? lit((int)north[i],.64f - shadow*.5f) : 0;
                    int col = (i-SHADOW_STEPS) * density;
                    for (int dx=0; dx<density; dx++) {
                        if (wall < start) {
                            result.span(col+dx,wall,start,side,depth-step);
                            if (start-wall > 1)
                                result.span(col+dx,start-1,start,Argb.scale(side,.78f),depth-step);
                        }
                        // A narrow sunlit edge separates a horizontal top from an exposed side.
                        float rim = density == 2 && (dx == 0 && west < 0 || dx == 1 && east < 0) ? 1.08f : 1f;
                        result.span(col+dx,start,end+1,rim == 1 ? color : Argb.scale(color,rim),depth);
                    }
                }
            }
            return result;
        }

        private static int height(long sample) { return (int)(sample >> 32); }
        private static int delta(long sample,int h) { return sample == 0 ? 0 : height(sample)-h; }
        //#if MC>=12101
        private static int above(int d) { return Math.clamp(d,0,2); }
        //#endif
        //#if MC==12006
        //$$ private static int above(int d) { return net.minecraft.util.math.MathHelper.clamp(d,0,2); }
        //#endif
        //#if MC<=12001
        //$$ private static int above(int d) { return cn.net.rms.confluxmap.core.util.Clamp.clamp(d,0,2); }
        //#endif
        private static int lit(int color,float sun) {
            int grey = Argb.luminance(color);
            // Preserve biome hues. Recover a little chroma lost when averaging block textures.
            float bias = -.22f * grey * sun;
            float gain = 1.22f * sun;
            //#if MC>=12101
            return Argb.pack(255,Math.clamp((int)(Argb.red(color)*gain+bias),0,255),
                Math.clamp((int)(Argb.green(color)*gain+bias),0,255),
                Math.clamp((int)(Argb.blue(color)*gain+bias),0,255));
            //#endif
            //#if MC==12006
            //$$ return Argb.pack(255,net.minecraft.util.math.MathHelper.clamp((int)(Argb.red(color)*gain+bias),0,255),
                //$$ net.minecraft.util.math.MathHelper.clamp((int)(Argb.green(color)*gain+bias),0,255),
                //$$ net.minecraft.util.math.MathHelper.clamp((int)(Argb.blue(color)*gain+bias),0,255));
            //#endif
            //#if MC<=12001
            //$$ return Argb.pack(255,cn.net.rms.confluxmap.core.util.Clamp.clamp((int)(Argb.red(color)*gain+bias),0,255),
                //$$ cn.net.rms.confluxmap.core.util.Clamp.clamp((int)(Argb.green(color)*gain+bias),0,255),
                //$$ cn.net.rms.confluxmap.core.util.Clamp.clamp((int)(Argb.blue(color)*gain+bias),0,255));
            //#endif
        }
    }

    private static Picture project(RegionColumns[] regions, Facing facing, int x, int v, int z0, int z1, int step) {
        int size = SPAN / step;
        Picture picture = null;
        for (int z = z0; z <= z1; z += step) {
            var region = regions[(z >> 8) - (z0 >> 8)];
            if (region == null) continue;
            for (int px = 0; px < size; px++) {
                int wx = x + px * step + step/2;
                long sample = region.reliefSampleAt(facing.worldBlockX(wx,z) & 255, facing.worldBlockZ(wx,z) & 255);
                if (sample == 0) continue;
                int h = (int)(sample >> 32);
                int color = (int)sample;
                int start = (int)Math.floor((Projection.v(h+1,z)-v)/step);
                int end = (int)Math.floor((Projection.v(h+1,z+step)-v)/step) + 1;
                if (start < size && end > 0) {
                    if (picture == null) picture = new Picture(step,1);
                    picture.span(px,start,end,color,z);
                }
            }
        }
        return picture;
    }

    public void draw(MapLevel level, double detailRadius, ColumnStore store, int minY, int maxY,
                     MapCanvas canvas, MapViewport.View view, float opacity) {
        frame++;
        if (near != null && near.begin(level,view,detailRadius)) revision++;
        var facing = Projection.facing();
        lastTile = null;
        lastKey = Long.MIN_VALUE;
        int loX = floor(view.minU()), loV = floor(view.minV());
        int hiX = floor(view.minU() + view.width()/view.zoom()), hiV = floor(view.minV() + view.height()/view.zoom());
        // At 1x and above resolve tops and their narrow front faces separately.
        // Below 1x keep an extra sample per axis for the GPU's minification filter.
        int density = lightweight && view.zoom() >= 1 ? 2 : 1;
        //#if MC>=12101
        int step = lightweight ? Math.clamp(Integer.highestOneBit((int)(.5/view.zoom())),1,COARSE_STEP) : COARSE_STEP;
        //#endif
        //#if MC==12006
        //$$ int step = lightweight ? net.minecraft.util.math.MathHelper.clamp(Integer.highestOneBit((int)(.5/view.zoom())),1,COARSE_STEP) : COARSE_STEP;
        //#endif
        //#if MC<=12001
        //$$ int step = lightweight ? cn.net.rms.confluxmap.core.util.Clamp.clamp(Integer.highestOneBit((int)(.5/view.zoom())),1,COARSE_STEP) : COARSE_STEP;
        //#endif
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
                        int rx = (x - (lightweight ? SHADOW_STEPS * step : 0)) >> 8;
                        int rz = (z0 - (lightweight ? SHADOW_STEPS * step : 0)) >> 8;
                        int rows = ((z1 + (lightweight ? step : 0)) >> 8) - rz + 1;
                        int count = rows * (((x + SPAN - (lightweight ? 0 : 1)) >> 8) - rx + 1);
                        if (tile == null) { tile = new Tile(); tiles.put(key,tile); }
                        if (!tile.matches(store,facing,rx,rz,count,rows,step,density)) {
                            var update = new Refresh(tile,facing,x,v,z0,z1,step,density,rx,rz,rows,count);
                            if (lightweight && tile.regions != null) {
                                if (deferred.size() < MAX_WORKERS) deferred.add(update);
                            } else if (update.run(store,lightweight)) busy++;
                            else revision++;
                        }
                    }
                    if (tile != null) tile.used = frame;
                    if (near != null && near.draw(canvas,circle,view,tile == null ? null : tile.texture,i,j,tint)) continue;
                    if (tile == null || tile.texture == null) continue;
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
    @Override public void close() {
        balanced(false);
        tiles.values().forEach(Tile::close);
        tiles.clear();
        lastTile = null;
        revision++;
    }
}
