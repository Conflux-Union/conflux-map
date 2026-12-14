package cn.net.rms.confluxmap.server;

import cn.net.rms.confluxmap.compat.Dimensions;
import cn.net.rms.confluxmap.core.net.LoadStateSubscribeC2S;
import cn.net.rms.confluxmap.core.net.TimingSnapshotS2C;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;

/** Server-thread only. All viewers of a dimension share one bounded accumulator. */
public final class ChunkTimingService {
    static final int WINDOW = 20;
    private static final int MAX_CHUNKS = 16_384;
    private static final LoadStateSubscribeC2S[] EMPTY_REGIONS = new LoadStateSubscribeC2S[0];
    private static ChunkTimingService active;

    private record Viewer(ServerWorld world, LoadStateSubscribeC2S viewport,
                          BooleanSupplier allowed, Consumer<TimingSnapshotS2C> sender) {
    }

    private final Map<UUID, Viewer> viewers = new HashMap<>();
    private final Map<ServerWorld, Samples> worlds = new IdentityHashMap<>();

    public static Samples samples(final ServerWorld world) {
        return active == null ? null : active.worlds.get(world);
    }

    public void subscribe(final MinecraftServer server, final UUID id, final LoadStateSubscribeC2S viewport,
                          final BooleanSupplier allowed, final Consumer<TimingSnapshotS2C> sender) {
        final ServerWorld world = Dimensions.worldAt(server, viewport.dimIndex());
        if (!viewport.active() || world == null || !allowed.getAsBoolean()) {
            remove(id);
            return;
        }
        viewers.put(id, new Viewer(world, viewport, allowed, sender));
        worlds.computeIfAbsent(world, ignored -> new Samples());
        prune();
    }

    public void remove(final UUID id) {
        if (viewers.remove(id) != null) prune();
    }

    private void prune() {
        final Map<ServerWorld, ArrayList<LoadStateSubscribeC2S>> next = new IdentityHashMap<>();
        for (final Viewer viewer : viewers.values()) {
            next.computeIfAbsent(viewer.world(), ignored -> new ArrayList<>()).add(viewer.viewport());
        }
        worlds.entrySet().removeIf(entry -> {
            final ArrayList<LoadStateSubscribeC2S> regions = next.get(entry.getKey());
            if (regions == null || regions.isEmpty()) return true;
            entry.getValue().setPendingRegions(regions);
            return false;
        });
        active = viewers.isEmpty() ? null : this;
    }

    void clear() {
        viewers.clear();
        worlds.clear();
        active = null;
    }

    /** Called at START_SERVER_TICK so each world tick executes under one latched region snapshot. */
    void beginTick() {
        if (viewers.isEmpty()) return;
        if (viewers.values().removeIf(viewer -> !viewer.allowed().getAsBoolean())) prune();
        for (final Samples samples : worlds.values()) {
            samples.latchTick();
        }
    }

    /** Called at END_SERVER_TICK after world ticks finish. */
    void tick() {
        if (viewers.isEmpty()) return;
        if (viewers.values().removeIf(viewer -> !viewer.allowed().getAsBoolean())) prune();
        for (final var entry : worlds.entrySet()) {
            final Samples samples = entry.getValue();
            if (samples.finishTick()) {
                for (final Viewer viewer : viewers.values()) {
                    if (viewer.world() == entry.getKey()) {
                        viewer.sender().accept(samples.snapshot(viewer.viewport()));
                    }
                }
                samples.resetWindow();
            }
        }
    }

    public static final class Samples {
        private final Long2LongOpenHashMap totals = new Long2LongOpenHashMap();
        private final LoadStateSubscribeC2S[][] regionHistory = new LoadStateSubscribeC2S[WINDOW][];
        private LoadStateSubscribeC2S[] pendingRegions = EMPTY_REGIONS;
        private LoadStateSubscribeC2S[] activeRegions = EMPTY_REGIONS;
        private boolean tickedThisTick;
        private boolean regionsStable = true;
        private int ticks;

        void setPendingRegions(final ArrayList<LoadStateSubscribeC2S> next) {
            final LoadStateSubscribeC2S[] candidate = next.toArray(EMPTY_REGIONS);
            if (Arrays.equals(pendingRegions, candidate)) return;
            pendingRegions = candidate;
        }

        void latchTick() {
            activeRegions = pendingRegions;
            tickedThisTick = activeRegions.length > 0;
        }

        boolean finishTick() {
            if (!tickedThisTick) return false;
            tickedThisTick = false;
            regionHistory[ticks] = activeRegions;
            if (ticks > 0 && regionHistory[ticks] != regionHistory[0]) {
                regionsStable = false;
            }
            return ++ticks >= WINDOW;
        }

        void resetWindow() {
            totals.clear();
            Arrays.fill(regionHistory, null);
            ticks = 0;
            regionsStable = true;
        }

        /** Skip even the clock reads outside the union of active viewports. */
        public long start(final int x, final int z) {
            return contains(activeRegions, x, z) ? System.nanoTime() : 0;
        }

        public void record(final int x, final int z, final long elapsed) {
            final long key = ((long) x << 32) | (z & 0xffffffffL);
            if (totals.size() < MAX_CHUNKS || totals.containsKey(key)) totals.addTo(key, elapsed);
        }

        TimingSnapshotS2C snapshot(final LoadStateSubscribeC2S viewport) {
            final var entries = new ArrayList<TimingSnapshotS2C.Entry>();
            final var iterator = totals.long2LongEntrySet().fastIterator();
            while (iterator.hasNext()) {
                final var entry = iterator.next();
                final int x = (int) (entry.getLongKey() >> 32);
                final int z = (int) entry.getLongKey();
                if (x < viewport.minChunkX() || x > viewport.maxChunkX()
                    || z < viewport.minChunkZ() || z > viewport.maxChunkZ()) continue;
                // A chunk that entered the subscribed union mid-window has fewer than WINDOW
                // observed ticks. Do not present its partial total as a low 20-tick average.
                if (!regionsStable && !coveredAllWindow(x, z)) continue;
                final int nanos = (int) Math.min(Integer.MAX_VALUE, entry.getLongValue() / WINDOW);
                entries.add(new TimingSnapshotS2C.Entry(x, z, nanos));
            }
            return new TimingSnapshotS2C(viewport.subscriptionId(), entries);
        }

        private boolean coveredAllWindow(final int x, final int z) {
            for (int i = 0; i < ticks; i++) {
                final LoadStateSubscribeC2S[] snapshotRegions = regionHistory[i];
                if (snapshotRegions == null || !contains(snapshotRegions, x, z)) {
                    return false;
                }
            }
            return true;
        }

        private static boolean contains(final LoadStateSubscribeC2S[] regions, final int x, final int z) {
            for (int i = 0; i < regions.length; i++) {
                final LoadStateSubscribeC2S region = regions[i];
                if (x >= region.minChunkX() && x <= region.maxChunkX()
                    && z >= region.minChunkZ() && z <= region.maxChunkZ()) {
                    return true;
                }
            }
            return false;
        }
    }
}
