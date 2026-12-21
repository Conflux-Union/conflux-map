package cn.net.rms.confluxmap.core.cache;

import java.io.BufferedOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.logging.log4j.Logger;

/**
 * Atomic region-file writer shared by the live session flush and the terrain import:
 * first-upgrade {@code .v7.bak} safety backup (with free-space check), tmp file,
 * encode, fsync, atomic move with a non-atomic fallback. The tmp name is unique per write,
 * so two writers targeting the same file can never truncate each other's tmp or lose the move race.
 */
public final class RegionFileWriter {
    private static final AtomicLong WRITE_SEQ = new AtomicLong();
    /** Minimum extra free-space headroom required before creating a first-overwrite {@code .v7.bak} backup. */
    static final long BACKUP_MIN_HEADROOM_BYTES = 64L * 1024L;

    /** Query usable space for the target directory; injectable in tests to simulate full disks. */
    @FunctionalInterface
    interface UsableSpaceProbe {
        long usableSpaceBytes(Path directory) throws IOException;
    }

    private static final UsableSpaceProbe DEFAULT_SPACE_PROBE =
        dir -> Files.getFileStore(dir).getUsableSpace();

    private RegionFileWriter() {
    }

    private static final Object[] FILE_LOCKS = new Object[64];

    static {
        for (int i = 0; i < FILE_LOCKS.length; i++) {
            FILE_LOCKS[i] = new Object();
        }
    }

    /** Striped per-file lock serializing read-modify-write merges, lazy Frame 2 loads, and evictions. */
    public static Object lockFor(final Path file) {
        final Path normalized = file.isAbsolute() ? file.normalize() : file.toAbsolutePath().normalize();
        return FILE_LOCKS[normalized.hashCode() & (FILE_LOCKS.length - 1)];
    }

    /** Sibling path for the one-time legacy backup written before a v3–v7 file is first upgraded to v8. */
    public static Path legacyBackupPath(final Path file) {
        return file.resolveSibling(file.getFileName() + ".v7.bak");
    }

    /** Returns true when the region file was written; failures are logged, not thrown. */
    public static boolean writeAtomic(
        final Path file,
        final RegionFileCodec.RegionData data,
        final int layerOrdinal,
        final Logger logger
    ) {
        return writeAtomic(file, data, layerOrdinal, logger, DEFAULT_SPACE_PROBE);
    }

    static boolean writeAtomic(
        final Path file,
        final RegionFileCodec.RegionData data,
        final int layerOrdinal,
        final Logger logger,
        final UsableSpaceProbe spaceProbe
    ) {
        return writeAtomicWithFailure(file, data, layerOrdinal, logger, spaceProbe) == null;
    }

    /**
     * Same as {@link #writeAtomic} but returns the failure instead of only logging it, so flush
     * callers can report which region/path could not be persisted.
     */
    static IOException writeAtomicWithFailure(
        final Path file,
        final RegionFileCodec.RegionData data,
        final int layerOrdinal,
        final Logger logger
    ) {
        return writeAtomicWithFailure(file, data, layerOrdinal, logger, DEFAULT_SPACE_PROBE);
    }

    static IOException writeAtomicWithFailure(
        final Path file,
        final RegionFileCodec.RegionData data,
        final int layerOrdinal,
        final Logger logger,
        final UsableSpaceProbe spaceProbe
    ) {
        synchronized (lockFor(file)) {
            try {
                writeAtomicLocked(file, data, layerOrdinal, logger, spaceProbe);
                return null;
            } catch (final IOException e) {
                logger.warn("cache: failed to write region file {} ({})", file, e.toString());
                return e;
            }
        }
    }

    /**
     * Encodes {@code data}, flushes it to a unique tmp file, forces it to disk and atomically
     * replaces {@code file}, removing the tmp file on every exit path. Throws instead of logging
     * so callers can report a failed migration.
     */
    public static void writeAtomicOrThrow(
        final Path file,
        final RegionFileCodec.RegionData data,
        final int layerOrdinal
    ) throws IOException {
        synchronized (lockFor(file)) {
            writeAtomicLocked(file, data, layerOrdinal, null, DEFAULT_SPACE_PROBE);
        }
    }

