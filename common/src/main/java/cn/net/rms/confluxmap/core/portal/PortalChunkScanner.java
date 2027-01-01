package cn.net.rms.confluxmap.core.portal;

import cn.net.rms.confluxmap.core.model.DimensionId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Platform-neutral scanner that extracts at most one {@link PortalMarker} per
 * {@link PortalKind} from a single chunk, along with the connected component's
 * chunk-local 3D bounds and horizontal orientation axis.
 *
 * <p>Scanning stays strictly inside one chunk so chunk loads and block updates
 * remain O(chunk) and order-independent; {@link PortalRegistry#icons(DimensionId)}
 * later merges contiguous fragments that touch across chunk borders.
 */
public final class PortalChunkScanner {
    private static final int INITIAL_QUEUE_CAPACITY = 32;

    /** Read-only view of one chunk's sections and portal blocks. */
    public interface ChunkBlockView {
        int sectionCount();

        int bottomY();

        boolean sectionMayContainPortal(int sectionIndex);

        PortalKind kindAt(int sectionIndex, int localX, int localY, int localZ);

        PortalAxis axisAt(int sectionIndex, int localX, int localY, int localZ);
    }

    private PortalChunkScanner() {
    }

    /**
     * Scans a chunk in deterministic bottom-up section order and returns one
     * marker per discovered {@link PortalKind}. The marker's anchor is the first
     * tracked block encountered; its bounds cover the full chunk-local connected
     * component rooted at that block.
     */
    public static List<PortalMarker> scan(
        final DimensionId dimension,
        final int chunkX,
        final int chunkZ,
        final ChunkBlockView view
    ) {
        final int sectionCount = view.sectionCount();
        if (sectionCount <= 0) {
            return List.of();
        }
        final int totalKinds = PortalKind.values().length;
        final Map<PortalKind, PortalMarker> found = new EnumMap<>(PortalKind.class);
        for (int sectionIndex = 0; sectionIndex < sectionCount; sectionIndex++) {
            if (found.size() == totalKinds) {
                break;
            }
            if (!view.sectionMayContainPortal(sectionIndex)) {
                continue;
            }
            for (int localX = 0; localX < 16; localX++) {
                for (int localY = 0; localY < 16; localY++) {
                    for (int localZ = 0; localZ < 16; localZ++) {
                        final PortalKind kind = view.kindAt(sectionIndex, localX, localY, localZ);
                        if (kind == null || found.containsKey(kind)) {
                            continue;
                        }
                        final PortalAxis axis = kind == PortalKind.NETHER_PORTAL
                            ? view.axisAt(sectionIndex, localX, localY, localZ)
                            : PortalAxis.ANY;
                        found.put(
                            kind,
                            extractComponent(
                                dimension, chunkX, chunkZ, view,
                                kind, axis, sectionIndex, localX, localY, localZ
                            )
                        );
                        if (found.size() == totalKinds) {
                            return new ArrayList<>(found.values());
                        }
                    }
                }
            }
        }
        return found.isEmpty() ? List.of() : new ArrayList<>(found.values());
    }

    private static PortalMarker extractComponent(
        final DimensionId dimension,
        final int chunkX,
        final int chunkZ,
        final ChunkBlockView view,
        final PortalKind kind,
        final PortalAxis axis,
        final int seedSection,
        final int seedLocalX,
        final int seedLocalY,
        final int seedLocalZ
    ) {
        final int sectionCount = view.sectionCount();
        final int bottomY = view.bottomY();
        final int baseX = chunkX << 4;
        final int baseZ = chunkZ << 4;
        final int anchorX = baseX + seedLocalX;
        final int anchorZ = baseZ + seedLocalZ;
        final int seedWorldY = bottomY + (seedSection << 4) + seedLocalY;

        int minX = anchorX;
        int maxX = anchorX;
        int minY = seedWorldY;
        int maxY = seedWorldY;
        int minZ = anchorZ;
        int maxZ = anchorZ;

        final BitSet visited = new BitSet();
        int[] queue = new int[INITIAL_QUEUE_CAPACITY];
        int head = 0;
        int tail = 0;

        final int seedCell = packCell(seedSection, seedLocalX, seedLocalY, seedLocalZ);
        visited.set(seedCell);
        queue[tail++] = seedCell;

        final boolean stepX = axis.crossesX();
        final boolean stepZ = axis.crossesZ();

        while (head < tail) {
            final int cell = queue[head++];
            final int lx = cell & 15;
            final int lz = (cell >>> 4) & 15;
            final int ly = (cell >>> 8) & 15;
            final int sec = cell >>> 12;
            final int relY = (sec << 4) + ly;

            final int wx = baseX + lx;
            final int wy = bottomY + relY;
            final int wz = baseZ + lz;
            if (wx < minX) minX = wx;
            if (wx > maxX) maxX = wx;
            if (wy < minY) minY = wy;
            if (wy > maxY) maxY = wy;
            if (wz < minZ) minZ = wz;
            if (wz > maxZ) maxZ = wz;

            if (stepX) {
                if (lx > 0) {
                    tail = tryEnqueue(view, kind, axis, sec, lx - 1, ly, lz, visited, queue, tail);
                    if (tail < 0) {
                        queue = Arrays.copyOf(queue, queue.length * 2);
                        tail = tryEnqueue(view, kind, axis, sec, lx - 1, ly, lz, visited, queue, ~tail);
                    }
                }
                if (lx < 15) {
                    tail = tryEnqueue(view, kind, axis, sec, lx + 1, ly, lz, visited, queue, tail);
                    if (tail < 0) {
                        queue = Arrays.copyOf(queue, queue.length * 2);
                        tail = tryEnqueue(view, kind, axis, sec, lx + 1, ly, lz, visited, queue, ~tail);
                    }
                }
            }
            if (stepZ) {
                if (lz > 0) {
                    tail = tryEnqueue(view, kind, axis, sec, lx, ly, lz - 1, visited, queue, tail);
                    if (tail < 0) {
                        queue = Arrays.copyOf(queue, queue.length * 2);
                        tail = tryEnqueue(view, kind, axis, sec, lx, ly, lz - 1, visited, queue, ~tail);
                    }
                }
                if (lz < 15) {
                    tail = tryEnqueue(view, kind, axis, sec, lx, ly, lz + 1, visited, queue, tail);
                    if (tail < 0) {
                        queue = Arrays.copyOf(queue, queue.length * 2);
                        tail = tryEnqueue(view, kind, axis, sec, lx, ly, lz + 1, visited, queue, ~tail);
                    }
                }
            }
            if (relY > 0) {
                final int downRelY = relY - 1;
                final int downSec = downRelY >> 4;
                if (view.sectionMayContainPortal(downSec)) {
                    tail = tryEnqueue(
                        view, kind, axis, downSec, lx, downRelY & 15, lz, visited, queue, tail
                    );
                    if (tail < 0) {
                        queue = Arrays.copyOf(queue, queue.length * 2);
                        tail = tryEnqueue(
                            view, kind, axis, downSec, lx, downRelY & 15, lz, visited, queue, ~tail
                        );
                    }
                }
            }
            final int upRelY = relY + 1;
            final int upSec = upRelY >> 4;
            if (upSec < sectionCount && view.sectionMayContainPortal(upSec)) {
                tail = tryEnqueue(
                    view, kind, axis, upSec, lx, upRelY & 15, lz, visited, queue, tail
                );
                if (tail < 0) {
                    queue = Arrays.copyOf(queue, queue.length * 2);
                    tail = tryEnqueue(
                        view, kind, axis, upSec, lx, upRelY & 15, lz, visited, queue, ~tail
                    );
                }
            }
        }

        return new PortalMarker(
            dimension, chunkX, chunkZ, kind, anchorX, anchorZ,
            minX, maxX, minY, maxY, minZ, maxZ, axis
        );
    }

    /**
     * Checks whether the neighbor cell belongs to the same component and pushes
     * it onto {@code queue}. Returns {@code ~tail} (negative) when the queue
     * needs to grow before insertion so the caller can resize without boxing.
     */
    private static int tryEnqueue(
        final ChunkBlockView view,
        final PortalKind kind,
        final PortalAxis axis,
        final int sectionIndex,
        final int localX,
        final int localY,
        final int localZ,
        final BitSet visited,
        final int[] queue,
        final int tail
    ) {
        final int neighborCell = packCell(sectionIndex, localX, localY, localZ);
        if (visited.get(neighborCell)) {
            return tail;
        }
        if (view.kindAt(sectionIndex, localX, localY, localZ) != kind) {
            return tail;
        }
        if (axis != PortalAxis.ANY && view.axisAt(sectionIndex, localX, localY, localZ) != axis) {
            return tail;
        }
        if (tail == queue.length) {
            return ~tail;
        }
        visited.set(neighborCell);
        queue[tail] = neighborCell;
        return tail + 1;
    }

    private static int packCell(
        final int sectionIndex,
        final int localX,
        final int localY,
        final int localZ
    ) {
        return (sectionIndex << 12) | (localY << 8) | (localZ << 4) | localX;
    }
}
