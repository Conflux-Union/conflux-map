package cn.net.rms.confluxmap.core.cache;

import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.apache.logging.log4j.Logger;

/** Explicit, loss-averse merge of one client map cache into another world namespace. */
public final class MapCacheMigration {
    private static final Pattern REGION_FILE = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.cfr");

    public enum Status {
        APPLIED,
        SOURCE_NOT_FOUND,
        SOURCE_IS_TARGET,
        FAILED
    }

    public record Result(
        Status status,
        int copiedRegions,
        int mergedRegions,
        int migratedChunks
    ) {
    }

    private MapCacheMigration() {
    }

    /**
     * Merges persistent region files from {@code source} into {@code target} without removing the
     * source namespace. Existing real data in the target wins; source data fills unknown or
     * predicted chunks only. Every target write is atomic, so an interrupted file cannot leave a
     * half-written region behind.
     */
    public static Result merge(
        final Path root,
        final WorldIdentity source,
        final WorldIdentity target,
        final Logger logger
    ) {
        final Path sourceRoot = namespace(root, source);
        final Path targetRoot = namespace(root, target);
        if (source.equals(target) || sourceRoot.equals(targetRoot)) {
            return result(Status.SOURCE_IS_TARGET);
        }
        if (!Files.isDirectory(sourceRoot)) {
            return result(Status.SOURCE_NOT_FOUND);
        }

        int copiedRegions = 0;
        int mergedRegions = 0;
        int migratedChunks = 0;
        try (Stream<Path> files = Files.walk(sourceRoot)) {
            for (final Path sourceFile : files.filter(Files::isRegularFile).toList()) {
                final Matcher matcher = REGION_FILE.matcher(sourceFile.getFileName().toString());
                if (!matcher.matches()) {
                    continue;
                }
                final Path layerPath = sourceFile.getParent();
                if (layerPath == null) {
                    continue;
                }
                final MapLayer layer;
                try {
                    layer = MapLayer.parse(layerPath.getFileName().toString());
                } catch (final IllegalArgumentException ignored) {
                    logger.warn("Skipping map cache file with unknown layer {}", sourceFile);
                    continue;
                }
                if (!layer.type().persistent()) {
                    continue;
                }
                final int regionX = Integer.parseInt(matcher.group(1));
                final int regionZ = Integer.parseInt(matcher.group(2));
                final Path targetFile = targetRoot.resolve(sourceRoot.relativize(sourceFile));
                synchronized (RegionFileWriter.lockFor(targetFile)) {
                    if (!Files.exists(targetFile)) {
                        // Validate and count before copying so a corrupt source never lands in target.
                        final RegionFileCodec.IsolatedDecodeResult validated = readIsolated(
                            sourceFile, regionX, regionZ, layer.type().ordinal(), logger
                        );
                        final int realChunks = countRealChunks(validated.data());
                        if (validated.frame2Corrupt()) {
                            // Never copy raw corrupt Frame 2 bytes verbatim; rewrite clean Frame 1 only.
                            RegionFileWriter.writeAtomicOrThrow(
                                targetFile, validated.data(), layer.type().ordinal()
                            );
                        } else {
                            RegionFileWriter.copyAtomicOrThrow(sourceFile, targetFile);
                        }
                        copiedRegions++;
                        migratedChunks += realChunks;
                        continue;
                    }

                    final RegionFileCodec.RegionData sourceData =
                        read(sourceFile, regionX, regionZ, layer.type().ordinal(), logger);
                    final RegionFileCodec.RegionData targetData =
                        read(targetFile, regionX, regionZ, layer.type().ordinal(), logger);
                    final MergeResult merged = mergeRegion(targetData, sourceData);
                    if (merged.migratedChunks() > 0) {
                        RegionFileWriter.writeAtomicOrThrow(
                            targetFile, merged.data(), layer.type().ordinal()
                        );
                        mergedRegions++;
                        migratedChunks += merged.migratedChunks();
                    }
                }
            }
            return new Result(Status.APPLIED, copiedRegions, mergedRegions, migratedChunks);
        } catch (final IOException | RuntimeException e) {
            logger.error("Could not merge map cache from {} to {}", sourceRoot, targetRoot, e);
            return new Result(Status.FAILED, copiedRegions, mergedRegions, migratedChunks);
        }
    }

