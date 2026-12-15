package cn.net.rms.confluxmap.server.shared;

import cn.net.rms.confluxmap.core.net.shared.CreateC2S;
import cn.net.rms.confluxmap.core.net.shared.DeleteC2S;
import cn.net.rms.confluxmap.core.net.shared.GroupCreateC2S;
import cn.net.rms.confluxmap.core.net.shared.GroupDeleteC2S;
import cn.net.rms.confluxmap.core.net.shared.GroupRenameC2S;
import cn.net.rms.confluxmap.core.net.shared.HelloC2S;
import cn.net.rms.confluxmap.core.net.shared.LockC2S;
import cn.net.rms.confluxmap.core.net.shared.MoveBatchC2S;
import cn.net.rms.confluxmap.core.net.shared.ResultS2C;
import cn.net.rms.confluxmap.core.net.shared.SetWaypointGroupC2S;
import cn.net.rms.confluxmap.core.net.shared.SharedWaypointMessage;
import cn.net.rms.confluxmap.core.net.shared.SharedWaypointProto;
import cn.net.rms.confluxmap.core.net.shared.SnapshotS2C;
import cn.net.rms.confluxmap.core.net.shared.StatusS2C;
import cn.net.rms.confluxmap.core.net.shared.SubscribeC2S;
import cn.net.rms.confluxmap.core.net.shared.UpdateC2S;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Minecraft-free shared-waypoint protocol state machine.
 *
 * <p>The Fabric adapter invokes this class on the server thread. A connection is eligible for
 * snapshots or deltas only after a compatible {@link HelloC2S}; subscriptions and malformed
 * strikes are connection state, while mutation idempotency remains owned by the longer-lived
 * {@link SharedWaypointService}.
 */
public final class SharedWaypointSessionHandler {
    public static final int MAX_TRACKED_SESSIONS = 2_048;
    public static final int MAX_MALFORMED_STRIKES = 3;
    public static final int CONTROL_REQUEST_BURST = 8;
    public static final int CONTROL_REQUESTS_PER_MINUTE = 60;

    /** Current player properties. Operator status is deliberately supplied for every request. */
    public record Peer(UUID id, String name, boolean operator) {
        public Peer {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
        }
    }

    /** Current world capability. {@code enabled} is the effective flag, not only configuration. */
    public record Environment(
        boolean enabled,
        String worldId,
        int maxWorld,
        int maxPlayer,
        SharedWaypointService service
    ) {
        public Environment {
            Objects.requireNonNull(worldId, "worldId");
            if (maxWorld < 1 || maxWorld > SharedWaypointProto.MAX_SNAPSHOT_WAYPOINTS
                || maxPlayer < 1 || maxPlayer > maxWorld) {
                throw new IllegalArgumentException("invalid shared-waypoint quotas");
            }
            if (enabled && service == null) {
                throw new IllegalArgumentException("enabled shared waypoints require a service");
            }
        }

        long revision() {
            return service == null ? 0L : service.snapshot().revision();
        }
    }

    /** Direct replies plus the applied state deltas broadcast to subscribed peers. */
    public record Dispatch(List<SharedWaypointMessage> direct, List<SharedWaypointMessage> broadcasts) {
        public Dispatch {
            direct = List.copyOf(Objects.requireNonNull(direct, "direct"));
            broadcasts = broadcasts == null ? List.of() : List.copyOf(broadcasts);
        }

        static Dispatch direct(final SharedWaypointMessage message) {
            return new Dispatch(List.of(message), null);
        }

        static Dispatch none() {
            return new Dispatch(List.of(), null);
        }
    }

    public record MalformedOutcome(int strikes, boolean muted, boolean newlyMuted) {
    }

    private static final class Session {
        private final SessionTokenBucket controlRequests;
        private boolean compatible;
        private int negotiatedMinor = -1;
        private boolean subscribed;
        private boolean operator;
        private int malformedStrikes;
        private boolean muted;

        private Session(final long nowEpochMs) {
            controlRequests = new SessionTokenBucket(
                CONTROL_REQUEST_BURST,
                CONTROL_REQUESTS_PER_MINUTE,
                nowEpochMs
            );
        }
    }

    /**
     * A decoded mutation request. Every reply echoes {@code operationId}; the disabled reply is
     * the same for every kind, so only the enabled one is request-specific.
     */
    private record MutationRequest(UUID operationId, Function<Session, Dispatch> enabledReply) {

