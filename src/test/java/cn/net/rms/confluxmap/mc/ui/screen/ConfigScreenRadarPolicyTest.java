package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class ConfigScreenRadarPolicyTest {
    @Test
    void allowedPolicyKeepsControlsInteractiveWithoutANotice() {
        final RadarSettingsAccess access = RadarSettingsAccess.from(true);

        assertEquals(RadarSettingsAccess.ALLOWED, access);
        assertTrue(access.controlsActive());
        assertNull(access.noticeKey());
        assertNull(access.tooltipKey());
    }

    @Test
    void forbiddenPolicyDisablesControlsAndExplainsWhy() {
        final RadarSettingsAccess access = RadarSettingsAccess.from(false);

        assertEquals(RadarSettingsAccess.FORBIDDEN_BY_SERVER, access);
        assertFalse(access.controlsActive());
        assertEquals("confluxmap.screen.config.radar.disabled_by_server", access.noticeKey());
        assertEquals("confluxmap.screen.config.radar.disabled_by_server", access.tooltipKey());
    }

    @Test
    void radarSettingsDoNotExposeRetiredIconAndMergeToggles() throws IOException {
        final String screen = Files.readString(findProjectRoot().resolve(
            "src/main/java/cn/net/rms/confluxmap/mc/ui/screen/ConfigRows.java"
        ));

        assertFalse(screen.contains("confluxmap.config.radar.icons_enabled"));
        assertFalse(screen.contains("confluxmap.config.radar.merge_enabled"));
    }

    @Test
    void radarSettingsExposeTheDefaultDisplayModeSelector() throws IOException {
        final String screen = Files.readString(findProjectRoot().resolve(
            "src/main/java/cn/net/rms/confluxmap/mc/ui/screen/ConfigRows.java"
        ));

        assertTrue(screen.contains("confluxmap.config.radar.display_mode"));
        assertTrue(screen.contains("ConfluxConfig.RadarDisplayMode.values()"));
        assertTrue(screen.contains("() -> source().radarDisplayMode"));
        assertTrue(screen.contains("v -> config.radarDisplayMode = v"));
    }

    private static Path findProjectRoot() {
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
