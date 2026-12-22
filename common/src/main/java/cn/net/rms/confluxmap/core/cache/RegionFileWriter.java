package cn.net.rms.confluxmap.core.cache;

import java.io.BufferedOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.logging.log4j.Logger;

/**
 * Atomic region-file writer shared by the live session flush and the terrain
 * import: tmp file, encode, fsync, atomic move with a non-atomic fallback.
 * The tmp name is unique per write, so two writers targeting the same file
 * can never truncate each other's tmp or lose the move race.
 */
public final class RegionFileWriter {
    private static final AtomicLong WRITE_SEQ = new AtomicLong();

    private RegionFileWriter() {
    }

    private static final Object[] FILE_LOCKS = new Object[64];

    static {
        for (int i = 0; i < FILE_LOCKS.length; i++) {
            FILE_LOCKS[i] = new Object();
        }
    }

    /** Striped per-file lock serializing read-modify-write merges with other region writers. */
    public static Object lockFor(final Path file) {
        final Path normalized = file.isAbsolute() ? file.normalize() : file.toAbsolutePath().normalize();
        return FILE_LOCKS[normalized.hashCode() & (FILE_LOCKS.length - 1)];
    }

    /** Returns true when the region file was written; failures are logged, not thrown. */
    public static boolean writeAtomic(
        final Path file,
        final RegionFileCodec.RegionData data,
        final int layerOrdinal,
        final Logger logger
    ) {
        try {
            writeAtomicOrThrow(file, data, layerOrdinal);
            return true;
        } catch (final IOException e) {
            logger.warn("cache: failed to write region file {} ({})", file, e.toString());
            return false;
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
            final Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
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
