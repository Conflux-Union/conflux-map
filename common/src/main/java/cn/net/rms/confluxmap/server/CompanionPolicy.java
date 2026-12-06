package cn.net.rms.confluxmap.server;

import cn.net.rms.confluxmap.core.net.FeatureRestrictionsS2C;
import cn.net.rms.confluxmap.core.net.HelloPolicyS2C;
import cn.net.rms.confluxmap.core.net.MapSyncCapability;
import cn.net.rms.confluxmap.core.net.NegotiatedMapSync;
import cn.net.rms.confluxmap.core.net.PolicyUpdateS2C;
import cn.net.rms.confluxmap.core.net.Proto;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/** Platform-neutral policy projection shared by the Fabric and Paper transports. */
public final class CompanionPolicy {
    private CompanionPolicy() {
    }

    /**
     * Client feature restrictions for the handshake. Returns {@link FeatureRestrictionsS2C#isEmpty()
     * empty} unless the companion is enabled and at least one surface is forbidden, so default
     * configurations never send the frame and older clients never see it.
     */
    public static FeatureRestrictionsS2C configuredRestrictions(final ServerConfig config) {
        return new FeatureRestrictionsS2C(
            config.enabled && !config.allowMinimap,
            config.enabled && !config.allowWorldMap,
            config.enabled && !config.allowWaypoints,
            config.enabled && !config.allowPrediction,
            config.restrictionMessage
        );
    }

    public static HelloPolicyS2C.Budgets budgets(final ServerConfig config) {
        return new HelloPolicyS2C.Budgets(
            config.maxBytesPerSecondPerPlayer, config.maxTilesPerRequest,
            config.minRequestIntervalMs, Proto.DEFAULT_MAX_PATCH_LOD
        );
    }

    public static HelloPolicyS2C.Flags configuredFlags(final ServerConfig config) {
        final boolean sharedSeedPolicy = config.enabled && config.shareSeed;
        return new HelloPolicyS2C.Flags(
            sharedSeedPolicy,
            config.enabled && config.shareCorrections,
            sharedSeedPolicy && !config.allowBiomeMap,
            config.enabled && config.shareChunkLoadState,
            config.enabled && !config.allowEntityRadar,
            config.enabled && config.shareCorrections,
            config.enabled && config.shareCorrections,
            sharedSeedPolicy && !config.allowStructureSearch
        );
    }

    public static HelloPolicyS2C.Flags compatibleFlags(
        final HelloPolicyS2C.Flags configured,
        final NegotiatedMapSync session
    ) {
        final boolean corrections = configured.correctionsEnabled()
            && session.correctionsEnabled();
        return new HelloPolicyS2C.Flags(
            configured.seedGranted(),
            corrections,
            configured.biomeMapForbidden(),
            configured.chunkLoadStateEnabled()
                && session.supports(MapSyncCapability.LOAD_STATE),
            configured.entityRadarForbidden(),
            corrections && configured.correctionInvalidationEnabled()
                && session.supports(MapSyncCapability.MAP_INVALIDATION),
            corrections && configured.chunkRangeCorrectionEnabled()
                && session.supports(MapSyncCapability.REGION_CORRECTION)
                && session.supports(MapSyncCapability.REGION_INVALIDATION),
            configured.structureSearchForbidden()
        );
    }

    /** Callback delivering a session-scoped live policy update to one negotiated player. */
    @FunctionalInterface
    public interface PolicyRecipient<P> {
        void send(P player, NegotiatedMapSync session, PolicyUpdateS2C update);
    }

    /**
     * Dispatches a capability-filtered {@link PolicyUpdateS2C} only to players with a negotiated
     * map-sync session in {@code sessions}, skipping vanilla and pre-handshake connections.
     */
    public static <P> void forEachNegotiatedPolicyUpdate(
        final Iterable<P> players,
        final Function<P, UUID> idOf,
        final Map<UUID, NegotiatedMapSync> sessions,
        final HelloPolicyS2C.Flags configuredFlags,
        final HelloPolicyS2C.Budgets budgets,
        final PolicyRecipient<P> recipient
    ) {
        for (final P player : players) {
            final NegotiatedMapSync session = sessions.get(idOf.apply(player));
            if (session != null) {
                recipient.send(
                    player,
                    session,
                    new PolicyUpdateS2C(compatibleFlags(configuredFlags, session), budgets)
                );
            }
        }
    }
}
