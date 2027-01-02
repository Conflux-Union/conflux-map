package cn.net.rms.confluxmap.core.portal;

import cn.net.rms.confluxmap.core.model.DimensionId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * In-memory, main-thread-only marker set for one world. Markers are keyed by
 * (dimension, chunk, kind) so repeated scans of the same chunk are idempotent
 * and a rescan that finds nothing removes exactly that chunk's markers.
 */
public final class PortalRegistry {
    private static final int[][] CARDINAL_CHUNKS = {
        {1, 0}, {-1, 0}, {0, 1}, {0, -1}
    };

    private record ChunkKey(int chunkX, int chunkZ, PortalKind kind) {
    }

    private final Map<DimensionId, LinkedHashMap<ChunkKey, PortalMarker>> markers =
        new LinkedHashMap<>();
    private final Map<DimensionId, List<PortalIcon>> iconCache = new LinkedHashMap<>();

    /** True when a new marker appeared or an existing marker changed. */
    public boolean apply(final PortalMarker marker) {
        final Map<ChunkKey, PortalMarker> byChunk = byDimension(marker.dimension());
        final PortalMarker previous = byChunk.put(key(marker), marker);
        final boolean changed = previous == null || !previous.equals(marker);
        if (changed) {
            iconCache.remove(marker.dimension());
        }
        return changed;
    }

    /**
     * Reconciles one chunk with a fresh scan result: markers of other chunks
     * are untouched, while this chunk's markers become exactly {@code found}
     * (an empty list removes them all). A marker whose chunk, kind, and anchor
     * all coincide with a freshly scanned one is treated as the same physical
     * portal registered under the wrong dimension and is pruned; see
     * {@link #pruneCrossDimensionDuplicates}. Returns true when anything
     * changed.
     */
    public boolean applyChunkScan(
        final DimensionId dimension,
        final int chunkX,
        final int chunkZ,
        final List<PortalMarker> found
    ) {
        boolean changed = false;
        final Map<ChunkKey, PortalMarker> existing = markers.get(dimension);
        if ((existing == null || existing.isEmpty()) && found.isEmpty()) {
            return false;
        }
        final Map<ChunkKey, PortalMarker> byChunk = byDimension(dimension);
        for (final ChunkKey key : chunkKeys(byChunk, chunkX, chunkZ)) {
            if (findByKind(found, key.kind()) == null) {
                byChunk.remove(key);
                changed = true;
            }
        }
        for (final PortalMarker marker : found) {
            final PortalMarker previous = byChunk.put(key(marker), marker);
            if (previous == null || !previous.equals(marker)) {
                changed = true;
            }
        }
        changed |= pruneCrossDimensionDuplicates(dimension, found);
        if (byChunk.isEmpty()) {
            markers.remove(dimension);
        }
        if (changed) {
            iconCache.remove(dimension);
        }
        return changed;
    }

    /** True when a block update in this chunk is worth a full rescan. */
    public boolean hasMarkersInChunk(final DimensionId dimension, final int chunkX, final int chunkZ) {
        final Map<ChunkKey, PortalMarker> byChunk = markers.get(dimension);
        if (byChunk == null) {
            return false;
        }
        for (final ChunkKey key : byChunk.keySet()) {
            if (key.chunkX() == chunkX && key.chunkZ() == chunkZ) {
                return true;
            }
        }
        return false;
    }

    /** Immutable chunk-granular marker snapshot for one dimension, in insertion order. */
    public List<PortalMarker> list(final DimensionId dimension) {
        final Map<ChunkKey, PortalMarker> byChunk = markers.get(dimension);
        return byChunk == null ? List.of() : List.copyOf(byChunk.values());
    }

    /**
     * Deduplicated portal icons for one dimension: contiguous fragments of the
     * same portal spanning adjacent chunks are merged into one icon centered on
     * their combined bounds. Cached until that dimension mutates.
     */
    public List<PortalIcon> icons(final DimensionId dimension) {
        final Map<ChunkKey, PortalMarker> byChunk = markers.get(dimension);
        if (byChunk == null || byChunk.isEmpty()) {
            return List.of();
        }
        List<PortalIcon> cached = iconCache.get(dimension);
        if (cached == null) {
            cached = buildIcons(dimension, byChunk);
            iconCache.put(dimension, cached);
        }
        return cached;
    }