    private static Path namespace(final Path root, final WorldIdentity world) {
        return root.resolve(world.serverId()).resolve(world.worldId());
    }

    private static RegionFileCodec.RegionData read(
        final Path file,
        final int regionX,
        final int regionZ,
        final int layerOrdinal,
        final Logger logger
    ) throws IOException {
        return readIsolated(file, regionX, regionZ, layerOrdinal, logger).data();
    }

    private static RegionFileCodec.IsolatedDecodeResult readIsolated(
        final Path file,
        final int regionX,
        final int regionZ,
        final int layerOrdinal,
        final Logger logger
    ) throws IOException {
        try (InputStream input = new BufferedInputStream(Files.newInputStream(file), 16 * 1024)) {
            try {
                final RegionFileCodec.IsolatedDecodeResult res =
                    RegionFileCodec.decodeWithFrame2Isolation(input, regionX, regionZ, layerOrdinal);
                if (res.frame2Corrupt()) {
                    logger.warn(
                        "map-cache-migration: Frame 2 shell data in {} corrupt ({}), preserving Frame 1 columns only",
                        file, res.frame2Error()
                    );
                }
                return res;
            } catch (final RegionFileCodec.RegionFileException e) {
                throw new IOException("invalid map cache region " + file, e);
            }
        }
    }

    private static int countRealChunks(final RegionFileCodec.RegionData data) {
        int count = 0;
        for (final byte source : data.chunkSourceOrdinal()) {
            if (SampleSource.byOrdinal(source).priority() >= SampleSource.REAL_CACHED.priority()) {
                count++;
            }
        }
        return count;
    }

    private static MergeResult mergeRegion(
        final RegionFileCodec.RegionData target,
        final RegionFileCodec.RegionData source
    ) {
        RegionFileCodec.RegionData merged = null;
        int migratedChunks = 0;
        final byte[] targetSources = target.chunkSourceOrdinal();
        final byte[] sourceSources = source.chunkSourceOrdinal();

        for (int chunkIndex = 0; chunkIndex < RegionFileCodec.CHUNK_TABLE_ENTRIES; chunkIndex++) {
            final SampleSource existing = SampleSource.byOrdinal(targetSources[chunkIndex]);
            final SampleSource incoming = SampleSource.byOrdinal(sourceSources[chunkIndex]);
            if (incoming.priority() <= existing.priority()
                || existing.priority() >= SampleSource.REAL_CACHED.priority()) {
                continue;
            }
            if (merged == null) {
                final RegionFileCodec.RegionData base = target.copy(
                    Math.max(target.lastWriteEpochMs(), source.lastWriteEpochMs())
                );
                merged = base.chunkShells() == null && source.chunkShells() != null
                    ? base.withChunkShells(new ChunkShell[RegionFileCodec.CHUNK_TABLE_ENTRIES])
                    : base;
            }
            final ChunkShell existingShell =
                merged.chunkShells() != null ? merged.chunkShells()[chunkIndex] : null;
            final ChunkShell incomingShell =
                source.chunkShells() != null ? source.chunkShells()[chunkIndex] : null;
            RegionFileCodec.copyChunkColumns(
                source, merged, chunkIndex % RegionColumns.CHUNKS, chunkIndex / RegionColumns.CHUNKS
            );
            if (existingShell != null
                && (incomingShell == null
                    || !RegionColumns.shouldShellReplace(
                        existingShell, incomingShell.shellSource(), incomingShell.shellRevision()
                    ))) {
                merged.chunkShells()[chunkIndex] = existingShell;
            }
            migratedChunks++;
        }
        if (migratedChunks == 0) {
            return new MergeResult(target, 0);
        }
        return new MergeResult(merged, migratedChunks);
    }

    private static Result result(final Status status) {
        return new Result(status, 0, 0, 0);
    }

    private record MergeResult(RegionFileCodec.RegionData data, int migratedChunks) {
    }
}