        /** Wraps a service call so its result is mapped with the session's negotiated wire minor. */
        private static MutationRequest of(
            final UUID operationId,
            final Supplier<SharedWaypointService.MutationResult> call
        ) {
            return new MutationRequest(operationId, session -> mutation(session, call.get()));
        }
    }

    @FunctionalInterface
    private interface MutationDecoder {
        MutationRequest decode(SharedWaypointMessage message, Peer peer, Environment environment);
    }

    // Exact message classes keep unsupported message kinds out of the disabled reply path.
    private static final Map<Class<? extends SharedWaypointMessage>, MutationDecoder> MUTATIONS = Map.of(
        CreateC2S.class, (message, peer, environment) -> {
            final CreateC2S create = (CreateC2S) message;
            return MutationRequest.of(
                create.operationId(),
                () -> environment.service().create(
                    actor(peer),
                    new SharedWaypointService.CreateRequest(
                        create.operationId(), create.expectedRevision(), create.name(), create.dimensionId(),
                        create.x(), create.y(), create.z(), create.color(), create.type(),
                        create.iconItemId(), create.markerLabel(), create.groupId()
                    )
                )
            );
        },
        DeleteC2S.class, (message, peer, environment) -> {
            final DeleteC2S delete = (DeleteC2S) message;
            return MutationRequest.of(
                delete.operationId(),
                () -> environment.service().delete(
                    actor(peer),
                    new SharedWaypointService.DeleteRequest(
                        delete.operationId(), delete.expectedRevision(), delete.id()
                    )
                )
            );
        },
        UpdateC2S.class, (message, peer, environment) -> {
            final UpdateC2S update = (UpdateC2S) message;
            return MutationRequest.of(
                update.operationId(),
                () -> environment.service().update(
                    actor(peer),
                    new SharedWaypointService.UpdateRequest(
                        update.operationId(), update.expectedRevision(), update.id(), update.name(),
                        update.dimensionId(), update.x(), update.y(), update.z(), update.color(), update.type(),
                        update.iconItemId(), update.markerLabel(), update.groupId(), update.groupSpecified()
                    )
                )
            );
        },
        GroupCreateC2S.class, (message, peer, environment) -> {
            final GroupCreateC2S groupCreate = (GroupCreateC2S) message;
            return MutationRequest.of(
                groupCreate.operationId(),
                () -> environment.service().createGroup(
                    actor(peer),
                    new SharedWaypointService.GroupCreateRequest(
                        groupCreate.operationId(), groupCreate.expectedRevision(), groupCreate.name()
                    )
                )
            );
        },
        GroupRenameC2S.class, (message, peer, environment) -> {
            final GroupRenameC2S groupRename = (GroupRenameC2S) message;
            return MutationRequest.of(
                groupRename.operationId(),
                () -> environment.service().renameGroup(
                    actor(peer),
                    new SharedWaypointService.GroupRenameRequest(
                        groupRename.operationId(), groupRename.expectedRevision(),
                        groupRename.groupId(), groupRename.name()
                    )
                )
            );
        },
        GroupDeleteC2S.class, (message, peer, environment) -> {
            final GroupDeleteC2S groupDelete = (GroupDeleteC2S) message;
            return MutationRequest.of(
                groupDelete.operationId(),
                () -> environment.service().deleteGroup(
                    actor(peer),
                    new SharedWaypointService.GroupDeleteRequest(
                        groupDelete.operationId(), groupDelete.expectedRevision(), groupDelete.groupId()
                    )
                )
            );
        },
        SetWaypointGroupC2S.class, (message, peer, environment) -> {
            final SetWaypointGroupC2S setGroup = (SetWaypointGroupC2S) message;
            return MutationRequest.of(
                setGroup.operationId(),
                () -> environment.service().setWaypointGroup(
                    actor(peer),
                    new SharedWaypointService.SetGroupRequest(
                        setGroup.operationId(), setGroup.expectedRevision(),
                        setGroup.waypointId(), setGroup.groupId()
                    )
                )
            );
        },
        MoveBatchC2S.class, (message, peer, environment) -> {
            final MoveBatchC2S moveBatch = (MoveBatchC2S) message;
            return MutationRequest.of(
                moveBatch.operationId(),
                () -> environment.service().moveBatch(
                    actor(peer),
                    new SharedWaypointService.MoveBatchRequest(
                        moveBatch.operationId(), moveBatch.expectedRevision(),
                        moveBatch.entries().stream()
                            .map(entry -> new SharedWaypointService.MoveBatchRequest.Entry(
                                entry.waypointId(), entry.expectedWaypointRevision(), entry.groupId()
                            ))
                            .toList()
                    )
                )
            );
        },
        LockC2S.class, (message, peer, environment) -> {
            final LockC2S lock = (LockC2S) message;
            return new MutationRequest(lock.operationId(), session -> Dispatch.direct(new ResultS2C(
                lock.operationId(),
                SharedWaypointProto.RESULT_STATUS_REJECTED,
                SharedWaypointProto.RESULT_ERROR_INVALID_REQUEST
            )));
        }
    );

