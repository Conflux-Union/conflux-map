package cn.net.rms.confluxmap.core.export;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class ReliefPngTest {
    @Test void cancellationLeavesNoPartialFiles(@TempDir Path dir) throws Exception {
        var image = new BufferedImage(3, 2, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(2, 0, 0xffaa3366);
        var checks = new AtomicInteger();
        assertThrows(CancellationException.class, () -> ReliefPng.save(dir, image, "0", () -> checks.incrementAndGet() > 1));
        try (var paths = Files.list(dir)) { assertEquals(0, paths.count()); }
        var path = ReliefPng.save(dir, image, "0", () -> false);
        var saved = ImageIO.read(path.toFile());
        assertEquals(0xffaa3366, saved.getRGB(2, 0));
        assertEquals(0, saved.getRGB(1, 0));
    }

    @Test void reductionPreservesAlphaAtTheSelectionEdge() {
        var image = new BufferedImage(3, 2, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(2, 0, 0xffaa3366);
        var reduced = ReliefPng.reduce(image, 2, () -> false);
        assertEquals(2, reduced.getWidth());
        assertEquals(0x80aa3366, reduced.getRGB(1, 0));
        assertThrows(IllegalArgumentException.class, () -> ReliefPng.reduce(image, 0, () -> false));
    }
}
