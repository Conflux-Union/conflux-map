package cn.net.rms.confluxmap.mc.net;

import cn.net.rms.confluxmap.ConfluxMapMod;
import cn.net.rms.confluxmap.compat.MinecraftAccess;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.net.LoadStateSubscribeC2S;
import cn.net.rms.confluxmap.core.net.MapSyncCapability;
import cn.net.rms.confluxmap.core.net.TimingSnapshotS2C;
import cn.net.rms.confluxmap.core.net.TimingSubscribeC2S;
import java.util.UUID;
import net.minecraft.client.MinecraftClient;
import net.minecraft.server.MinecraftServer;

/** A live map subscribes to one bounded square, with a small pan margin. */
public final class ChunkTimingClient {
    private final CompanionSession session;
    private final ClientNetworking networking;
    private final UUID localViewer = UUID.randomUUID();
    private int nextId;
    private LoadStateSubscribeC2S current;
    private TimingSnapshotS2C snapshot;
    private long receivedAt;

    ChunkTimingClient(final CompanionSession session, final ClientNetworking networking) {
        this.session = session;
        this.networking = networking;
    }

    private static MinecraftServer localServer() {
        return (MinecraftServer) MinecraftAccess.singleplayerServerRef(MinecraftClient.getInstance());
    }

    public boolean available() {
        final MinecraftServer server = localServer();
        if (server != null) {
            return ConfluxMapMod.companion() != null && ConfluxMapMod.companion().hasLocalLoadStates(server);
        }
        return session.isActive() && session.supportsServer(MapSyncCapability.CHUNK_TIMINGS);
    }

    public void update(final DimensionId dimension, final int x, final int z) {
        final MinecraftServer server = localServer();
        final var companion = server == null ? null : ConfluxMapMod.companion();
        final int dim = server == null ? remoteIndex(dimension)
            : companion == null ? -1 : companion.localLoadStateDimension(server, dimension);
        if (dim < 0) {
            deactivate();
            return;
        }
        final int radius = TimingSubscribeC2S.MAX_SIDE / 2;
        if (current != null && dim == current.dimIndex()
            && Math.abs(x - current.minChunkX() - radius) < 4
            && Math.abs(z - current.minChunkZ() - radius) < 4) return;
        final var viewport = new LoadStateSubscribeC2S(++nextId, dim, true,
            x - radius, z - radius, x + radius - 1, z + radius - 1);
        if (send(viewport)) {
            if (current == null || current.dimIndex() != dim) snapshot = null;
            current = viewport;
        }
    }

    private int remoteIndex(final DimensionId dimension) {
        if (session.policy() == null) return -1;
        final var dims = session.policy().dims();
        for (int i = 0; i < dims.size(); i++) {
            if (dims.get(i).dimId().equals(dimension.toString())) return i;
        }
        return -1;
    }

    private boolean send(final LoadStateSubscribeC2S viewport) {
        final MinecraftServer server = localServer();
        if (server == null) return networking.sendMessage(new TimingSubscribeC2S(viewport)) >= 0;
        final var companion = ConfluxMapMod.companion();
        if (companion == null || !companion.hasLocalLoadStates(server)) return false;
        server.execute(() -> companion.chunkTimings().subscribe(server, localViewer, viewport,
            () -> companion.hasLocalLoadStates(server),
            result -> MinecraftClient.getInstance().execute(() -> {
                if (localServer() == server) accept(result);
            })));
        return true;
    }

    void accept(final TimingSnapshotS2C result) {
        if (current != null && result.subscriptionId() == current.subscriptionId()) {
            snapshot = result;
            receivedAt = System.nanoTime();
        }
    }

    public TimingSnapshotS2C snapshot() {
        return System.nanoTime() - receivedAt < 5_000_000_000L ? snapshot : null;
    }

    public void deactivate() {
        if (current != null) send(LoadStateSubscribeC2S.cancel(current.subscriptionId()));
        reset();
    }

    void reset() {
        current = null;
        snapshot = null;
    }
}
