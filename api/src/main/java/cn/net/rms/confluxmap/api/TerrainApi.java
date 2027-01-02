package cn.net.rms.confluxmap.api;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * External terrain writes (such as map tiles fetched from a web map) into the current
 * world's map cache at {@code IMPORTED} priority.
 *
 * <p>Locally captured or scanned terrain always outranks external writes and is never
 * overwritten. Accepted chunks are merged into the active session (when the target
 * dimension is live) or directly into the current world's on-disk cache files (for other
 * dimensions of the same world) and persisted with the world cache.
 */
@ApiStatus.Experimental
public interface TerrainApi {
    /** Number of columns in one 16x16 chunk, indexed {@code z * 16 + x}. */
    int COLUMNS_PER_CHUNK = 256;

    /** Sentinel height in {@link ExternalTerrainChunk#surfaceY()} for absent/void columns. */
    short NO_SURFACE = Short.MIN_VALUE;

    /**
     * Writes a batch of external terrain chunks asynchronously on a background I/O worker.
     * Safe to call from any thread. Passing {@code null} completes with
     * {@link TerrainWriteResult.Status#INVALID}; passing an empty collection completes
     * immediately with {@link TerrainWriteResult.Status#APPLIED} and zero counts.
     */
    CompletableFuture<TerrainWriteResult> writeChunks(@Nullable Collection<ExternalTerrainChunk> chunks);

    /** Convenience overload for writing one chunk. */
    default CompletableFuture<TerrainWriteResult> writeChunk(@Nullable final ExternalTerrainChunk chunk) {
        if (chunk == null) {
            return CompletableFuture.completedFuture(
                new TerrainWriteResult(TerrainWriteResult.Status.INVALID, 0, 0)
            );
        }
        return writeChunks(List.of(chunk));
    }

    /**
     * One 16x16 chunk of external surface colors and heights, indexed {@code z * 16 + x}.
     * Input arrays are defensively copied on construction; callers should treat returned
     * arrays as read-only.
     *
     * @param dimensionId non-null dimension resource id (e.g. {@code "minecraft:overworld"})
     * @param layer       target layer, or {@code null} to pick the dimension's default
     *                    surface layer ({@code SURFACE}, {@code NETHER_CEILING}, or {@code END});
     *                    only persistent layers ({@code SURFACE}, {@code NETHER_CEILING},
     *                    {@code END}) are written to the on-disk region cache
     * @param chunkX      chunk X coordinate
     * @param chunkZ      chunk Z coordinate
     * @param colorArgb   256 ARGB column colors (alpha {@code 0} marks an absent column)
     * @param surfaceY    256 column surface block Y heights ({@link #NO_SURFACE} for absent/void)
     * @param light       optional 256 block-light values in {@code [0, 15]}; {@code null}
     *                    defaults every column to {@code 15}
     */
    record ExternalTerrainChunk(
        String dimensionId,
        @Nullable MapDataApi.ApiLayer layer,
        int chunkX,
        int chunkZ,
        int[] colorArgb,
        short[] surfaceY,
        @Nullable byte[] light
    ) {
        public ExternalTerrainChunk {
            Objects.requireNonNull(dimensionId, "dimensionId");
            Objects.requireNonNull(colorArgb, "colorArgb");
            Objects.requireNonNull(surfaceY, "surfaceY");
            if (colorArgb.length != COLUMNS_PER_CHUNK || surfaceY.length != COLUMNS_PER_CHUNK) {
                throw new IllegalArgumentException("colorArgb and surfaceY must have 256 entries");
            }
            colorArgb = colorArgb.clone();
            surfaceY = surfaceY.clone();
            if (light != null) {
                if (light.length != COLUMNS_PER_CHUNK) {
                    throw new IllegalArgumentException("light must have 256 entries when provided");
                }
                light = light.clone();
            }
        }
    }

    /**
     * Outcome of one {@link #writeChunks} batch.
     *
     * @param status         overall batch status
     * @param acceptedChunks chunks written at {@code IMPORTED} priority
     * @param skippedChunks  chunks skipped because higher-priority local data already existed
     *                       or the chunk contained no valid columns
     */
    record TerrainWriteResult(Status status, int acceptedChunks, int skippedChunks) {
        public TerrainWriteResult {
            Objects.requireNonNull(status, "status");
        }

        public enum Status {
            APPLIED,
            NO_SESSION,
            SESSION_CHANGED,
            INVALID,
            FAILED
        }
    }
}
