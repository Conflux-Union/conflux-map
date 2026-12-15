package cn.net.rms.confluxmap.relief.render;

import cn.net.rms.confluxmap.relief.Projection;
import cn.net.rms.confluxmap.relief.bake.TileKey;
import cn.net.rms.confluxmap.relief.render.gpu.MapCanvas;
import cn.net.rms.confluxmap.relief.render.gpu.MapTexture;

/**
 * Near layer for the surface preview, using Diorama's existing MapLevel tile queue and textures
 * (Dara Adedeji, https://github.com/SunkenInTime/diorama, MIT). No new disk cache or angle bakes.
 */
final class BalancedSurface implements AutoCloseable {
    private static final int SPAN = Projection.TILE_UNITS;
    // Radius in chunks. At most 4 x 4 tiles on the map or 3 x 3 on the HUD, independent of zoom.
    private static final int MAP_CHUNKS = 12, HUD_CHUNKS = 6;
    private static final int GRID = 60, OFFSET = 96;
    private MapLevel level;
    private MapTexture transparent;
    private int centerX, centerY, chunks;
    private int drawn;
    private long version = -1;

    boolean begin(MapLevel map, MapViewport.View view, double limit) {
        level = map;
        drawn = 0;
        int x = (int)Math.round(view.centerU() * GRID / SPAN);
        int y = (int)Math.round(view.centerV() * GRID / SPAN);
        int radius = (int)(Math.min(limit / 16, view.follows() ? HUD_CHUNKS : MAP_CHUNKS));
        long next = map.coverageVersion();
        boolean changed = version != next || chunks != radius || centerX != x || centerY != y;
        centerX = x;
        centerY = y;
        chunks = radius;
        version = next;
        return changed;
    }

    int drawn() { return drawn; }

    boolean intersects(int i, int j) {
        double dx = Math.max(0,Math.abs(centerX - (i+.5)*GRID) - GRID*.5);
        double dy = Math.max(0,Math.abs(centerY - (j+.5)*GRID) - GRID*.5);
        double radius = chunks * GRID / 8.0;
        return dx*dx + dy*dy < radius*radius;
    }

    private boolean missing(int i,int j) {
        var tile = level.peek(new TileKey(TileKey.SURFACE,i,j));
        return tile == null || tile.texture() == null || tile.isEmpty();
    }

    // The red and green bytes carry the centre in tile-local units, blue carries radius and seams.
    private int params(int i, int j, int tint) {
        int edges = (missing(i-1,j) ? 1 : 0) | (missing(i,j-1) ? 2 : 0)
            | (missing(i+1,j) ? 4 : 0) | (missing(i,j+1) ? 8 : 0);
        return (tint & 0xff000000) | (centerX - i*GRID + OFFSET) << 16 | (centerY - j*GRID + OFFSET) << 8
            | chunks << 4 | edges;
    }

    // The midpoint of the blend in balanced.fsh is the boundary for picking and selection.
    boolean detailed(double u,double v) {
        double dx = u*GRID/SPAN-centerX, dy = v*GRID/SPAN-centerY;
        double mid = .75*chunks*GRID/8;
        return dx*dx+dy*dy <= mid*mid;
    }

    boolean covers(double u,double v) {
        int i = (int)Math.floor(u/SPAN), j = (int)Math.floor(v/SPAN);
        if (!intersects(i,j)) return false;
        double dx = u*GRID/SPAN-centerX, dy = v*GRID/SPAN-centerY;
        double radius = chunks*GRID/8.0;
        if (dx*dx+dy*dy >= radius*radius) return false;
        var tile = level.peek(new TileKey(TileKey.SURFACE,i,j));
        int cells = Projection.COVERAGE_CELLS;
        return tile != null && tile.texture() != null
            && tile.coverage((int)((u-i*SPAN)*cells/SPAN),(int)((v-j*SPAN)*cells/SPAN)) > 0;
    }

    boolean draw(MapCanvas canvas, Circle circle, MapViewport.View view, MapTexture base, int i,int j,int tint) {
        if (!intersects(i,j)) return false;
        float x0 = view.screenX(i*SPAN), y0 = view.screenY(j*SPAN);
        float x1 = view.screenX((i+1)*SPAN), y1 = view.screenY((j+1)*SPAN);
        var key = new TileKey(TileKey.SURFACE,i,j);
        var tile = level.want(key, Math.hypot((i+.5)*SPAN-view.centerU(), (j+.5)*SPAN-view.centerV()));
        if (tile == null || tile.texture() == null || tile.isEmpty()) return false;
        var part = circle == null ? new Circle.Quads(new float[]{x0,y0,x0,y1,x1,y1,x1,y0},
            new float[]{0,0,0,1,1,1,1,0}) : circle.clip(x0,y0,x1,y1,0,0,1,1);
        if (part == null) return true;
        if (base == null) {
            // HD may already be resident when the surface is still queued or absent from the flat cache.
            if (transparent == null) {
                transparent = MapTexture.create("Conflux empty surface",1,1);
                transparent.write(0,0,0,1,new int[1]);
            }
            base = transparent;
        }
        canvas.balanced(base,tile.texture(),part.corners(),part.uvs(),params(i,j,tint));
        drawn++;
        return true;
    }

    @Override public void close() {
        if (transparent != null) transparent.close();
        transparent = null;
        level = null;
        version = -1;
        drawn = 0;
    }
}
