package cn.net.rms.confluxmap.relief.render;

import cn.net.rms.confluxmap.core.export.MapExportBounds;
import cn.net.rms.confluxmap.core.tile.ReliefMap;
import cn.net.rms.confluxmap.core.tile.TurningSurface;
import cn.net.rms.confluxmap.relief.Projection;
import cn.net.rms.confluxmap.relief.bake.BlockLooks;
import cn.net.rms.confluxmap.relief.bake.MapPick;
import cn.net.rms.confluxmap.relief.bake.TileKey;
import cn.net.rms.confluxmap.relief.bake.TileSpots;
import cn.net.rms.confluxmap.relief.render.gpu.MapCanvas;
import cn.net.rms.confluxmap.relief.render.gpu.MapTexture;
import cn.net.rms.confluxmap.relief.render.gpu.Sampling;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Conflux chunk selection over Diorama's camera-aligned tiles. X is a screen column, but Z
 * depends on the face visible at each pixel. Use the same picking data as the menu.
 */
public final class ReliefSelection implements AutoCloseable {
    private static final int SPAN = Projection.TILE_UNITS;
    private static final int UNKNOWN = Integer.MIN_VALUE;
    private final Map<TileKey, Ground> tiles = new HashMap<>();
    private MapTexture texture;
    private int[] pixels, rows, columns;
    private int size, frame;
    private MapViewport.View lastView;
    private ReliefMap.Camera lastPlane;
    private MapExportBounds lastSelection;
    private int lastGrid, lastFill, lastBorder;
    private long previewRevision;
    private int labelX, labelY;

    private static final class Ground {
        MapTile tile;
        int revision, used;
        int[] spots;
        CompletableFuture<int[]> traced;

        void cancel() {
            if (traced != null) traced.cancel(false);
        }
    }

    // Caves have no disk picking grid. Trace only visible tiles, off the render thread.
    private static int[] trace(MapLevel level, BlockLooks looks, TileKey key, boolean fog) {
        var pick = new MapPick(level, looks, key, fog).prepareTile();
        int[] z = new int[SPAN * SPAN];
        for (int y = 0; y < SPAN; y++) for (int x = 0; x < SPAN; x++) {
            z[y * SPAN + x] = pick.pick(key.minU() + x + .5, key.minV() + y + .5) == MapPick.FOUND ? pick.z : UNKNOWN;
        }
        return z;
    }

    private boolean prepare(MapViewport.View view, MapExportBounds bounds, int grid) {
        if (bounds == null && grid == 0) {
            if (texture != null) close();
            return false;
        }
        int width = view.width(), height = view.height();
        if (width <= 0 || height <= 0) return false;
        int edge = Math.max(width, height);
        if (size != edge) {
            close();
            size = edge;
            texture = MapTexture.create("Conflux selection", size, 1);
            pixels = new int[size * size];
            rows = new int[size * size];
        }
        return true;
    }

    public void drawTurning(MapCanvas canvas, MapViewport.View view, TurningSurface surface,
                            MapExportBounds bounds, int grid, int fill, int border) {
        if (!prepare(view, bounds, grid)) return;
        if (columns == null) columns = new int[pixels.length];
        if (surface.revision() != previewRevision || lastView == null) {
            for (int y = 0; y < view.height(); y++) for (int x = 0; x < view.width(); x++) {
                int i = y * size + x;
                columns[i] = surface.worldX(x + .5,y + .5);
                rows[i] = surface.worldZ(x + .5,y + .5);
            }
        }
        present(canvas, view, null, bounds, grid, fill, border, surface.revision(),
            surface.revision() != previewRevision || lastView == null || !java.util.Objects.equals(bounds,lastSelection)
                || grid != lastGrid || fill != lastFill || border != lastBorder);
    }