    private static void writeAtomicLocked(
        final Path file,
        final RegionFileCodec.RegionData data,
        final int layerOrdinal,
        final Logger logger,
        final UsableSpaceProbe spaceProbe
    ) throws IOException {
        final Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        if (!ensureLegacyBackupIfNeeded(file, parent, logger, spaceProbe)) {
            throw new IOException("could not create legacy backup before v8 upgrade of " + file);
        }
        final Path tmp = tempFileFor(file);
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp.toFile());
                 BufferedOutputStream bos = new BufferedOutputStream(fos, 16 * 1024)) {
                RegionFileCodec.encode(bos, layerOrdinal, data);
                bos.flush();
                fos.getChannel().force(true);
            }
            move(tmp, file);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * Section 2.4 compatibility guard: before first overwriting a valid pre-v8 (v3–v7) region file
     * with v8, creates a sibling {@code .v7.bak} copy after checking usable disk space. If free
     * space is insufficient or backup creation fails, aborts the upgrade write so the original
     * legacy file remains untouched.
     */
    private static boolean ensureLegacyBackupIfNeeded(
        final Path file,
        final Path parent,
        final Logger logger,
        final UsableSpaceProbe spaceProbe
    ) throws IOException {
        if (!Files.isRegularFile(file)) {
            return true;
        }
        final Path backup = legacyBackupPath(file);
        if (Files.exists(backup)) {
            return true;
        }
        final int existingSchema;
        try (InputStream in = Files.newInputStream(file)) {
            existingSchema = RegionFileCodec.peekSchemaVersion(in);
        }
        if (existingSchema < 0 || existingSchema >= RegionFileCodec.SCHEMA_VERSION) {
            return true;
        }
        final long existingBytes = Files.size(file);
        final long requiredSpace = existingBytes + BACKUP_MIN_HEADROOM_BYTES;
        final long usableSpace = spaceProbe.usableSpaceBytes(
            parent != null ? parent : file.toAbsolutePath().getParent()
        );
        if (usableSpace < requiredSpace) {
            if (logger != null) {
                logger.warn(
                    "cache: insufficient disk space ({} B free, need {} B) to back up legacy v{} {} before v8 upgrade; aborting write",
                    usableSpace, requiredSpace, existingSchema, file
                );
            }
            return false;
        }
        final Path backupTmp = file.resolveSibling(file.getFileName()
            + ".v7.bak.tmp." + Thread.currentThread().getId() + "." + WRITE_SEQ.incrementAndGet());
        try {
            Files.copy(file, backupTmp, StandardCopyOption.REPLACE_EXISTING);
            try (FileChannel ch = FileChannel.open(backupTmp, StandardOpenOption.WRITE)) {
                ch.force(true);
            }
            move(backupTmp, backup);
            return true;
        } catch (final IOException e) {
            if (logger != null) {
                logger.warn(
                    "cache: failed to create legacy backup {} before v8 upgrade ({}); aborting write",
                    backup, e.toString()
                );
            }
            return false;
        } finally {
            Files.deleteIfExists(backupTmp);
        }
    }

    /**
     * Copies {@code source} into a unique tmp file next to {@code target} and atomically replaces
     * {@code target}, removing the tmp file on every exit path.
     */
    public static void copyAtomicOrThrow(final Path source, final Path target) throws IOException {
        synchronized (lockFor(target)) {
            final Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            final Path tmp = tempFileFor(target);
            try {
                Files.copy(source, tmp, StandardCopyOption.REPLACE_EXISTING);
                try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                    channel.force(true);
                }
                move(tmp, target);
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
    }

    private static Path tempFileFor(final Path file) {
        return file.resolveSibling(file.getFileName()
            + ".tmp." + Thread.currentThread().getId() + "." + WRITE_SEQ.incrementAndGet());
    }

    private static void move(final Path tmp, final Path file) throws IOException {
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (final AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