    /** Immutable snapshot of every dimension, for persistence. */
    public Map<DimensionId, List<PortalMarker>> snapshot() {
        final Map<DimensionId, List<PortalMarker>> result = new LinkedHashMap<>();
        for (final Map.Entry<DimensionId, LinkedHashMap<ChunkKey, PortalMarker>> entry
            : markers.entrySet()) {
            result.put(entry.getKey(), List.copyOf(entry.getValue().values()));
        }
        return result;
    }

    /** Replaces all state; used when a session loads its file. */
    public void load(final Map<DimensionId, List<PortalMarker>> loaded) {
        markers.clear();
        iconCache.clear();
        for (final Map.Entry<DimensionId, List<PortalMarker>> entry : loaded.entrySet()) {
            for (final PortalMarker marker : entry.getValue()) {
                byDimension(entry.getKey()).put(key(marker), marker);
            }
        }
    }

    public boolean isEmpty() {
        return markers.isEmpty();
    }

    private Map<ChunkKey, PortalMarker> byDimension(final DimensionId dimension) {
        return markers.computeIfAbsent(dimension, ignored -> new LinkedHashMap<>());
    }

    private static ChunkKey key(final PortalMarker marker) {
        return new ChunkKey(marker.chunkX(), marker.chunkZ(), marker.kind());
    }

    private static List<ChunkKey> chunkKeys(
        final Map<ChunkKey, PortalMarker> byChunk,
        final int chunkX,
        final int chunkZ
    ) {
        final List<ChunkKey> result = new ArrayList<>();
        for (final ChunkKey key : byChunk.keySet()) {
            if (key.chunkX() == chunkX && key.chunkZ() == chunkZ) {
                result.add(key);
            }
        }
        return result;
    }

    private static PortalMarker findByKind(final List<PortalMarker> found, final PortalKind kind) {
        for (final PortalMarker marker : found) {
            if (marker.kind() == kind) {
                return marker;
            }
        }
        return null;
    }

    /**
     * Removes markers in other dimensions whose chunk, kind, and anchor all
     * coincide with a freshly scanned marker. That signature means one
     * physical portal was registered twice, once under each dimension, which
     * happened whenever a chunk arrived during a dimension-switch window and
     * was attributed to the dimension the session had not left yet. A genuine
     * portal in another dimension at the same coordinates would need the same
     * first tracked block inside the same chunk of both dimensions, and even
     * that coincidence would heal on the chunk's next visit.
     */
    private boolean pruneCrossDimensionDuplicates(
        final DimensionId dimension,
        final List<PortalMarker> found
    ) {
        if (found.isEmpty() || markers.size() <= 1) {
            return false;
        }
        boolean changed = false;
        for (final PortalMarker marker : found) {
            final Iterator<Map.Entry<DimensionId, LinkedHashMap<ChunkKey, PortalMarker>>> it =
                markers.entrySet().iterator();
            while (it.hasNext()) {
                final Map.Entry<DimensionId, LinkedHashMap<ChunkKey, PortalMarker>> entry = it.next();
                if (entry.getKey().equals(dimension)) {
                    continue;
                }
                final Map<ChunkKey, PortalMarker> byChunk = entry.getValue();
                final PortalMarker duplicate = byChunk.get(key(marker));
                if (duplicate == null
                    || duplicate.anchorX() != marker.anchorX()
                    || duplicate.anchorZ() != marker.anchorZ()) {
                    continue;
                }
                byChunk.remove(key(marker));
                iconCache.remove(entry.getKey());
                if (byChunk.isEmpty()) {
                    it.remove();
                }
                changed = true;
            }
        }
        return changed;
    }

