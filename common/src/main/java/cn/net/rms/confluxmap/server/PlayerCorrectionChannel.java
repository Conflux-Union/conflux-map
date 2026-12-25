package cn.net.rms.confluxmap.server;

import java.util.List;
import java.util.concurrent.Executor;

/**
 * Shared per-player correction scheduling state: the request/byte budget, the deduplicating tile
 * slot queue, delivery performance counters, and the newest message sender. Platform adapters
 * extend it with any extra queue their companion owns (Fabric's region request queue, Paper's
 * region slot queue).
 */
public class PlayerCorrectionChannel<K> {
    public final PlayerBudget budget;
    public final CorrectionSlotQueue<K> tiles;
    public final SyncPerformanceMonitor performance = new SyncPerformanceMonitor();
    public volatile MessageSender sender;

    public PlayerCorrectionChannel(final ServerConfig config, final Executor workers) {
        this.budget = new PlayerBudget(
            config.maxBytesPerSecondPerPlayer, config.minRequestIntervalMs
        );
        this.tiles = new CorrectionSlotQueue<>(config.maxPendingTilesPerPlayer, workers);
    }

    /** Drains completed tile responses while the byte budget allows. */
    public void drainTiles(final long nowNanos) {
        final MessageSender current = sender;
        if (current == null || tiles.isEmpty()) {
            return;
        }
        tiles.drain(budget, current::sendEncoded, performance, nowNanos);
    }

    public List<SyncPerformanceMonitor.LodSnapshot> performanceSnapshots() {
        return performance.snapshots();
    }
}