    private final Map<UUID, Session> sessions = new LinkedHashMap<>();
    private final Clock clock;

    public SharedWaypointSessionHandler() {
        this(Clock.systemUTC());
    }

    SharedWaypointSessionHandler(final Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public synchronized Dispatch handle(
        final Peer peer,
        final SharedWaypointMessage message,
        final Environment environment
    ) {
        Objects.requireNonNull(peer, "peer");
        Objects.requireNonNull(message, "message");
        Objects.requireNonNull(environment, "environment");

        if (message instanceof final HelloC2S hello) {
            return handleHello(peer, hello, environment);
        }
        final Session session = sessions.get(peer.id());
        if (session == null || !session.compatible || session.muted) {
            return Dispatch.none();
        }
        if (message instanceof SubscribeC2S) {
            return handleSubscribe(session, peer, environment);
        }
        final MutationDecoder decoder = MUTATIONS.get(message.getClass());
        if (decoder == null) {
            return Dispatch.none();
        }
        final MutationRequest request = decoder.decode(message, peer, environment);
        if (!environment.enabled()) {
            return disabled(session, request.operationId(), peer, environment);
        }
        return request.enabledReply().apply(session);
    }

    /** Saturating strike accounting; no untrusted packet can grow state beyond the session cap. */
    public synchronized MalformedOutcome recordMalformed(final UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        final Session session = session(playerId);
        if (session == null) {
            return new MalformedOutcome(MAX_MALFORMED_STRIKES, true, false);
        }
        final boolean wasMuted = session.muted;
        session.malformedStrikes = Math.min(MAX_MALFORMED_STRIKES, session.malformedStrikes + 1);
        session.muted = session.malformedStrikes >= MAX_MALFORMED_STRIKES;
        return new MalformedOutcome(
            session.malformedStrikes,
            session.muted,
            !wasMuted && session.muted
        );
    }

    public synchronized boolean isCompatible(final UUID playerId) {
        final Session session = sessions.get(playerId);
        return session != null && session.compatible && !session.muted;
    }

    public synchronized boolean isMuted(final UUID playerId) {
        final Session session = sessions.get(playerId);
        return session != null && session.muted;
    }

    public synchronized boolean isSubscribed(final UUID playerId) {
        final Session session = sessions.get(playerId);
        return session != null && session.compatible && session.subscribed && !session.muted;
    }

    /** Returns this peer's selected wire minor, or the legacy shape before a compatible hello. */
    public synchronized int negotiatedMinor(final UUID playerId) {
        final Session session = sessions.get(playerId);
        return session != null && session.compatible && !session.muted
            ? session.negotiatedMinor
            : 0;
    }

    /** Records and reports a live permission change for an established compatible session. */
    public synchronized boolean updateOperator(final Peer peer) {
        Objects.requireNonNull(peer, "peer");
        final Session session = sessions.get(peer.id());
        if (session == null || !session.compatible || session.muted
            || session.operator == peer.operator()) {
            return false;
        }
        session.operator = peer.operator();
        return true;
    }

    /** A disable transition invalidates every subscription; re-enable requires a fresh subscribe. */
    public synchronized void clearSubscriptions() {
        for (final Session session : sessions.values()) {
            session.subscribed = false;
        }
    }

    public synchronized void disconnect(final UUID playerId) {
        sessions.remove(Objects.requireNonNull(playerId, "playerId"));
    }

    public synchronized void clear() {
        sessions.clear();
    }

    synchronized int trackedSessionCount() {
        return sessions.size();
    }

    public synchronized StatusS2C status(final Peer peer, final Environment environment) {
        final Session session = sessions.get(peer.id());
        if (session != null) {
            session.operator = peer.operator();
        }
        final int negotiatedMinor = session != null && session.compatible
            ? session.negotiatedMinor
            : SharedWaypointProto.PROTO_MINOR;
        return buildStatus(peer, environment, true, negotiatedMinor);
    }

    private Session session(final UUID playerId) {
        final Session existing = sessions.get(playerId);
        if (existing != null) {
            return existing;
        }
        if (sessions.size() >= MAX_TRACKED_SESSIONS) {
            return null;
        }
        final Session created = new Session(clock.millis());
        sessions.put(playerId, created);
        return created;
    }

    private static StatusS2C buildStatus(
        final Peer peer,
        final Environment environment,
        final boolean supported,
        final int negotiatedMinor
    ) {
        return new StatusS2C(
            SharedWaypointProto.PROTO_MAJOR,
            Math.max(0, negotiatedMinor),
            supported,
            supported && environment.enabled(),
            peer.operator(),
            environment.worldId(),
            environment.revision(),
            environment.maxWorld(),
            environment.maxPlayer(),
            environment.service() != null
                && environment.service().accessPolicy() == SharedWaypointService.AccessPolicy.OWNER_MANAGED
        );
    }

    /** Hello stage: the only message that creates a session, and where the wire minor is negotiated. */
    private Dispatch handleHello(final Peer peer, final HelloC2S hello, final Environment environment) {
        final Session session = session(peer.id());
        if (session == null || session.muted || !session.controlRequests.tryConsume(clock.millis())) {
            return Dispatch.none();
        }
        session.subscribed = false;
        session.compatible = hello.major() == SharedWaypointProto.PROTO_MAJOR && hello.minor() >= 0;
        session.negotiatedMinor = hello.minor() < 0
            ? 0
            : Math.min(hello.minor(), SharedWaypointProto.PROTO_MINOR);
        session.operator = peer.operator();
        return Dispatch.direct(buildStatus(peer, environment, session.compatible, session.negotiatedMinor));
    }

    /** Subscribe stage: a snapshot while enabled, otherwise an unsubscribed status reply. */
    private Dispatch handleSubscribe(
        final Session session,
        final Peer peer,
        final Environment environment
    ) {
        // Snapshot construction is bounded independently from mutation throttling.
        if (!session.controlRequests.tryConsume(clock.millis())) {
            return Dispatch.none();
        }
        session.operator = peer.operator();
        if (!environment.enabled()) {
            session.subscribed = false;
            return Dispatch.direct(buildStatus(peer, environment, true, session.negotiatedMinor));
        }
        session.subscribed = true;
        final SharedWaypointStore.Snapshot snapshot = environment.service().snapshot();
        return Dispatch.direct(new SnapshotS2C(
            snapshot.revision(), peer.operator(), snapshot.waypoints(), snapshot.groups()
        ));
    }

    private Dispatch disabled(
        final Session session,
        final UUID operationId,
        final Peer peer,
        final Environment environment
    ) {
        if (!session.controlRequests.tryConsume(clock.millis())) {
            return Dispatch.direct(new ResultS2C(
                operationId,
                SharedWaypointProto.RESULT_STATUS_REJECTED,
                SharedWaypointProto.RESULT_ERROR_RATE_LIMITED
            ));
        }
        session.operator = peer.operator();
        return new Dispatch(
            List.of(
                new ResultS2C(
                    operationId,
                    SharedWaypointProto.RESULT_STATUS_REJECTED,
                    SharedWaypointProto.RESULT_ERROR_DISABLED
                ),
                buildStatus(peer, environment, true, session.negotiatedMinor)
            ),
            null
        );
    }

    private static SharedWaypointService.Actor actor(final Peer peer) {
        return new SharedWaypointService.Actor(peer.id(), peer.name(), peer.operator());
    }

    private static Dispatch mutation(
        final Session session,
        final SharedWaypointService.MutationResult mutation
    ) {
        final ResultS2C result = new ResultS2C(
            mutation.operationId(),
            SharedWaypointWire.statusCode(mutation.status()),
            SharedWaypointWire.errorCode(mutation.error(), session.negotiatedMinor)
        );
        return new Dispatch(List.of(result), SharedWaypointWire.deltaMessages(mutation));
    }

    /** Kept for the Fabric and Paper adapters; the mapping itself lives in {@link SharedWaypointWire}. */
    public static List<SharedWaypointMessage> deltaMessages(
        final SharedWaypointService.MutationResult mutation
    ) {
        return SharedWaypointWire.deltaMessages(mutation);
    }
}