    private static List<PortalIcon> buildIcons(
        final DimensionId dimension,
        final Map<ChunkKey, PortalMarker> byChunk
    ) {
        final Set<ChunkKey> visited = new HashSet<>(byChunk.size() * 2);
        final List<PortalIcon> icons = new ArrayList<>();
        final ArrayDeque<PortalMarker> queue = new ArrayDeque<>();
        for (final Map.Entry<ChunkKey, PortalMarker> entry : byChunk.entrySet()) {
            final ChunkKey startKey = entry.getKey();
            if (!visited.add(startKey)) {
                continue;
            }
            final PortalMarker seed = entry.getValue();
            int minX = seed.minX();
            int maxX = seed.maxX();
            int minZ = seed.minZ();
            int maxZ = seed.maxZ();
            boolean hasY = seed.hasVerticalBounds();
            int minY = hasY ? seed.minY() : PortalMarker.UNKNOWN_MIN_Y;
            int maxY = hasY ? seed.maxY() : PortalMarker.UNKNOWN_MAX_Y;

            queue.add(seed);
            while (!queue.isEmpty()) {
                final PortalMarker current = queue.poll();
                for (final int[] dir : CARDINAL_CHUNKS) {
                    final ChunkKey neighborKey = new ChunkKey(
                        current.chunkX() + dir[0],
                        current.chunkZ() + dir[1],
                        current.kind()
                    );
                    if (visited.contains(neighborKey)) {
                        continue;
                    }
                    final PortalMarker neighbor = byChunk.get(neighborKey);
                    if (neighbor == null || !areConnectedAcrossBorder(current, neighbor)) {
                        continue;
                    }
                    visited.add(neighborKey);
                    queue.add(neighbor);
                    minX = Math.min(minX, neighbor.minX());
                    maxX = Math.max(maxX, neighbor.maxX());
                    minZ = Math.min(minZ, neighbor.minZ());
                    maxZ = Math.max(maxZ, neighbor.maxZ());
                    if (neighbor.hasVerticalBounds()) {
                        if (!hasY) {
                            minY = neighbor.minY();
                            maxY = neighbor.maxY();
                            hasY = true;
                        } else {
                            minY = Math.min(minY, neighbor.minY());
                            maxY = Math.max(maxY, neighbor.maxY());
                        }
                    }
                }
            }
            final double centerX = (minX + (double) maxX + 1.0) * 0.5;
            final double centerZ = (minZ + (double) maxZ + 1.0) * 0.5;
            icons.add(new PortalIcon(
                dimension, seed.kind(), centerX, centerZ,
                minX, maxX,
                hasY ? minY : PortalMarker.UNKNOWN_MIN_Y,
                hasY ? maxY : PortalMarker.UNKNOWN_MAX_Y,
                minZ, maxZ
            ));
        }
        return List.copyOf(icons);
    }

    /**
     * True when two chunk-local fragments of the same kind physically meet
     * face-to-face across a shared cardinal chunk boundary with overlapping Y
     * extent and compatible plane orientation.
     */
    static boolean areConnectedAcrossBorder(final PortalMarker a, final PortalMarker b) {
        if (a.kind() != b.kind() || !a.dimension().equals(b.dimension())) {
            return false;
        }
        if (a.minY() > b.maxY() || b.minY() > a.maxY()) {
            return false;
        }
        final int dx = b.chunkX() - a.chunkX();
        final int dz = b.chunkZ() - a.chunkZ();
        if (dz == 0 && dx == 1) {
            return a.axis().crossesX() && b.axis().crossesX()
                && (long) a.maxX() + 1L == (long) b.minX()
                && a.minZ() <= b.maxZ() && b.minZ() <= a.maxZ();
        }
        if (dz == 0 && dx == -1) {
            return a.axis().crossesX() && b.axis().crossesX()
                && (long) b.maxX() + 1L == (long) a.minX()
                && a.minZ() <= b.maxZ() && b.minZ() <= a.maxZ();
        }
        if (dx == 0 && dz == 1) {
            return a.axis().crossesZ() && b.axis().crossesZ()
                && (long) a.maxZ() + 1L == (long) b.minZ()
                && a.minX() <= b.maxX() && b.minX() <= a.maxX();
        }
        if (dx == 0 && dz == -1) {
            return a.axis().crossesZ() && b.axis().crossesZ()
                && (long) b.maxZ() + 1L == (long) a.minZ()
                && a.minX() <= b.maxX() && b.minX() <= a.maxX();
        }
        return false;
    }
}
