package cn.net.rms.confluxmap.relief;

import cn.net.rms.confluxmap.core.export.MapExportBounds;
import cn.net.rms.confluxmap.relief.bake.*;
import cn.net.rms.confluxmap.relief.data.TileStore;
import cn.net.rms.confluxmap.relief.render.MapLevel;
import cn.net.rms.confluxmap.relief.render.MapViewport;
import net.fabricmc.loader.api.FabricLoader;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.concurrent.CancellationException;
import javax.imageio.ImageIO;

/**
 * Terrain-only export using Diorama's turned tile baker and hit grid (Dara Adedeji,
 * https://github.com/SunkenInTime/diorama, MIT). No GUI framebuffer or entity layer.
 */
public final class ReliefPngExport {
    private static final int UNIT = Projection.PIXELS_PER_UNIT;
    private static final int EDGE = Projection.TILE_PIXELS;
    // Two ARGB buffers can coexist when turning a selection. Bound their combined size.
    private static final long MAX_PIXELS = 16L * 1024 * 1024;
    private final MapLevel map;
    private final MapViewport.View view;
    private final Facing facing = Projection.facing();
    private final ChunkSource source;
    private final TileStore saved;
    private final Set<TileKey> pending;
    private final boolean fog;
    private final BlockLooks looks = BlockLooks.get();

    // Leaving the fullscreen map resets its facing. Capture the matching store and transform first.
    ReliefPngExport(MapLevel map, MapViewport.View view) {
        this.map = map;
        this.view = view;
        source = new TurnedSource(map.world(), facing);
        saved = cave() ? null : map.savedMap();
        pending = map.pendingSurfaceTiles();
        fog = map.fogOfWar();
    }

    public boolean active() { return map == ReliefSession.map(); }
    public boolean cave() { return view.layer() != TileKey.SURFACE; }
    public int angle() {
        return Math.floorMod(90 * facing.turns - Math.round((float)Math.toDegrees(view.turn())), 360);
    }

    private int top(MapExportBounds b) { return (int)Math.floor(Projection.v(map.maxY(), b.minZ()) * UNIT); }
    private int bottom(MapExportBounds b) { return (int)Math.ceil(Projection.v(map.minY(), b.maxZ()+1.0) * UNIT); }

    public boolean fits(MapExportBounds world, int density) {
        if (density != 1 && density != 2 && density != UNIT) return false;
        var b = facing.bounds(world);
        long width = b.blockWidth() * density;
        long height = Math.ceilDiv((long)bottom(b) - top(b), UNIT / density);
        return width <= MAX_PIXELS && height > 0 && height <= MAX_PIXELS && width * height <= MAX_PIXELS
            && rotatedPixels(width, height, view.turn()) <= MAX_PIXELS;
    }

    public BufferedImage render(MapExportBounds world, int density, IntConsumer progress, BooleanSupplier cancelled) {
        if (!fits(world, density)) throw new IllegalArgumentException("Invalid PNG size or resolution");
        if (looks == null) return null;
        var bounds = facing.bounds(world);
        var image = render(bounds, top(bounds), bottom(bounds), view.layer(), source, looks, fog,
            saved, pending, UNIT / density, progress, cancelled);
        return image == null ? null : turn(image, view.turn());
    }

