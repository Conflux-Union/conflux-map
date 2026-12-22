package cn.net.rms.confluxmap.core.pyramid;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.tile.TileUpdate;

/**
 * Test seam for the scheduler mechanism: records the admission order the scheduler dispatches
 * and lets tests hold (latch), fault (abandon), or cheap-classify a node - the same seams
 * {@code PredictionTileServiceTest} drives against the production service.
 */
public final class FakeTileSource implements TileSource<TileKey> {
    private final AdmissionPolicy<TileKey> policy;
    private final Set<TileKey> served = new HashSet<>();
    private final Set<TileKey> cheapKeys = new HashSet<>();
    private final Set<TileKey> faultKeys = new HashSet<>();
    private final Map<TileKey, CountDownLatch> holds = new HashMap<>();
    private final Map<TileKey, java.util.ArrayDeque<CountDownLatch>> queuedHolds = new HashMap<>();
    private final List<TileKey> admittedOrder = new ArrayList<>();
    private final AtomicInteger admittedCount = new AtomicInteger();
    private final AtomicInteger returnedCount = new AtomicInteger();

    public FakeTileSource(final AdmissionPolicy<TileKey> policy) {
        this.policy = policy;
    }

    public void serve(final TileKey key) {
        synchronized (this) {
            served.add(key);
        }
    }

    public void makeCheap(final TileKey key) {
        cheapKeys.add(key);
    }

    /** Marks the key's composition to abandon: compose returns null and nothing uploads. */
    public void fault(final TileKey key) {
        faultKeys.add(key);
    }

    /** Registers a latch the composition of {@code key} blocks on until the test releases it. */
    public void hold(final TileKey key, final CountDownLatch latch) {
        synchronized (this) {
            holds.put(key, latch);
        }
    }

    /** Queues one latch for the next composition of {@code key}. */
    public void holdNext(final TileKey key, final CountDownLatch latch) {
        synchronized (this) {
            queuedHolds.computeIfAbsent(key, ignored -> new java.util.ArrayDeque<>()).addLast(latch);
        }
    }

    public boolean awaitReturned(final int count, final long timeoutMs) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (returnedCount.get() < count) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            Thread.sleep(5);
        }
        return true;
    }

    /** The keys whose compose has been entered, in dispatch order. */
    public synchronized List<TileKey> admittedOrder() {
        return new ArrayList<>(admittedOrder);
    }

    public int admittedCount() {
        return admittedCount.get();
    }

    /** Waits until {@code count} compositions have been entered, or the deadline passes. */
    public boolean awaitAdmitted(final int count, final long timeoutMs) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (admittedCount.get() < count) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            Thread.sleep(5);
        }
        return true;
    }

    @Override
    public boolean serves(final TileKey key) {
        synchronized (this) {
            return served.contains(key);
        }
    }

    @Override
    public boolean isCurrent(final TileNode<TileKey> node) {
        return true;
    }

    @Override
    public boolean cheapFor(final TileNode<TileKey> node) {
        return cheapKeys.contains(node.key);
    }

    @Override
    public TileUpdate compose(final TileNode<TileKey> node) {
        final CountDownLatch hold;
        synchronized (this) {
            final java.util.ArrayDeque<CountDownLatch> queued = queuedHolds.get(node.key);
            hold = queued != null && !queued.isEmpty()
                ? queued.pollFirst() : holds.get(node.key);
            admittedOrder.add(node.key);
        }
        admittedCount.incrementAndGet();
        if (hold != null) {
            try {
                hold.await();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                returnedCount.incrementAndGet();
                return null;
            }
        }
        returnedCount.incrementAndGet();
        return faultKeys.contains(node.key) ? null : TileUpdate.fullTile(node.key, new int[0]);
    }

    @Override
    public AdmissionPolicy<TileKey> admission() {
        return policy;
    }
}
