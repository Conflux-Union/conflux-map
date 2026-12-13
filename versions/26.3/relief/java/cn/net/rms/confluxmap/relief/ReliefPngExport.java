package cn.net.rms.confluxmap.relief;

import cn.net.rms.confluxmap.core.export.MapExportBounds;
import cn.net.rms.confluxmap.relief.bake.*;
import cn.net.rms.confluxmap.relief.data.TileStore;
import cn.net.rms.confluxmap.relief.render.MapLevel;
import cn.net.rms.confluxmap.relief.render.MapViewport;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import javax.imageio.ImageIO;

/**
 * Terrain-only export using Diorama's turned tile baker and hit grid (Dara Adedeji,
 * https://github.com/SunkenInTime/diorama, MIT). No GUI framebuffer or entity layer.
 */
final class ReliefPngExport {
    private static final int UNIT = Projection.PIXELS_PER_UNIT;
    private static final int EDGE = Projection.TILE_PIXELS;
    // Two ARGB buffers can coexist when turning a selection. Bound their combined size.
    private static final long MAX_PIXELS = 16L * 1024 * 1024;
    private static boolean busy;
    private static Component status;
    private static long until;
    private static java.lang.ref.WeakReference<MapLevel> target = new java.lang.ref.WeakReference<>(null);

    private ReliefPngExport() {}

    static void drawStatus(GuiGraphicsExtractor gui, MapLevel map, int width, int height) {
        if (target.get() != map || status == null || (!busy && System.nanoTime() >= until)) return;
        var font = Minecraft.getInstance().font;
        var lines = font.split(status, Math.max(1, width - 16));
        int y = height - 32 - (lines.size() - 1) * font.lineHeight;
        for (var line : lines) {
            int x = (width - font.width(line)) / 2;
            gui.fill(x - 3, y - 2, width - x + 3, y + font.lineHeight, 0xB0101118);
            gui.text(font, line, x, y, 0xFFFFFFFF, true);
            y += font.lineHeight;
        }
    }

    static void start(MapLevel map, MapViewport.View view, MapExportBounds world) {
        if (busy) return;
        target = new java.lang.ref.WeakReference<>(map);
        Facing facing = Projection.facing();
        var bounds = facing.bounds(world);
        int top = (int)Math.floor(Projection.v(map.maxY(), bounds.minZ()) * UNIT);
        int bottom = (int)Math.ceil(Projection.v(map.minY(), bounds.maxZ() + 1.0) * UNIT);
        long width = bounds.blockWidth() * UNIT, height = (long)bottom - top;
        if (width > MAX_PIXELS || height <= 0 || height > MAX_PIXELS || width * height > MAX_PIXELS
                || rotatedPixels(width, height, view.turn()) > MAX_PIXELS) {
            finish("limit");
            return;
        }
        var looks = BlockLooks.get();
        if (looks == null) {
            finish("empty");
            return;
        }
        // Capture the view, including which disk store to read, before leaving the render thread.
        var source = new TurnedSource(map.world(), facing);
        var saved = view.layer() == TileKey.SURFACE ? map.savedMap() : null;
        var pending = map.pendingSurfaceTiles();
        boolean fog = map.fogOfWar();
        var dir = FabricLoader.getInstance().getGameDir().resolve("confluxmap/exports");
        busy = true;
        status = Component.translatable("confluxmap.map.relief.export_busy");
        CompletableFuture.supplyAsync(() -> {
            var image = render(bounds, top, bottom, view.layer(), source, looks, fog, saved, pending);
            if (image == null) return null;
            var output = turn(image, view.turn());
            try {
                Files.createDirectories(dir);
                return write(dir, output, facing);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }).whenCompleteAsync((path, failure) -> {
            if (failure != null) {
                Diorama.LOGGER.error("Conflux terrain PNG export failed for {}", world, failure);
                finish("failed");
            } else if (path == null) {
                finish("empty");
            } else {
                Diorama.LOGGER.info("Exported 2.5D terrain to {}", path);
                finish("done", "confluxmap/exports/" + path.getFileName());
            }
        }, Minecraft.getInstance());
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

    private static void finish(String key, Object... args) {
        busy = false;
        status = Component.translatable("confluxmap.map.relief.export_" + key, args);
        until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(8);
    }

    private static BufferedImage render(MapExportBounds bounds, int top, int bottom, int layer,
                                        ChunkSource source, BlockLooks looks, boolean fog, TileStore store, Set<TileKey> pending) {
        int left = bounds.minX() * UNIT, right = (bounds.maxX() + 1) * UNIT;
        int width = right - left;
        var image = new BufferedImage(width, bottom - top, BufferedImage.TYPE_INT_ARGB);
        int[] pixels = ((DataBufferInt)image.getRaster().getDataBuffer()).getData();
        int first = bottom, last = top;
        for (int v = Math.floorDiv(top, EDGE); v <= Math.floorDiv(bottom - 1, EDGE); v++) {
            for (int u = Math.floorDiv(left, EDGE); u <= Math.floorDiv(right - 1, EDGE); u++) {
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
                for (int y = Math.max(top, v * EDGE); y < Math.min(bottom, (v+1) * EDGE); y++) {
                    int row = y - v * EDGE;
                    for (int x = Math.max(left, u * EDGE); x < Math.min(right, (u+1) * EDGE); x++) {
                        int col = x - u * EDGE;
                        int z = TileSpots.z(key, spots, col / UNIT, row);
                        if (z < bounds.minZ() || z > bounds.maxZ()) continue;
                        int abgr = colors[row * EDGE + col];
                        if ((abgr >>> 24) == 0) continue;
                        pixels[(y - top) * width + x - left] =
                            (abgr & 0xff00ff00) | (abgr & 255) << 16 | (abgr >>> 16 & 255);
                        first = Math.min(first, y);
                        last = Math.max(last, y);
                    }
                }
            }
        }
        return first > last ? null : image.getSubimage(0, first - top, width, last - first + 1);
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
