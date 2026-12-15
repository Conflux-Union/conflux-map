package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.relief.Projection;
import cn.net.rms.confluxmap.relief.bake.TileKey;
import cn.net.rms.confluxmap.relief.data.TileStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class MapCacheBackupTileStoreTest {
    private static final String SKY = "minecraft_overworld";

    @Test void restoredCaveIsReplacedOnceAndReadableByTileStore(@TempDir Path temp) throws Exception {
        String path = "cave-west/-32/-4_3.omt";
        String entry = SKY + "/relief/" + path;
        Path root = temp.resolve("cache");
        Files.createDirectories(root.resolve(entry).getParent());
        Files.write(root.resolve(entry), new byte[]{1});
        var backup = new MapCacheBackup(root);
        var disk = backup.scan(SKY, null, new ConfluxConfig(), () -> false);
        var pixels = new int[Projection.TILE_PIXELS * Projection.TILE_PIXELS];
        pixels[0] = 0xff117788;
        pixels[pixels.length - 1] = 0xff88aa66;
        var data = TileStore.caveBytes(pixels);
        var catalog = disk.withCaves(SKY, Map.of(path, data));
        assertEquals(disk.total() - 1 + data.length, catalog.total());
        assertThrows(IOException.class, () -> disk.withCaves(SKY, Map.of("../outside.omt", data)));
        var caves = new MapCacheBackup.Selection(Set.of(SKY), true, true, true, false, true, false, false);
        assertEquals(data.length, catalog.selected(caves));
        var result = backup.write(temp.resolve("out"), catalog, caves, () -> false, (n,t) -> {});
        try (var zip = new ZipFile(result.path().toFile())) {
            assertEquals(2, zip.size());
            Files.write(root.resolve(entry), zip.getInputStream(zip.getEntry(entry)).readAllBytes());
        }
        var store = new TileStore(root.resolve(SKY + "/relief/cave-west"));
        try {
            assertArrayEquals(pixels, store.read(new TileKey(-32, -4, 3)));
        } finally {
            store.close();
        }
    }
}
