package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

final class FullscreenMapLifecycleTest {
    @Test
    void childNavigationPreservesMapReleaseStateAndHandlesExternalReplacement() throws IOException {
        final String map = source("src/main/java/cn/net/rms/confluxmap/mc/ui/screen/FullscreenMapScreen.java");
        assertTrue(map.contains("protected void init() {\n        mapViewReleased = false;"));

        final String photos = source("src/main/java/cn/net/rms/confluxmap/mc/ui/screen/WaypointMapPhotoOverlay.java");
        assertTrue(photos.contains("screen.openChildScreen(new WaypointImagesScreen("));

        final String export = source("src/main/java/cn/net/rms/confluxmap/mc/ui/screen/MapExportSelectionController.java");
        assertTrue(export.contains("screen.openChildScreen(form);"));

        final String gallery = source("src/main/java/cn/net/rms/confluxmap/mc/ui/screen/WaypointImagesScreen.java");
        assertTrue(gallery.contains("map.releaseFromExternalClose();"));
        final String exportScreen = source("src/main/java/cn/net/rms/confluxmap/mc/ui/screen/MapExportScreen.java");
        assertTrue(exportScreen.contains("parent.releaseFromExternalClose();"));
        final String viewer = source("src/main/java/cn/net/rms/confluxmap/mc/ui/screen/MapScreenshotOverlay.java");
        assertTrue(viewer.contains("map.openChildScreen(new Viewer(map, marker.shots()))"));
        assertTrue(viewer.contains("parent.releaseFromExternalClose();"));

        assertTrue(map.contains("MapChildLifecycle.mapShown(this);"));
        assertTrue(map.contains("MapChildLifecycle.prepareChild(this, child);"));
        assertTrue(map.contains("MapChildLifecycle.mapClosed(this);"));
        final String lifecycle = source(
            "src/main/java/cn/net/rms/confluxmap/mc/ui/screen/MapChildLifecycle.java"
        );
        assertTrue(lifecycle.contains("MinecraftAccess.setScreenObserver"));
        assertTrue(lifecycle.contains("releaseFromExternalClose()"));
        final String access = source(
            "src/main/java/cn/net/rms/confluxmap/compat/MinecraftAccess.java"
        );
        assertTrue(access.contains("screenObserver.accept(screen)"));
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

    private static String source(final String relativePath) throws IOException {
        return Files.readString(projectRoot().resolve(relativePath)).replace("\r\n", "\n");
    }
}
