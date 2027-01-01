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
    private static final TimingSnapshotS2C REVOKED_NOTICE =
        new TimingSnapshotS2C(TimingSnapshotS2C.REVOKED_SUBSCRIPTION_ID, java.util.List.of());
    private static final LoadStateSubscribeC2S[] EMPTY_REGIONS = new LoadStateSubscribeC2S[0];
    private static ChunkTimingService active;

    public enum AccessState { ALLOWED, REVOKED, GONE }

    private record Viewer(ServerWorld world, LoadStateSubscribeC2S viewport,
                          java.util.function.Supplier<AccessState> access,
                          Consumer<TimingSnapshotS2C> sender) {
    }

    private final Map<UUID, Viewer> viewers = new HashMap<>();
    private final Map<ServerWorld, Samples> worlds = new IdentityHashMap<>();

    public static Samples samples(final ServerWorld world) {
        return active == null ? null : active.worlds.get(world);
    }

    public void subscribe(final MinecraftServer server, final UUID id, final LoadStateSubscribeC2S viewport,
                          final BooleanSupplier allowed, final Consumer<TimingSnapshotS2C> sender) {
        subscribe(server, id, viewport,
            () -> allowed.getAsBoolean() ? AccessState.ALLOWED : AccessState.GONE, sender);
    }

    public void subscribe(final MinecraftServer server, final UUID id,
                          final LoadStateSubscribeC2S viewport,
                          final java.util.function.Supplier<AccessState> access,
                          final Consumer<TimingSnapshotS2C> sender) {
        final ServerWorld world = Dimensions.worldAt(server, viewport.dimIndex());
        if (!viewport.active() || world == null) {
            remove(id);
            return;
        }
        final AccessState state = access.get();
        if (state != AccessState.ALLOWED) {
            if (state == AccessState.REVOKED) {
                sender.accept(REVOKED_NOTICE);
            }
            remove(id);
            return;
        }
        viewers.put(id, new Viewer(world, viewport, access, sender));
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
        removeRevokedViewers();
        for (final Samples samples : worlds.values()) {
            samples.latchTick();
        }
    }

    /** Called at END_SERVER_TICK after world ticks finish. */
    void tick() {
        if (viewers.isEmpty()) return;
        removeRevokedViewers();
        for (final var entry : worlds.entrySet()) {
            final ServerWorld world = entry.getKey();
            final Samples samples = entry.getValue();
            if (samples.finishTick()) {
                // Vanilla only runs tickChunk inside an 8-chunk random-tick radius and never
                // ticks border-only chunks at all, so every loaded chunk in the viewport must
                // be reported even when it recorded no work.
                final ChunkPresence loaded = (x, z) -> ChunkLoadStateAccess.isLoaded(world, x, z);
                for (final Viewer viewer : viewers.values()) {
                    if (viewer.world() == world && samples.readyFor(viewer.viewport())) {
                        viewer.sender().accept(samples.snapshot(viewer.viewport(), loaded));
                    }
                }
                samples.resetWindow();
            }
        }
    }

    private void removeRevokedViewers() {
        boolean removed = false;
        final var iterator = viewers.values().iterator();
        while (iterator.hasNext()) {
            final Viewer viewer = iterator.next();
            final AccessState state = viewer.access().get();
            if (state != AccessState.ALLOWED) {
                if (state == AccessState.REVOKED) {
                    viewer.sender().accept(REVOKED_NOTICE);
                }
                iterator.remove();
                removed = true;
            }
        }
        if (removed) {
            prune();
        }
    }

    /** Reports whether a chunk coordinate currently has a loaded server chunk. */
    @FunctionalInterface
    public interface ChunkPresence {
        /** No extra chunks beyond those that recorded work this window. */
        ChunkPresence NONE = (chunkX, chunkZ) -> false;

        boolean isLoaded(int chunkX, int chunkZ);
    }

    public static final class Samples {
        private final Long2LongOpenHashMap totals = new Long2LongOpenHashMap();
        private final LoadStateSubscribeC2S[][] regionHistory = new LoadStateSubscribeC2S[WINDOW][];
        private LoadStateSubscribeC2S[] pendingRegions = EMPTY_REGIONS;
        private LoadStateSubscribeC2S[] activeRegions = EMPTY_REGIONS;
        private boolean tickedThisTick;
        private boolean regionsStable = true;
        private int ticks;
        private int chunkDepth;
        private long chunkStart;
        private int entityDepth;
        private long entityStart;
        private int entityX;
        private int entityZ;

        void setPendingRegions(final ArrayList<LoadStateSubscribeC2S> next) {
            final LoadStateSubscribeC2S[] candidate = next.toArray(EMPTY_REGIONS);
            if (Arrays.equals(pendingRegions, candidate)) return;
            pendingRegions = candidate;
        }

        void latchTick() {
            // Reset re-entrancy guards every tick so an exception skipping @At("RETURN") self-heals.
            chunkDepth = 0;
            chunkStart = 0;
            entityDepth = 0;
            entityStart = 0;
            activeRegions = pendingRegions;
            tickedThisTick = activeRegions.length > 0;
        }

        public void beginChunk(final int x, final int z) {
            if (chunkDepth++ != 0) return;
            chunkStart = start(x, z);
        }

        public void endChunk(final int x, final int z) {
            if (--chunkDepth > 0) return;
            chunkDepth = 0;
            final long started = chunkStart;
            chunkStart = 0;
            if (started != 0) {
                record(x, z, System.nanoTime() - started);
            }
        }

        public void beginEntity(final int x, final int z) {
            if (entityDepth++ != 0) return;
            entityStart = 0;
            final long started = start(x, z);
            if (started != 0) {
                entityX = x;
                entityZ = z;
                entityStart = started;
            }
        }

        public void endEntity() {
            if (--entityDepth > 0) return;
            entityDepth = 0;
            final long started = entityStart;
            entityStart = 0;
            if (started != 0) {
                record(entityX, entityZ, System.nanoTime() - started);
            }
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
            // A sub-timer-resolution tick can legitimately elapse zero nanoseconds; only a
            // negative delta is clock noise. Zero still creates the chunk's sample entry.
            if (elapsed < 0) return;
            final long key = pack(x, z);
            if (totals.size() < MAX_CHUNKS || totals.containsKey(key)) totals.addTo(key, elapsed);
        }

        /**
         * Avoid sending an all-empty snapshot to a viewer that joined or jumped outside the
         * initial window coverage mid-window; keep it on the "Sampling..." state until next window.
         */
        boolean readyFor(final LoadStateSubscribeC2S viewport) {
            if (regionsStable) {
                return true;
            }
            final LoadStateSubscribeC2S[] first = regionHistory[0];
            if (first == null) {
                return false;
            }
            for (final LoadStateSubscribeC2S region : first) {
                if (overlaps(region, viewport)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean overlaps(final LoadStateSubscribeC2S a, final LoadStateSubscribeC2S b) {
            return a.minChunkX() <= b.maxChunkX() && a.maxChunkX() >= b.minChunkX()
                && a.minChunkZ() <= b.maxChunkZ() && a.maxChunkZ() >= b.minChunkZ();
        }

        TimingSnapshotS2C snapshot(final LoadStateSubscribeC2S viewport) {
            return snapshot(viewport, ChunkPresence.NONE);
        }

        TimingSnapshotS2C snapshot(final LoadStateSubscribeC2S viewport, final ChunkPresence loaded) {
            final var entries = new ArrayList<TimingSnapshotS2C.Entry>();
            for (long x = viewport.minChunkX(); x <= viewport.maxChunkX(); x++) {
                for (long z = viewport.minChunkZ(); z <= viewport.maxChunkZ(); z++) {
                    final int chunkX = (int) x;
                    final int chunkZ = (int) z;
                    // A chunk that entered the subscribed union mid-window has fewer than WINDOW
                    // observed ticks. Do not present its partial total as a low 20-tick average.
                    if (!regionsStable && !coveredAllWindow(chunkX, chunkZ)) continue;
                    final long key = pack(chunkX, chunkZ);
                    final boolean recorded = totals.containsKey(key);
                    if (!recorded && !loaded.isLoaded(chunkX, chunkZ)) continue;
                    final long total = recorded ? totals.get(key) : 0L;
                    final int nanos = (int) Math.min(Integer.MAX_VALUE, total / WINDOW);
                    entries.add(new TimingSnapshotS2C.Entry(chunkX, chunkZ, nanos));
                }
            }
            return new TimingSnapshotS2C(viewport.subscriptionId(), entries);
        }

        private static long pack(final int x, final int z) {
            return ((long) x << 32) | (z & 0xffffffffL);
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
