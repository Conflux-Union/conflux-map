package cn.net.rms.confluxmap.core.cache;

import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.store.ColumnStore;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Enforces the bounded heap budget for resident {@code ChunkShell} instances (default 96 MiB,
 * Section 3.2.5) by atomically evicting farthest, already-flushed, non-viewport regions under
 * {@link RegionFileWriter#lockFor(java.nio.file.Path)}.
 */
public final class ShellHeapBudgetMonitor {
    public static final long DEFAULT_MAX_SHELL_HEAP_BYTES = 96L * 1024L * 1024L;

    private final long maxShellHeapBytes;

    public ShellHeapBudgetMonitor() {
        this(DEFAULT_MAX_SHELL_HEAP_BYTES);
    }

    public ShellHeapBudgetMonitor(final long maxShellHeapBytes) {
        if (maxShellHeapBytes <= 0L) {
            throw new IllegalArgumentException("maxShellHeapBytes must be positive: " + maxShellHeapBytes);
        }
        this.maxShellHeapBytes = maxShellHeapBytes;
    }

    public long maxShellHeapBytes() {
        return maxShellHeapBytes;
    }

    /** Sums estimated {@code ChunkShell} heap bytes across all persistent layers in {@code world}. */
    public static long totalShellHeapBytes(final MapWorld world, final MapLayer.Type[] persistentLayers) {
        long total = 0L;
        for (final MapLayer.Type type : persistentLayers) {
            final ColumnStore store = world.store(new MapLayer(type, 0));
            for (final RegionColumns region : store.allRegions()) {
                total += region.shellEstimatedBytes();
            }
        }
        return total;
    }

    @FunctionalInterface
    interface RegionEvictor {
        boolean tryFlushAndEvict(MapLayer.Type layer, ColumnStore store, RegionColumns region);
    }

    @FunctionalInterface
    interface ViewportPredicate {
        boolean isPinned(MapLayer.Type layer, int regionX, int regionZ);
    }

    private record Candidate(
        MapLayer.Type layer,
        ColumnStore store,
        RegionColumns region,
        int distance,
        long shellBytes
    ) {
    }

    /**
     * Evicts farthest non-viewport regions holding {@code ChunkShell} data until resident shell
     * heap falls within {@link #maxShellHeapBytes()} or no evictable regions remain.
     *
     * @return number of regions evicted
     */
    int enforceBudget(
        final MapWorld world,
        final MapLayer.Type[] persistentLayers,
        final int playerRegionX,
        final int playerRegionZ,
        final ViewportPredicate viewportPinned,
        final RegionEvictor evictor
    ) {
        // Fast zero-allocation sum pass: skip candidate list allocation & pinning checks when within budget.
        long totalBytes = 0L;
        for (final MapLayer.Type type : persistentLayers) {
            final ColumnStore store = world.store(new MapLayer(type, 0));
            for (final RegionColumns region : store.allRegions()) {
                totalBytes += region.shellEstimatedBytes();
            }
        }
        if (totalBytes <= maxShellHeapBytes) {
            return 0;
        }

        totalBytes = 0L;
        final List<Candidate> candidates = new ArrayList<>();
        for (final MapLayer.Type type : persistentLayers) {
            final ColumnStore store = world.store(new MapLayer(type, 0));
            for (final RegionColumns region : store.allRegions()) {
                final long bytes = region.shellEstimatedBytes();
                totalBytes += bytes;
                if (bytes > 0L && !viewportPinned.isPinned(type, region.regionX, region.regionZ)) {
                    final int dist = Math.max(
                        Math.abs(region.regionX - playerRegionX),
                        Math.abs(region.regionZ - playerRegionZ)
                    );
                    candidates.add(new Candidate(type, store, region, dist, bytes));
                }
            }
        }
        if (totalBytes <= maxShellHeapBytes || candidates.isEmpty()) {
            return 0;
        }

        // Evict farthest regions first; break ties by larger shell footprint, then deterministic coords
        candidates.sort(
            Comparator.comparingInt(Candidate::distance).reversed()
                .thenComparing(Comparator.comparingLong(Candidate::shellBytes).reversed())
                .thenComparingInt(c -> c.region().regionX)
                .thenComparingInt(c -> c.region().regionZ)
        );

        int evicted = 0;
        for (final Candidate c : candidates) {
            if (totalBytes <= maxShellHeapBytes) {
                break;
            }
            if (evictor.tryFlushAndEvict(c.layer(), c.store(), c.region())) {
                totalBytes -= c.shellBytes();
                evicted++;
            }
        }
        return evicted;
    }
}