    public void draw(MapCanvas canvas, MapLevel level, MapViewport.View view, TerrainPreview preview,
                     ReliefMap.Camera plane, MapExportBounds bounds, int grid, int fill, int border) {
        if (!prepare(view, bounds, grid)) return;
        int width = view.width(), height = view.height();
        frame++;
        long stamp = preview == null ? 0 : preview.revision();
        boolean moved = !view.equals(lastView) || !java.util.Objects.equals(plane, lastPlane) || stamp != previewRevision;
        boolean changed = moved || !java.util.Objects.equals(bounds, lastSelection) || grid != lastGrid || fill != lastFill || border != lastBorder;
        int u0 = (int)Math.floor(view.minU() / SPAN), v0 = (int)Math.floor(view.minV() / SPAN);
        int u1 = (int)Math.ceil((view.minU() + width / view.zoom()) / SPAN);
        int v1 = (int)Math.ceil((view.minV() + height / view.zoom()) / SPAN);
        for (int j = v0; j < v1; j++) for (int i = u0; i < u1; i++) {
            TileKey key = new TileKey(view.layer(), i, j);
            MapTile tile = preview != null && !preview.needsDetail(i,j) ? null : level.peek(key);
            Ground ground = tiles.computeIfAbsent(key, k -> new Ground());
            boolean refresh = moved || ground.used == 0;
            ground.used = frame;
            if (ground.tile != tile || tile != null && ground.revision != tile.selectionRevision()) {
                ground.cancel();
                ground.tile = tile;
                ground.revision = tile == null ? 0 : tile.selectionRevision();
                ground.spots = null;
                ground.traced = null;
                refresh = true;
            }
            if (tile != null && !tile.isEmpty() && ground.spots == null) {
                if (ground.traced != null) {
                    ground.spots = ground.traced.getNow(null);
                } else {
                    var saved = key.isCave() || level.savedMap() == null ? null : tile.spots(level.savedMap(), key);
                    if (saved != null) ground.spots = saved.getNow(null);
                    if (ground.spots == null && (saved == null || saved.isDone())) {
                        // Old tiles may have a colour image without a picking grid.
                        var looks = BlockLooks.get();
                        boolean fog = level.fogOfWar();
                        if (looks != null) ground.traced = CompletableFuture.supplyAsync(
                            () -> trace(level, looks, key, fog), MapLevel.SURFACES);
                    }
                }
                refresh |= ground.spots != null;
            }
            if (refresh) {
                sample(view, key, ground, preview, plane);
                changed = true;
            }
        }
        tiles.values().removeIf(g -> { if (g.used == frame) return false; g.cancel(); return true; });
        present(canvas, view, plane, bounds, grid, fill, border, stamp, changed);
    }

    private void present(MapCanvas canvas, MapViewport.View view, ReliefMap.Camera plane,
                         MapExportBounds bounds, int grid, int fill, int border, long stamp, boolean changed) {
        int width = view.width(), height = view.height();
        if (changed) {
            paint(view, bounds, grid, fill, border);
            texture.write(0, 0, 0, size, pixels);
            lastView = view;
            lastPlane = plane;
            lastSelection = bounds;
            lastGrid = grid;
            lastFill = fill;
            lastBorder = border;
            previewRevision = stamp;
        }
        canvas.rect(texture, Sampling.CLAMP_CRISP, view.x(), view.y(), view.x() + width, view.y() + height, 0, 0, (float)width / size, (float)height / size, -1);
    }

