package cn.net.rms.confluxmap;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

final class WorkflowCacheKeyTest {
    @Test
    void saveConditionRequiresCurrentHashPrefixNotJustAnyRestoredFallbackKey() throws IOException {
        for (final String workflow : new String[] {"check.yml", "release.yml"}) {
            final String source = read(".github/workflows/" + workflow);
            assertTrue(source.contains("!startsWith(steps.gradle-cache.outputs.cache-matched-key, format('{0}-gradle-unified-v2-{1}', runner.os, needs.Get-Versions.outputs.gradle-hash))"),
                workflow + " must distinguish current-hash cache from old restore-key fallback");
            assertTrue(source.contains("gradle-hash: ${{ steps.cache-hash.outputs.hash }}"),
                workflow + " must compute the shared cache hash once");
            assertFalse(source.contains("steps.gradle-cache.outputs.cache-matched-key == ''\n        uses: actions/cache/save"),
                workflow + " must still save when only an old fallback key matched");
        }
    }

    private static String read(final String relative) throws IOException {
        Path current = Path.of("").toAbsolutePath().normalize();
        while (current != null) {
            if (Files.isRegularFile(current.resolve("common.gradle"))) {
                return Files.readString(current.resolve(relative));
            }
            current = current.getParent();
        }
        throw new IllegalStateException("Could not locate project root");
    }
}
