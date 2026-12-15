package cn.net.rms.confluxmap.core.cache;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.logging.log4j.Logger;

/**
 * Atomic region-file writer shared by the live session flush and the terrain
 * import: tmp file, encode, fsync, atomic move with a non-atomic fallback.
 * Writers encode and sync separate temporary files concurrently. Serialize just
 * the final rename because Windows can reject overlapping replacements of one target.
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
        return FILE_LOCKS[(file.toAbsolutePath().normalize().hashCode() & 0x7fffffff) % FILE_LOCKS.length];
    }

    /** Returns true when the region file was written; failures are logged, not thrown. */
    public static boolean writeAtomic(
        final Path file,
        final RegionFileCodec.RegionData data,
        final int layerOrdinal,
        final Logger logger
    ) {
        synchronized (lockFor(file)) {
            try {
                Files.createDirectories(file.getParent());
                final Path tmp = file.resolveSibling(file.getFileName()
                    + ".tmp." + Thread.currentThread().getId() + "." + WRITE_SEQ.incrementAndGet());
                try {
                    try (FileOutputStream fos = new FileOutputStream(tmp.toFile())) {
                        RegionFileCodec.encode(fos, layerOrdinal, data);
                        fos.flush();
                        fos.getChannel().force(true);
                    }
                    move(tmp, file);
                    return true;
                } finally {
                    Files.deleteIfExists(tmp);
                }
            } catch (final IOException e) {
                logger.warn("cache: failed to write region file {} ({})", file, e.toString());
                return false;
            }
        }
    }

    private static synchronized void move(final Path tmp, final Path file) throws IOException {
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (final AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
