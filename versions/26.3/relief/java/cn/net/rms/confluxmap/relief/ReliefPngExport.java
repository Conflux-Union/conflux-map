package cn.net.rms.confluxmap.relief;

import cn.net.rms.confluxmap.core.export.MapExportBounds;
import cn.net.rms.confluxmap.core.export.MapExportAnnotationRasterizer;
import cn.net.rms.confluxmap.core.export.MapExportRequest;
import cn.net.rms.confluxmap.core.export.MapExportResolution;
import cn.net.rms.confluxmap.core.util.Argb;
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
 * Terrain and optional drawing export using Diorama's turned tile baker and hit grid (Dara Adedeji,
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

    public record Size(int width, int height) {}

    /** Conservative before the empty rows above and below the actual terrain have been cropped. */
    public Size size(MapExportBounds world, MapExportResolution quality) {
        if (world.minX() < -30_000_000 || world.minZ() < -30_000_000
            || world.maxX() > 30_000_000 || world.maxZ() > 30_000_000)
            throw new IllegalArgumentException("Coordinates outside the world");
        var dimensions = projectedSize(facing.bounds(world),quality);
        if (dimensions == null) throw new IllegalArgumentException("PNG too large");
        return dimensions;
    }

    private Size projectedSize(MapExportBounds b, MapExportResolution quality) {
        int step = quality.blocksPerPixel(); // divisor of the native 4 px/block raster
        long width = Math.ceilDiv(b.blockWidth() * UNIT, step);
        long height = Math.ceilDiv((long)bottom(b) - top(b), step);
        if (height <= 0 || width * height > MAX_PIXELS || rotatedPixels(width,height,view.turn()) > MAX_PIXELS)
            return null;
        return new Size(span(width,height,view.turn()),span(height,width,view.turn()));
    }

    /** Keep a single source raster in the form. Large selections start at the finest safe scale. */
    public MapExportRequest sourceFor(MapExportRequest request) {
        size(request.bounds(), request.resolution());
        var b = facing.bounds(request.bounds());
        for (var quality : MapExportResolution.values()) {
            if (projectedSize(b,quality) != null) return request.withSelection(request.bounds(),quality);
        }
        throw new IllegalArgumentException("PNG too large");
    }

    /** Average premultiplied samples so empty margins cannot bleed black into terrain. */
    public static BufferedImage reduce(BufferedImage source, int factor, BooleanSupplier cancelled) {
        if (factor == 1) return source;
        if (factor < 1 || factor > MapExportResolution.SIXTEEN_BLOCKS.blocksPerPixel())
            throw new IllegalArgumentException("Invalid PNG reduction");
        int w = source.getWidth(), h = source.getHeight();
        var image = new BufferedImage(Math.ceilDiv(w,factor),Math.ceilDiv(h,factor),BufferedImage.TYPE_INT_ARGB);
        for (int y=0; y<h; y+=factor) {
            if (cancelled.getAsBoolean()) throw new CancellationException();
            int endY = Math.min(h,y+factor);
            for (int x=0; x<w; x+=factor) {
                int endX = Math.min(w,x+factor), a = 0, red = 0, green = 0, blue = 0;
                for (int sy=y; sy<endY; sy++) for (int sx=x; sx<endX; sx++) {
                    int color = source.getRGB(sx,sy), alpha = Argb.alpha(color);
                    a += alpha;
                    red += alpha*Argb.red(color);
                    green += alpha*Argb.green(color);
                    blue += alpha*Argb.blue(color);
                }
                int area = (endY-y)*(endX-x);
                if (a > 0) image.setRGB(x/factor,y/factor,
                    Argb.pack(Math.max(1,(a+area/2)/area),red/a,green/a,blue/a));
            }
        }
        return image;
    }

    public BufferedImage render(MapExportRequest request, IntConsumer progress, BooleanSupplier cancelled) {
        size(request.bounds(),request.resolution());
        if (looks == null) return null;
        var bounds = facing.bounds(request.bounds());
        var ink = request.annotations().isEmpty() ? null : new Drawings(request, facing);
        var image = render(bounds, top(bounds), bottom(bounds), view.layer(), source, looks, fog,
            saved, pending, request.resolution().blocksPerPixel(), ink, progress, cancelled);
        return image == null ? null : turn(image, view.turn());
    }

    public Path save(BufferedImage output, BooleanSupplier cancelled) {
        var dir = FabricLoader.getInstance().getGameDir().resolve("confluxmap/exports");
        try {
            Files.createDirectories(dir);
            return write(dir, output, facing, cancelled);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static Path write(Path dir, BufferedImage output, Facing facing, BooleanSupplier cancelled) throws IOException {
        var part = Files.createTempFile(dir, "relief-", ".part");
        try {
            if (!ImageIO.write(output, "png", part.toFile())) throw new IOException("PNG writer unavailable");
            if (cancelled.getAsBoolean()) throw new CancellationException();
            var stamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"));
            return Files.move(part, dir.resolve("relief-" + facing.id() + "-" + stamp + ".png"));
        } finally {
            Files.deleteIfExists(part);
        }
    }

    private static BufferedImage render(MapExportBounds bounds, int top, int bottom, int layer,
                                        ChunkSource source, BlockLooks looks, boolean fog, TileStore store, Set<TileKey> pending,
                                        int step, Drawings ink, IntConsumer progress, BooleanSupplier cancelled) {
        int left = bounds.minX() * UNIT, right = (bounds.maxX() + 1) * UNIT;
        int width = Math.ceilDiv(right - left, step);
        int total = (Math.floorDiv(bottom - 1, EDGE) - Math.floorDiv(top, EDGE) + 1)
            * (Math.floorDiv(right - 1, EDGE) - Math.floorDiv(left, EDGE) + 1);
        int done = 0;
        var image = new BufferedImage(width, Math.ceilDiv(bottom - top, step), BufferedImage.TYPE_INT_ARGB);
        int[] pixels = ((DataBufferInt)image.getRaster().getDataBuffer()).getData();
        int first = image.getHeight(), last = -1;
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
                // Accumulate native samples in selection-relative cells. Cells can straddle tile edges
                // and a 1/16 export can end in the middle of a cell, even for a single selected block.
                int endX = Math.min(right,(u+1)*EDGE), endY = Math.min(bottom,(v+1)*EDGE);
                if (ink != null) ink.clear();
                for (int y = Math.max(top,v*EDGE); y < endY;) {
                    int py = (y-top)/step, nextY = Math.min(endY,top+(py+1)*step);
                    for (int x = Math.max(left,u*EDGE); x < endX;) {
                        int px = (x-left)/step, nextX = Math.min(endX,left+(px+1)*step);
                        int a = 0, r = 0, g = 0, b = 0;
                        for (int sy=y; sy<nextY; sy++) {
                            int row = sy-v*EDGE;
                            for (int sx=x; sx<nextX; sx++) {
                                int col = sx-u*EDGE;
                                int z = TileSpots.z(key,spots,col/UNIT,row);
                                if (z < bounds.minZ() || z > bounds.maxZ()) continue;
                                int color = Argb.toAbgr(colors[row*EDGE+col]);
                                if (Argb.alpha(color)==0) continue;
                                if (ink != null) {
                                    int height = (short)spots[row*TileSpots.COLUMNS+col/UNIT];
                                    double depth = Math.clamp(Projection.zAt((sy+.5)/UNIT,height),z+.5/UNIT,z+1-.5/UNIT);
                                    color = Argb.over(ink.at((sx+.5)/UNIT,depth),color);
                                }
                                int alpha = Argb.alpha(color);
                                a += alpha;
                                r += alpha*Argb.red(color);
                                g += alpha*Argb.green(color);
                                b += alpha*Argb.blue(color);
                            }
                        }
                        if (a > 0) {
                            int cell = Math.min(step,right-left-px*step) * Math.min(step,bottom-top-py*step);
                            int index = py*width+px;
                            int old = pixels[index], weight = Argb.alpha(old)*cell;
                            a += weight;
                            pixels[index] = Argb.pack(Math.clamp((a+cell/2)/cell,1,255),
                                (r+weight*Argb.red(old))/a,(g+weight*Argb.green(old))/a,(b+weight*Argb.blue(old))/a);
                            first = Math.min(first,py);
                            last = Math.max(last,py);
                        }
                        x = nextX;
                    }
                    y = nextY;
                }
            }
        }
        return first > last ? null : image.getSubimage(0,first,width,last-first+1);
    }

    /** Each hit samples the drawing in world coordinates, before the free-angle turn. */
    private static final class Drawings {
        private final MapExportRequest request;
        private final Facing facing;
        private final int edge;
        private final double scale;
        private final java.util.Map<Long,int[]> tiles = new java.util.HashMap<>();
        private long key = Long.MIN_VALUE;
        private int[] current;

        Drawings(MapExportRequest request, Facing facing) {
            this.request = request;
            this.facing = facing;
            edge = EDGE/request.resolution().blocksPerPixel();
            scale = (double)edge/Projection.TILE_UNITS;
        }
        void clear() { tiles.clear(); key = Long.MIN_VALUE; }
        int at(double u, double z) {
            int x = (int)Math.floor(facing.worldX(u,z)*scale);
            int y = (int)Math.floor(facing.worldZ(u,z)*scale);
            int tx = Math.floorDiv(x,edge), ty = Math.floorDiv(y,edge);
            long tile = ((long)tx << 32) | (ty & 0xffffffffL);
            if (tile != key) {
                key = tile;
                if (!tiles.containsKey(tile)) {
                    int span = Projection.TILE_UNITS;
                    var bounds = new MapExportBounds(tx*span,ty*span,(tx+1)*span-1,(ty+1)*span-1);
                    tiles.put(tile,MapExportAnnotationRasterizer.worldTile(request.annotations(),bounds,1/scale,edge));
                }
                current = tiles.get(tile);
            }
            return current == null ? 0 : current[Math.floorMod(y,edge)*edge+Math.floorMod(x,edge)];
        }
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
