package cn.net.rms.confluxmap.relief.render;

import cn.net.rms.confluxmap.core.store.ColumnStore;
import cn.net.rms.confluxmap.core.tile.ReliefMap;
import cn.net.rms.confluxmap.relief.Projection;
import cn.net.rms.confluxmap.relief.bake.TileKey;
import cn.net.rms.confluxmap.relief.render.gpu.MapTexture;
import cn.net.rms.confluxmap.relief.render.gpu.MapCanvas;
import cn.net.rms.confluxmap.relief.render.gpu.Sampling;
import java.util.HashMap;
import java.util.Map;

/** A coarse, world-aligned first paint from Conflux's already explored surface columns. */
public final class TerrainPreview implements AutoCloseable {
    private static final int SPAN = Projection.TILE_UNITS;
    private static final int SIZE = 32;
    private static final int STEP = SPAN / SIZE;
    private final Map<Long, Tile> tiles = new HashMap<>();
    private long revision;
    private int frame;
    private long lastKey;
    private Tile lastTile;

    private static final class Tile {
        int signature, used;
        MapTexture texture;
        final int[] pixels = new int[SIZE * SIZE];
        final int[] z = new int[SIZE * SIZE];
        void close() { if (texture != null) texture.close(); }
    }

    public void draw(MapLevel level, double detailRadius, ColumnStore store, int minY, int maxY, MapCanvas canvas, MapViewport.View view) {
        frame++;
        var facing = Projection.facing();
        lastTile = null;
        lastKey = Long.MIN_VALUE;
        int loX = floor(view.minU()), loV = floor(view.minV());
        int hiX = floor(view.minU() + view.width()/view.zoom()), hiV = floor(view.minV() + view.height()/view.zoom());
        long deadline = System.nanoTime() + 4_000_000L;
        for (int j = loV; j <= hiV; j++) for (int i = loX; i <= hiX; i++) {
            var detail = level.peek(new TileKey(view.layer(), i, j));
            if (detail != null && detail.fullyCovered()
                && Math.abs((i+.5)*SPAN-view.centerU())+SPAN*.5 <= detailRadius
                && Math.abs((j+.5)*SPAN-view.centerV())+SPAN*.5 <= detailRadius*Projection.sin()) continue;
            long key = key(i,j);
            Tile tile = tiles.get(key);
            int x = i * SPAN;
            int v = j * SPAN;
            int z0 = (int)Math.floor(Projection.zAt(v, minY)) - STEP;
            int z1 = (int)Math.ceil(Projection.zAt(v + SPAN, maxY + 1.0)) + STEP;
            int signature = 1;
            for (int rz = z0 >> 8; rz <= z1 >> 8; rz++) {
                var region = store.region(facing.worldBlockX(x >> 8, rz), facing.worldBlockZ(x >> 8, rz));
                signature = 31 * signature + (region == null ? 0 : region.version() + 1);
            }
            if ((tile == null || tile.signature != signature) && System.nanoTime() < deadline) {
                if (tile == null) { tile = new Tile(); tiles.put(key, tile); }
                tile.signature = signature;
                java.util.Arrays.fill(tile.pixels, 0);
                boolean any = false;
                for (int z = z0; z <= z1; z += STEP) {
                    var region = store.region(facing.worldBlockX(x >> 8, z >> 8), facing.worldBlockZ(x >> 8, z >> 8));
                    if (region == null) continue;
                    for (int px = 0; px < SIZE; px++) {
                        int wx = x + px * STEP + STEP/2;
                        long sample = region.reliefSampleAt(facing.worldBlockX(wx,z) & 255, facing.worldBlockZ(wx,z) & 255);
                        if (sample == 0) continue;
                        int h = (int)(sample >> 32);
                        double row = (Projection.v(h+1,z) - v)/STEP;
                        int first = Math.max(0, (int)Math.floor(row)), last = Math.min(SIZE-1, (int)Math.floor(row+Projection.sin()));
                        int c = (int)sample, abgr = (c & 0xff00ff00) | (c & 0xff) << 16 | (c >>> 16 & 0xff);
                        for (int py = first; py <= last; py++) {
                            int at = py * SIZE + px;
                            tile.pixels[at] = abgr;
                            tile.z[at] = z;
                            any = true;
                        }
                    }
                }
                if (any) {
                    if (tile.texture == null) tile.texture = MapTexture.create("Conflux terrain preview",SIZE,1);
                    tile.texture.write(0,0,0,SIZE,tile.pixels);
                } else { tile.close(); tile.texture = null; }
                revision++;
            }
            if (tile == null) continue;
            tile.used = frame;
            if (tile.texture != null) canvas.rect(tile.texture, Sampling.TILE_CRISP, view.screenX(x),view.screenY(v),
                    view.screenX(x+SPAN),view.screenY(v+SPAN),0,0,1,1,-1);
        }
        tiles.values().removeIf(tile -> { if (tile.used == frame) return false; tile.close(); return true; });
    }
    private static int floor(double u) { return (int)Math.floor(u/SPAN); }
    private static long key(int i, int j) { return ((long)i << 32) | (j & 0xffffffffL); }
    private Tile tile(double u,double v) {
        long k = key(floor(u),floor(v));
        if (lastKey != k) { lastKey = k; lastTile = tiles.get(k); }
        return lastTile;
    }
    private static int index(double u,double v) {
        return (((int)Math.floor(v) & (SPAN-1))/STEP)*SIZE + (((int)Math.floor(u) & (SPAN-1))/STEP);
    }
    boolean known(double u,double v) {
        Tile t = tile(u,v); return t != null && t.pixels[index(u,v)] != 0;
    }
    public ReliefMap.Point pick(double u,double v) {
        Tile t = tile(u,v);
        return known(u,v) ? new ReliefMap.Point((int)Math.floor(u),t.z[index(u,v)]) : null;
    }
    int groundZ(double u, double v) {
        return known(u, v) ? lastTile.z[index(u, v)] : Integer.MIN_VALUE;
    }
    long revision() { return revision; }
    @Override public void close() { tiles.values().forEach(Tile::close); tiles.clear(); lastTile = null; }
}
