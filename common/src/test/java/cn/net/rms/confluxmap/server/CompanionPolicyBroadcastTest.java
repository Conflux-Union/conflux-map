package cn.net.rms.confluxmap.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.net.CorrectionProfile;
import cn.net.rms.confluxmap.core.net.HelloPolicyS2C;
import cn.net.rms.confluxmap.core.net.MapSyncCapability;
import cn.net.rms.confluxmap.core.net.NegotiatedMapSync;
import cn.net.rms.confluxmap.core.net.PolicyUpdateS2C;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

final class CompanionPolicyBroadcastTest {
    private record Delivered(UUID playerId, NegotiatedMapSync session, PolicyUpdateS2C update) {
    }

    @Test
    void broadcastSkipsVanillaAndPreHandshakePlayersAndFiltersPerSessionCapabilities() {
        final UUID vanillaPlayer = UUID.randomUUID();
        final UUID preHandshakePlayer = UUID.randomUUID();
        final UUID fullSessionPlayer = UUID.randomUUID();
        final UUID limitedSessionPlayer = UUID.randomUUID();

        final NegotiatedMapSync fullSession = NegotiatedMapSync.server(
            CorrectionProfile.SOURCE_LIGHT_V2,
            NegotiatedMapSync.CorrectionMode.RESIDUAL,
            "",
            Map.of(
                MapSyncCapability.LOAD_STATE, 1,
                MapSyncCapability.MAP_INVALIDATION, 1,
                MapSyncCapability.REGION_CORRECTION, 1,
                MapSyncCapability.REGION_INVALIDATION, 1
            )
        );
        final NegotiatedMapSync limitedSession = NegotiatedMapSync.server(
            CorrectionProfile.SOURCE_LIGHT_V2,
            NegotiatedMapSync.CorrectionMode.DISABLED,
            "",
            Map.of()
        );

        final ServerConfig config = new ServerConfig();
        config.shareChunkLoadState = true;
        config.allowEntityRadar = false;
        config.maxTilesPerRequest = 32;
        final HelloPolicyS2C.Flags configuredFlags = CompanionPolicy.configuredFlags(config);
        final HelloPolicyS2C.Budgets budgets = CompanionPolicy.budgets(config);

        final List<Delivered> delivered = new ArrayList<>();
        CompanionPolicy.forEachNegotiatedPolicyUpdate(
            List.of(vanillaPlayer, fullSessionPlayer, preHandshakePlayer, limitedSessionPlayer),
            id -> id,
            Map.of(fullSessionPlayer, fullSession, limitedSessionPlayer, limitedSession),
            configuredFlags,
            budgets,
            (player, session, update) -> delivered.add(new Delivered(player, session, update))
        );

        assertEquals(2, delivered.size());

        assertEquals(fullSessionPlayer, delivered.get(0).playerId());
        assertSame(fullSession, delivered.get(0).session());
        assertTrue(delivered.get(0).update().flags().chunkLoadStateEnabled());
        assertTrue(delivered.get(0).update().flags().correctionsEnabled());
        assertTrue(delivered.get(0).update().flags().entityRadarForbidden());
        assertEquals(32, delivered.get(0).update().budgets().maxTilesPerReq());

        assertEquals(limitedSessionPlayer, delivered.get(1).playerId());
        assertSame(limitedSession, delivered.get(1).session());
        assertFalse(delivered.get(1).update().flags().chunkLoadStateEnabled());
        assertFalse(delivered.get(1).update().flags().correctionsEnabled());
        assertTrue(delivered.get(1).update().flags().entityRadarForbidden());
    }
}
