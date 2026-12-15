package cn.net.rms.confluxmap.server;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

final class ConfluxMapCompanionLifecycleTest {
    @Test
    void chunkLoadStatesCollectBeforeRuntimeActivation() throws IOException {
        // Working-tree checkouts may use CRLF; the scanned markers assume LF.
        final String source = readSource(
            findProjectRoot().resolve(
                "src/main/java/cn/net/rms/confluxmap/server/ConfluxMapCompanion.java"
            )
        );
        final String starting = between(source, "private void onServerStarting(", "private void onServerStarted(");
        final String activation = between(source, "private void activateIfNeeded(", "\n    }\n}");

        assertTrue(
            starting.contains("chunkLoadStates = !server.isDedicated() || config.enabled"),
            "the integrated server and enabled companions need a tracker before spawn chunks load"
        );
        assertTrue(
            starting.contains("new ChunkLoadStateService(!server.isDedicated() || config.shareChunkLoadState)"),
            "local sampling starts immediately; dedicated sampling starts according to the sharing setting"
        );
        assertFalse(
            activation.contains("chunkLoadStates ="),
            "runtime activation must preserve chunk states collected during world startup"
        );
    }

    @Test
    void stoppingClearsLocalLoadStatesEvenWhenRuntimeIsInactive() throws IOException {
        final String source = readSource(
            findProjectRoot().resolve(
                "src/main/java/cn/net/rms/confluxmap/server/ConfluxMapCompanion.java"
            )
        );
        final String stopping = between(source, "private void onServerStopping(", "private void onServerStopped(");
        final int clear = stopping.indexOf("loadStates.clear();");
        final int earlyReturn = stopping.indexOf("if (!runtime.isActive())");
        assertTrue(clear >= 0 && earlyReturn > clear,
            "inactive local singleplayer must still clear chunk load-state subscriptions");
    }

    @Test
    void integratedServerPreservesTheClientPredictionBackend() throws IOException {
        final String source = readSource(findProjectRoot().resolve(
            "src/main/java/cn/net/rms/confluxmap/server/ConfluxMapCompanion.java"
        ));
        final String starting = between(source, "private void onServerStarting(", "private void onServerStarted(");
        assertTrue(starting.contains(
            "if (server.isDedicated()) {\n            GpuBackend.configure(config.predictionBackend);\n        }"
        ), "only dedicated servers may apply the companion backend to the shared native engine");
    }

    @Test
    void nativeLibraryIsLoadedFromTheGameDirectoryNotTheWorldSave() throws IOException {
        final String source = readSource(
            findProjectRoot().resolve(
                "src/main/java/cn/net/rms/confluxmap/server/ConfluxMapCompanion.java"
            )
        );
        final String activation = between(source, "private void activateIfNeeded(", "\n    }\n}");

        assertTrue(
            activation.contains("NativeLib.init(FabricLoader.getInstance().getGameDir()"),
            "the native library must be extracted under the game directory"
        );
        assertFalse(
            activation.contains("NativeLib.init(server.getSavePath("),
            "a loaded native library is locked on Windows; extracting it into the world save"
                + " breaks backup tools that restore the save by copying it back"
        );
        assertTrue(
            activation.contains("NativeLib.removeLegacyNativesUnder(server.getSavePath("),
            "world saves from older versions must have their legacy natives tree cleaned up"
        );
    }

    /** Working-tree checkouts may use CRLF; the scanned markers assume LF. */
    private static String readSource(final Path path) throws IOException {
        return Files.readString(path).replace("\r\n", "\n");
    }

    private static String between(final String source, final String start, final String end) {
        final int startIndex = source.indexOf(start);
        final int endIndex = source.indexOf(end, startIndex);
        assertTrue(startIndex >= 0 && endIndex > startIndex, "companion lifecycle method must be present");
        return source.substring(startIndex, endIndex);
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
