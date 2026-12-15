package cn.net.rms.confluxmap.mc.net;

import cn.net.rms.confluxmap.ConfluxMapMod;
import cn.net.rms.confluxmap.compat.MinecraftAccess;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.net.LoadStateSubscribeC2S;
import cn.net.rms.confluxmap.core.net.MapSyncCapability;
import cn.net.rms.confluxmap.core.net.TimingSnapshotS2C;
import cn.net.rms.confluxmap.core.net.TimingSubscribeC2S;
import cn.net.rms.confluxmap.server.ChunkTimingService;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import net.minecraft.client.MinecraftClient;
import net.minecraft.server.MinecraftServer;

/** A live map subscribes to one bounded square, with a small pan margin. */
public final class ChunkTimingClient {
    private final BooleanSupplier availabilityCheck;
    private final ToIntFunction<DimensionId> dimensionResolver;
    private final Predicate<LoadStateSubscribeC2S> sender;
    private final java.util.function.Supplier<Object> playerIdentity;
    private Object observedPlayer;
    private int nextId;
    private LoadStateSubscribeC2S current;
    private TimingSnapshotS2C snapshot;
    private boolean revoked;

    public ChunkTimingClient(final CompanionSession session, final ClientNetworking networking) {
        final UUID localViewer = UUID.randomUUID();
        this.availabilityCheck = () -> {
            final MinecraftServer server = localServer();
            if (server != null) {
                final var companion = ConfluxMapMod.companion();
                return companion != null && companion.hasLocalLoadStates(server);
            }
            return session.isActive() && session.supportsServer(MapSyncCapability.CHUNK_TIMINGS);
        };
        this.dimensionResolver = dimension -> {
            final MinecraftServer server = localServer();
            if (server == null) {
                return session.dimensionIndex(dimension);
            }
            final var companion = ConfluxMapMod.companion();
            return companion == null ? -1 : companion.localLoadStateDimension(server, dimension);
        };
        this.playerIdentity = () -> MinecraftClient.getInstance().player;
        this.sender = viewport -> {
            final MinecraftServer server = localServer();
            if (server == null) {
                return networking.sendMessage(new TimingSubscribeC2S(viewport)) >= 0;
            }
            final var companion = ConfluxMapMod.companion();
            if (companion == null || !companion.hasLocalLoadStates(server)) {
                return false;
            }
            try {
                server.execute(() -> companion.chunkTimings().subscribe(
                    server,
                    localViewer,
                    viewport,
                    () -> companion.hasLocalLoadStates(server),
                    result -> MinecraftClient.getInstance().execute(() -> {
                        if (localServer() == server) {
                            accept(result);
                        }
                    })
                ));
            } catch (final RuntimeException closing) {
                return false;
            }
            return true;
        };
    }

    /** Test seam that avoids touching {@link MinecraftClient} or the integrated server. */
    ChunkTimingClient(
        final BooleanSupplier availabilityCheck,
        final ToIntFunction<DimensionId> dimensionResolver,
        final Predicate<LoadStateSubscribeC2S> sender
    ) {
        this(availabilityCheck, dimensionResolver, sender, () -> null);
    }

    ChunkTimingClient(
        final BooleanSupplier availabilityCheck,
        final ToIntFunction<DimensionId> dimensionResolver,
        final Predicate<LoadStateSubscribeC2S> sender,
        final java.util.function.Supplier<Object> playerIdentity
    ) {
        this.availabilityCheck = availabilityCheck;
        this.dimensionResolver = dimensionResolver;
        this.sender = sender;
        this.playerIdentity = playerIdentity;
    }

    private static MinecraftServer localServer() {
        return (MinecraftServer) MinecraftAccess.singleplayerServerRef(MinecraftClient.getInstance());
    }

    public boolean available() {
        return !revoked && availabilityCheck.getAsBoolean();
    }

    public void update(final DimensionId dimension, final int x, final int z) {
        if (revoked) {
            return;
        }
        final Object player = playerIdentity.get();
        if (player != observedPlayer) {
            observedPlayer = player;
            if (current != null) {
                // A replaced player entity on the same dimension drops the old server viewer
                // without a permission revocation notice; resubscribe instead of staying frozen.
                reset();
            }
        }
        final int dim = dimensionResolver.applyAsInt(dimension);
        if (dim < 0) {
            deactivate();
            return;
        }
        final int radius = TimingSubscribeC2S.MAX_SIDE / 2;
        if (current != null && dim == current.dimIndex()
            && Math.abs(x - current.minChunkX() - radius) < 4
            && Math.abs(z - current.minChunkZ() - radius) < 4) {
            return;
        }
        final var viewport = new LoadStateSubscribeC2S(
            ++nextId, dim, true, x - radius, z - radius, x + radius - 1, z + radius - 1
        );
        if (sender.test(viewport)) {
            if (current == null || current.dimIndex() != dim) {
                snapshot = null;
            }
            current = viewport;
        }
    }

    void accept(final TimingSnapshotS2C result) {
        if (result.subscriptionId() == ChunkTimingService.REVOKED_SUBSCRIPTION_ID) {
            if (current != null) {
                revoked = true;
                reset();
            }
            return;
        }
        if (current != null && result.subscriptionId() == current.subscriptionId()) {
            snapshot = result;
        }
    }

    public TimingSnapshotS2C snapshot() {
        return snapshot;
    }

    public void deactivate() {
        if (current != null) {
            sender.test(LoadStateSubscribeC2S.cancel(current.subscriptionId()));
        }
        reset();
    }

    public void reset() {
        current = null;
        snapshot = null;
    }

    void resetOnDisconnect() {
        revoked = false;
        reset();
    }

    /** Session rotation/handshake: cancel the old subscription and allow fresh permission grants. */
    public void onSessionChanged() {
        deactivate();
        revoked = false;
    }

    /** New HELLO policy: the server cleared old subscriptions in handleHello; resubscribe lazily. */
    public void onHandshake() {
        reset();
        revoked = false;
    }
}
