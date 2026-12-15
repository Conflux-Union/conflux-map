package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

final class MapDimensionConfigUiTest {
    @Test
    void mapDimensionKeyIsConfiguredInSettingsAndNotRegisteredGlobally() throws IOException {
        final String keybinds = read("src/main/java/cn/net/rms/confluxmap/mc/input/Keybinds.java");
        assertFalse(keybinds.contains("registerMapDimensionBinding"));
        assertFalse(keybinds.contains("BINDING_OWNERS"));
        assertFalse(keybinds.contains("mapDimensionExplicitUnbound"));
        assertFalse(keybinds.contains("vanillaBindings.put(KeybindAction.MAP_DIMENSION"));

        final String rows = read("src/main/java/cn/net/rms/confluxmap/mc/ui/screen/ConfigRows.java");
        assertTrue(rows.contains("confluxmap.config.map.dimension_key"));
        assertTrue(rows.contains("confluxmap.config.map.dimension_key_reset"));

        final String screen = read("src/main/java/cn/net/rms/confluxmap/mc/ui/screen/ConfigScreen.java");
        assertTrue(screen.contains("captureMapDimensionKey"));
        assertTrue(screen.contains("mapDimensionKeyAfterCapture"));

        final String mixins = read("src/main/resources/confluxmap.mixins.json");
        assertFalse(mixins.contains("KeyBindingMixin"));
        assertFalse(Files.exists(projectRoot().resolve(
            "src/main/java/cn/net/rms/confluxmap/mixin/KeyBindingMixin.java"
        )));
    }

    private static String read(final String relative) throws IOException {
        return Files.readString(projectRoot().resolve(relative));
    }

    private static Path projectRoot() {
        Path current = Path.of("").toAbsolutePath().normalize();
        while (current != null) {
            if (Files.isRegularFile(current.resolve("common.gradle"))
                && Files.isDirectory(current.resolve("src/main/java"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("Could not locate the Conflux Map project root");
    }
}
