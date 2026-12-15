package cn.net.rms.confluxmap.core.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.WorldIdentity;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class MapSnapshotsTimestampTest {
    private static final WorldIdentity WORLD = new WorldIdentity("local", "timestamp-world");

    @Test
    void onlyCanonicalPositiveLongNamesAreListed(@TempDir final Path tempDir) throws IOException {
        final MapSnapshots snapshots = new MapSnapshots(tempDir, WORLD);
        Files.createDirectories(snapshots.at(1));
        Files.createDirectories(snapshots.at(Long.MAX_VALUE));
        Files.createDirectories(snapshots.at(0));
        Files.createDirectories(snapshots.at(-1));
        Files.createDirectories(snapshots.at(Long.MAX_VALUE).resolveSibling("01"));
        Files.createDirectories(snapshots.at(Long.MAX_VALUE).resolveSibling("9223372036854775808"));

        assertEquals(List.of(1L, Long.MAX_VALUE), snapshots.list());
    }

    @Test
    void exhaustedTimestampSpaceFailsAndCleansStaging(@TempDir final Path tempDir) throws IOException {
        final MapSnapshots snapshots = new MapSnapshots(tempDir, WORLD);
        Files.createDirectories(snapshots.at(Long.MAX_VALUE));

        assertThrows(IOException.class, () -> snapshots.save(1L));

        final Path snapshotRoot = snapshots.at(1).getParent();
        try (Stream<Path> entries = Files.list(snapshotRoot)) {
            assertFalse(entries.map(path -> path.getFileName().toString())
                .anyMatch(name -> name.startsWith(".saving-")));
        }
    }

    @Test
    void maximumTimestampCanBeUsedOnceThenSpaceIsExhausted(@TempDir final Path tempDir)
        throws IOException {
        final MapSnapshots snapshots = new MapSnapshots(tempDir.resolve("fresh"), WORLD);

        assertEquals(Long.MAX_VALUE, snapshots.save(Long.MAX_VALUE));
        assertTrue(Files.isDirectory(snapshots.at(Long.MAX_VALUE)));
        assertThrows(IOException.class, () -> snapshots.save(Long.MAX_VALUE));
    }
}