    public Path save(BufferedImage output) {
        var dir = FabricLoader.getInstance().getGameDir().resolve("confluxmap/exports");
        try {
            Files.createDirectories(dir);
            return write(dir, output, facing);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static Path write(Path dir, BufferedImage output, Facing facing) throws IOException {
        var part = Files.createTempFile(dir, "relief-", ".part");
        try {
            if (!ImageIO.write(output, "png", part.toFile())) throw new IOException("PNG writer unavailable");
            var stamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"));
            return Files.move(part, dir.resolve("relief-" + facing.id() + "-" + stamp + ".png"));
        } finally {
            Files.deleteIfExists(part);
        }
    }

    private static BufferedImage render(MapExportBounds bounds, int top, int bottom, int layer,
                                        ChunkSource source, BlockLooks looks, boolean fog, TileStore store, Set<TileKey> pending,
                                        int step, IntConsumer progress, BooleanSupplier cancelled) {
        int left = bounds.minX() * UNIT, right = (bounds.maxX() + 1) * UNIT;
        int width = (right - left) / step;
        int total = (Math.floorDiv(bottom - 1, EDGE) - Math.floorDiv(top, EDGE) + 1)
            * (Math.floorDiv(right - 1, EDGE) - Math.floorDiv(left, EDGE) + 1);
        int done = 0;
        var image = new BufferedImage(width, Math.ceilDiv(bottom - top, step), BufferedImage.TYPE_INT_ARGB);
        int[] pixels = ((DataBufferInt)image.getRaster().getDataBuffer()).getData();
        int first = bottom, last = top;
        for (int v = Math.floorDiv(top, EDGE); v <= Math.floorDiv(bottom - 1, EDGE); v++) {
            for (int u = Math.floorDiv(left, EDGE); u <= Math.floorDiv(right - 1, EDGE); u++) {
                if (cancelled.getAsBoolean()) throw new CancellationException();
                progress.accept((int)(100L * done++ / total));
                TileKey key = new TileKey(layer, u, v);
                var saved = store == null ? null : store.readSaved(key);
                int[] spots = saved == null ? null : saved.spots();
                int[] colors = saved == null ? null : saved.pixels();
                if (spots == null || pending.contains(key)) {
                    ChunkSource chunks = key.isCave() ? source : new PinnedSource(source);
                    var tile = TileBaker.bake(key, chunks, looks, null, fog, colors,
                        saved == null ? null : saved.blockLight(), spots, null);
                    spots = TileSpots.pick(tile, chunks, looks, fog, spots);
                    colors = tile.mips()[0];
                }
                if (spots == null) continue;
                // Multiple heights project onto the same row. Only the visible block owns a pixel.
                int y0 = top + Math.ceilDiv(Math.max(0, v * EDGE - top), step) * step;
                for (int y = y0; y < Math.min(bottom, (v+1) * EDGE); y += step) {
                    int row = y - v * EDGE;
                    for (int x = Math.max(left, u * EDGE); x < Math.min(right, (u+1) * EDGE); x += step) {
                        int col = x - u * EDGE;
                        int z = TileSpots.z(key, spots, col / UNIT, row);
                        if (z < bounds.minZ() || z > bounds.maxZ()) continue;
                        int abgr = colors[row * EDGE + col];
                        if ((abgr >>> 24) == 0) continue;
                        pixels[(y - top) / step * width + (x - left) / step] =
                            (abgr & 0xff00ff00) | (abgr & 255) << 16 | (abgr >>> 16 & 255);
                        first = Math.min(first, y);
                        last = Math.max(last, y);
                    }
                }
            }
        }
        return first > last ? null : image.getSubimage(0, (first - top) / step, width, (last - first) / step + 1);
    }

    private static int span(long w, long h, float radians) {
        return (int)Math.ceil(w * Math.abs(Math.cos(radians)) + h * Math.abs(Math.sin(radians)));
    }

    private static long rotatedPixels(long w, long h, float radians) {
        return (long)span(w,h,radians) * span(h,w,radians);
    }

    private static BufferedImage turn(BufferedImage image, float radians) {
        if (radians == 0) return image;
        int w = image.getWidth(), h = image.getHeight();
        var out = new BufferedImage(span(w,h,radians), span(h,w,radians), BufferedImage.TYPE_INT_ARGB);
        var g = out.createGraphics();
        try {
            g.translate(out.getWidth() * .5, out.getHeight() * .5);
            g.rotate(radians);
            g.translate(-w * .5, -h * .5);
            g.drawImage(image, 0, 0, null);
        } finally {
            g.dispose();
        }
        return out;
    }
}