    private void sample(MapViewport.View view, TileKey key, Ground ground, TerrainPreview preview, ReliefMap.Camera plane) {
        int left = Math.max(0, Math.round(view.screenX(key.minU())) - view.x());
        int top = Math.max(0, Math.round(view.screenY(key.minV())) - view.y());
        int right = Math.min(view.width(), Math.round(view.screenX(key.minU() + SPAN)) - view.x());
        int bottom = Math.min(view.height(), Math.round(view.screenY(key.minV() + SPAN)) - view.y());
        for (int y = top; y < bottom; y++) {
            double v = view.minV() + (y + .5) / view.zoom();
            int planeZ = plane == null ? UNKNOWN : (int)Math.floor(Projection.zAt(v, plane.referenceY()));
            //#if MC>=12101
            int row = Math.clamp((int)((v - key.minV()) * Projection.PIXELS_PER_UNIT), 0, TileSpots.ROWS - 1);
            //#endif
            //#if MC==12006
            //$$ int row = net.minecraft.util.math.MathHelper.clamp((int)((v - key.minV()) * Projection.PIXELS_PER_UNIT), 0, TileSpots.ROWS - 1);
            //#endif
            //#if MC<=12001
            //$$ int row = cn.net.rms.confluxmap.core.util.Clamp.clamp((int)((v - key.minV()) * Projection.PIXELS_PER_UNIT), 0, TileSpots.ROWS - 1);
            //#endif
            for (int x = left; x < right; x++) {
                double u = view.minU() + (x + .5) / view.zoom();
                //#if MC>=12101
                int col = Math.clamp((int)(u - key.minU()), 0, SPAN - 1);
                //#endif
                //#if MC==12006
                //$$ int col = net.minecraft.util.math.MathHelper.clamp((int)(u - key.minU()), 0, SPAN - 1);
                //#endif
                //#if MC<=12001
                //$$ int col = cn.net.rms.confluxmap.core.util.Clamp.clamp((int)(u - key.minU()), 0, SPAN - 1);
                //#endif
                int z = ground.spots == null || preview != null && !preview.useDetail(u,v) ? UNKNOWN : ground.traced == null
                    ? TileSpots.z(key, ground.spots, col, row) : ground.spots[row / Projection.PIXELS_PER_UNIT * SPAN + col];
                if (z == UNKNOWN && preview != null) z = preview.groundZ(u, v);
                rows[y * size + x] = z == UNKNOWN ? planeZ : z;
            }
        }
    }

    private void paint(MapViewport.View view, MapExportBounds bounds, int grid, int fill, int border) {
        int minX = view.width(), maxX = -1, minY = view.height(), maxY = -1;
        for (int y = 0; y < view.height(); y++) {
            int previousX = UNKNOWN;
            for (int x = 0; x < view.width(); x++) {
                int at = y * size + x, z = rows[at];
                int wx = columns != null ? columns[at] : (int)Math.floor(view.minU() + (x + .5) / view.zoom());
                int color = 0;
                if (z != UNKNOWN) {
                    boolean line = x > 0 && ((wx >> 4) != (previousX >> 4) || (z >> 4) != (rows[at - 1] >> 4))
                        || y > 0 && ((z >> 4) != (rows[at - size] >> 4)
                        || columns != null && (wx >> 4) != (columns[at-size] >> 4));
                    if (line) color = grid;
                    if (bounds != null && wx >= bounds.minX() && wx <= bounds.maxX() && inside(z, bounds)) {
                        // Elevation can change the projected Z between adjacent columns as well as rows.
                        boolean edge = columns == null && (view.minU() + (x - .5) / view.zoom() < bounds.minX()
                            || view.minU() + (x + 1.5) / view.zoom() >= bounds.maxX() + 1.0)
                            || x > 0 && outside(at - 1, bounds)
                            || x + 1 < view.width() && outside(at + 1, bounds)
                            || y > 0 && outside(at - size, bounds)
                            || y + 1 < view.height() && outside(at + size, bounds);
                        color = edge ? border : color == 0 ? fill : color;
                        minX = Math.min(minX, x);
                        maxX = Math.max(maxX, x);
                        minY = Math.min(minY, y);
                        maxY = Math.max(maxY, y);
                    }
                }
                pixels[at] = color;
                previousX = wx;
            }
        }
        labelX = maxX < 0 ? -1 : (minX + maxX) / 2;
        labelY = (minY + maxY) / 2;
    }

    private boolean outside(int index, MapExportBounds b) {
        return !inside(rows[index], b) || columns != null && (columns[index] < b.minX() || columns[index] > b.maxX());
    }
    private static boolean inside(int z, MapExportBounds b) { return z >= b.minZ() && z <= b.maxZ(); }
    public int labelX() { return labelX; }
    public int labelY() { return labelY; }

    @Override public void close() {
        tiles.values().forEach(Ground::cancel);
        tiles.clear();
        if (texture != null) texture.close();
        texture = null;
        size = 0;
        pixels = rows = columns = null;
        lastView = null;
        lastPlane = null;
    }
}
