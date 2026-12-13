package cn.net.rms.confluxmap.server;

import cn.net.rms.confluxmap.compat.Dimensions;
import cn.net.rms.confluxmap.core.net.LoadStateSubscribeC2S;
import cn.net.rms.confluxmap.core.net.TimingSnapshotS2C;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.util.ArrayList;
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
    private static final int WINDOW = 20;
    private static final int MAX_CHUNKS = 16_384;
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
            entry.getValue().replaceRegions(regions);
            return false;
        });
        active = viewers.isEmpty() ? null : this;
    }

    void clear() {
        viewers.clear();
        worlds.clear();
        active = null;
    }

    void tick() {
        if (viewers.isEmpty()) return;
        if (viewers.values().removeIf(viewer -> !viewer.allowed().getAsBoolean())) prune();
        for (final var entry : worlds.entrySet()) {
            final Samples samples = entry.getValue();
            if (++samples.ticks >= WINDOW) {
                for (final Viewer viewer : viewers.values()) {
                    if (viewer.world() == entry.getKey()) {
                        viewer.sender().accept(samples.snapshot(viewer.viewport()));
                    }
                }
                samples.resetWindow();
            }
            samples.sampleEpoch++;
        }
    }

    public static final class Samples {
        private final Long2LongOpenHashMap totals = new Long2LongOpenHashMap();
        private final Long2IntOpenHashMap sampleTicks = new Long2IntOpenHashMap();
        private final Long2LongOpenHashMap lastSampleEpoch = new Long2LongOpenHashMap();
        private final ArrayList<LoadStateSubscribeC2S> regions = new ArrayList<>();
        private int ticks;
        private long sampleEpoch;

        public Samples() {
            lastSampleEpoch.defaultReturnValue(Long.MIN_VALUE);
        }

        private void replaceRegions(final ArrayList<LoadStateSubscribeC2S> next) {
            if (regions.size() == next.size() && regions.containsAll(next)) return;
            regions.clear();
            regions.addAll(next);
            resetWindow();
        }

        private void resetWindow() {
            totals.clear();
            sampleTicks.clear();
            lastSampleEpoch.clear();
            ticks = 0;
        }

        /** Skip even the clock reads outside the union of active viewports. */
        public long start(final int x, final int z) {
            for (int i = 0; i < regions.size(); i++) {
                final LoadStateSubscribeC2S region = regions.get(i);
                if (x >= region.minChunkX() && x <= region.maxChunkX()
                    && z >= region.minChunkZ() && z <= region.maxChunkZ()) {
                    final long key = ((long) x << 32) | (z & 0xffffffffL);
                    if (lastSampleEpoch.get(key) != sampleEpoch) {
                        lastSampleEpoch.put(key, sampleEpoch);
                        sampleTicks.addTo(key, 1);
                    }
                    return System.nanoTime();
                }
            }
            return 0;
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
                // A chunk that entered the union after a window started has fewer than
                // WINDOW observations. Do not present its partial total as a low average.
                if (sampleTicks.containsKey(entry.getLongKey())
                    && sampleTicks.get(entry.getLongKey()) < WINDOW) continue;
                final int nanos = (int) Math.min(Integer.MAX_VALUE, entry.getLongValue() / WINDOW);
                entries.add(new TimingSnapshotS2C.Entry(x, z, nanos));
            }
            return new TimingSnapshotS2C(viewport.subscriptionId(), entries);
        }
    }
}
