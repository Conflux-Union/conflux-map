package cn.net.rms.confluxmap.core.export;

import cn.net.rms.confluxmap.core.util.Argb;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import javax.imageio.ImageIO;

/** Image reduction and atomic file output for the 2.5D export form. */
public final class ReliefPng {
    private ReliefPng() {}

    /** Average premultiplied samples so empty margins cannot bleed black into terrain. */
    public static BufferedImage reduce(BufferedImage source, int factor, BooleanSupplier cancelled) {
        if (factor == 1) return source;
        if (factor < 1 || factor > MapExportResolution.SIXTEEN_BLOCKS.blocksPerPixel())
            throw new IllegalArgumentException("Invalid PNG reduction");
        int w = source.getWidth(), h = source.getHeight();
        var image = new BufferedImage(1+(w-1)/factor,1+(h-1)/factor,BufferedImage.TYPE_INT_ARGB);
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

    public static Path save(Path dir, BufferedImage output, String facing, BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) throw new CancellationException();
        try {
            Files.createDirectories(dir);
            return write(dir, output, facing, cancelled);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static Path write(Path dir, BufferedImage output, String facing, BooleanSupplier cancelled) throws IOException {
        var part = Files.createTempFile(dir, "relief-", ".part");
        try {
            if (!ImageIO.write(output, "png", part.toFile())) throw new IOException("PNG writer unavailable");
            if (cancelled.getAsBoolean()) throw new CancellationException();
            var stamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"));
            return Files.move(part, dir.resolve("relief-" + facing + "-" + stamp + ".png"));
        } finally {
            Files.deleteIfExists(part);
        }
    }
}
