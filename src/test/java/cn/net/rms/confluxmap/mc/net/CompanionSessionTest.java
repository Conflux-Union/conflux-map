package cn.net.rms.confluxmap.mc.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.net.CorrectionProfile;
import cn.net.rms.confluxmap.core.net.FeatureRestrictionsS2C;
import cn.net.rms.confluxmap.core.net.HelloPolicyS2C;
import cn.net.rms.confluxmap.core.net.MapCompatibilityS2C;
import cn.net.rms.confluxmap.core.net.MapSyncCompatibility;
import cn.net.rms.confluxmap.core.net.MsgCodec;
import cn.net.rms.confluxmap.core.net.PatchCodec;
import cn.net.rms.confluxmap.core.net.ChunkPatchCodec;
import cn.net.rms.confluxmap.core.net.Proto;
import cn.net.rms.confluxmap.core.net.ProtoException;
import cn.net.rms.confluxmap.core.net.ServerInstanceS2C;
import cn.net.rms.confluxmap.core.net.ServerViewDistanceS2C;
import cn.net.rms.confluxmap.nativepredict.PredictorVersion;
import java.util.List;
import org.junit.jupiter.api.Test;

class CompanionSessionTest {
    private static final String SHARED_WORLD = "11111111-2222-3333-4444-555555555555";
    private static final String SURVIVAL_INSTANCE = "aaaaaaaa-0000-0000-0000-000000000000";
    private static final String MIRROR_INSTANCE = "bbbbbbbb-0000-0000-0000-000000000000";

    @Test
    void featureRestrictionsOnlyApplyToActiveSessions() throws ProtoException {
        final CompanionSession session = new CompanionSession();
        assertTrue(session.minimapAllowed());
        assertTrue(session.worldMapAllowed());
        assertTrue(session.waypointsAllowed());
        assertTrue(session.predictionAllowed());

        session.onHelloSent();
        session.onFeatureRestrictions((FeatureRestrictionsS2C) session.decodeInbound(MsgCodec.encode(
            new FeatureRestrictionsS2C(true, true, true, true, "Server rules")
        )));
        assertEquals("", session.restrictionMessage());
        // HELLO_POLICY has not activated the session yet, so the historical behavior holds.
        assertTrue(session.minimapAllowed());
        assertTrue(session.worldMapAllowed());
        assertTrue(session.waypointsAllowed());
        assertTrue(session.predictionAllowed());

        session.onPolicy(policyWithCorrections(false));
        assertFalse(session.minimapAllowed());
        assertFalse(session.worldMapAllowed());
        assertFalse(session.waypointsAllowed());
        assertFalse(session.predictionAllowed());
        assertEquals("Server rules", session.restrictionMessage());

        session.reset();
        assertEquals("", session.restrictionMessage());
        assertTrue(session.minimapAllowed());
        assertTrue(session.worldMapAllowed());
        assertTrue(session.waypointsAllowed());
        assertTrue(session.predictionAllowed());
    }

    @Test
    void liveServerEditsCanAddAndRemoveRestrictionsWithoutRejoining() throws ProtoException {
        final CompanionSession session = new CompanionSession();
        session.onHelloSent();
        session.onPolicy(policyWithCorrections(false));
        session.onFeatureRestrictions((FeatureRestrictionsS2C) session.decodeInbound(MsgCodec.encode(
            new FeatureRestrictionsS2C(true, false, true, false, "Local rules")
        )));
        assertFalse(session.minimapAllowed());
        assertTrue(session.worldMapAllowed());
        assertFalse(session.waypointsAllowed());
        assertEquals("Local rules", session.restrictionMessage());
        session.onFeatureRestrictions((FeatureRestrictionsS2C) session.decodeInbound(
            MsgCodec.encode(FeatureRestrictionsS2C.none())));
        assertTrue(session.minimapAllowed());
        assertTrue(session.waypointsAllowed());
        assertEquals("", session.restrictionMessage());
    }

    @Test
    void absentFeatureRestrictionsKeepEverythingAllowed() {
        final CompanionSession session = new CompanionSession();
        session.onHelloSent();
        session.onPolicy(policyWithCorrections(false));

        assertTrue(session.minimapAllowed());
        assertTrue(session.worldMapAllowed());
        assertTrue(session.waypointsAllowed());
        assertTrue(session.predictionAllowed());
    }

    @Test
    void explicitCompatibilitySelectsResidualOrAbsoluteBeforePolicy() {
        final CompanionSession residual = new CompanionSession();
        residual.onHelloSent();
        residual.onSelection(compatibility(MapCompatibilityS2C.MODE_RESIDUAL));
        residual.onPolicy(policyWithCorrections(true));
        assertEquals(MapSyncCompatibility.ClientMode.OPTIMAL_RESIDUAL, residual.mapSyncMode());
        assertTrue(residual.policy().flags().correctionsEnabled());

        final CompanionSession absolute = new CompanionSession();
        absolute.onHelloSent();
        absolute.onSelection(compatibility(MapCompatibilityS2C.MODE_ABSOLUTE));
        absolute.onPolicy(policyWithCorrections(true));
        assertEquals(MapSyncCompatibility.ClientMode.COMPATIBLE_ABSOLUTE, absolute.mapSyncMode());
        assertTrue(absolute.policy().flags().correctionsEnabled());
        assertEquals(CorrectionProfile.OVERLAY_V4, residual.mapSyncCorrectionProfile());
        assertEquals(CorrectionProfile.OVERLAY_V4, absolute.mapSyncCorrectionProfile());
    }

    @Test
    void serverViewDistanceIsIndependentFromClientSettings() {
        final CompanionSession session = new CompanionSession();
        session.onHelloSent();
        session.onServerViewDistance(new ServerViewDistanceS2C(12));
        session.onSelection(compatibility(MapCompatibilityS2C.MODE_RESIDUAL));
        session.onPolicy(policyWithCorrections(true));

        assertEquals(12, session.serverViewDistance());
    }

    @Test
    void releasedFallbackUsesLegacyRegionRevisionProfile() {
        final CompanionSession session = new CompanionSession();
        session.onHelloSent();
        session.onPolicy(policyWithCorrections(true));

        assertEquals(CorrectionProfile.LEGACY_V1, session.mapSyncCorrectionProfile());
    }

    @Test
    void compatibilitySelectionIsFrozenWhenThePolicyActivatesTheSession() {
        final CompanionSession session = new CompanionSession();
        session.onHelloSent();
        session.onSelection(compatibility(MapCompatibilityS2C.MODE_RESIDUAL));
        session.onPolicy(policyWithCorrections(true));

        session.onSelection(new MapCompatibilityS2C(
            MapSyncCompatibility.NEGOTIATION_VERSION,
            "future",
            Proto.PROTO_MAJOR,
            Proto.PROTO_MINOR,
            PatchCodec.FORMAT_VERSION,
            ChunkPatchCodec.FORMAT_VERSION,
            "cb:future|shim:10|base:15",
            MapCompatibilityS2C.MODE_RESIDUAL,
            MapCompatibilityS2C.REASON_NONE
        ));

        assertEquals(PredictorVersion.full(), session.mapSyncBaselineProfile());
    }

    @Test
    void explicitResidualIsRejectedWhenItsBaselineCannotBeReproduced() {
        final CompanionSession session = new CompanionSession();
        session.onHelloSent();
        session.onSelection(new MapCompatibilityS2C(
            MapSyncCompatibility.NEGOTIATION_VERSION,
            "future",
            Proto.PROTO_MAJOR,
            Proto.PROTO_MINOR,
            PatchCodec.FORMAT_VERSION,
            ChunkPatchCodec.FORMAT_VERSION,
            "cb:future|shim:10|base:15",
            MapCompatibilityS2C.MODE_RESIDUAL,
            MapCompatibilityS2C.REASON_NONE
        ));
        session.onPolicy(policyWithCorrections(true));

        assertEquals(MapSyncCompatibility.ClientMode.INCOMPATIBLE, session.mapSyncMode());
        assertFalse(session.policy().flags().correctionsEnabled());
    }

    @Test
    void explicitNoCommonWireKeepsTheIncompatibleReasonWhenPolicyMasksCorrections() {
        final CompanionSession session = new CompanionSession();
        session.onHelloSent();
        session.onSelection(compatibility(MapCompatibilityS2C.MODE_DISABLED));
        session.onPolicy(new HelloPolicyS2C(
            new HelloPolicyS2C.Flags(false, false, false, false),
            "11111111-2222-3333-4444-555555555555",
            "1.17.1",
            new HelloPolicyS2C.Budgets(65_536, 8, 300, 2),
            List.of()
        ));

        assertEquals(MapSyncCompatibility.ClientMode.INCOMPATIBLE, session.mapSyncMode());
        assertEquals(
            "confluxmap.screen.config.prediction.sync_incompatible_server",
            session.mapCorrectionDisabledReasonKey()
        );
    }

    @Test
    void compatibleSelectionReportsServerDisabledWhenPolicyTurnsCorrectionsOff() {
        final CompanionSession session = new CompanionSession();
        session.onHelloSent();
        session.onSelection(compatibility(MapCompatibilityS2C.MODE_RESIDUAL));
        session.onPolicy(new HelloPolicyS2C(
            new HelloPolicyS2C.Flags(false, false, false, false),
            "11111111-2222-3333-4444-555555555555",
            "1.17.1",
            new HelloPolicyS2C.Budgets(65_536, 8, 300, 2),
            List.of()
        ));

        assertEquals(MapSyncCompatibility.ClientMode.SERVER_DISABLED, session.mapSyncMode());
        assertEquals(
            "confluxmap.screen.config.prediction.sync_disabled_by_server",
            session.mapCorrectionDisabledReasonKey()
        );
    }

    @Test
    void releasedPolicyFingerprintIsRejectedWhenItsBaselineCannotBeReproduced() {
        final CompanionSession session = new CompanionSession();
        session.onHelloSent();
        session.onPolicy(policyWithCorrections(true));

        assertEquals(MapSyncCompatibility.ClientMode.INCOMPATIBLE, session.mapSyncMode());
        assertFalse(session.policy().flags().correctionsEnabled());
    }

    @Test
    void unknownOlderCorrectionProtocolIsLocallyDisabledWithoutDroppingCompanion() {
        final CompanionSession session = new CompanionSession();
        session.onHelloSent();
        session.onPolicy(policyWithCorrections(false));

        assertTrue(session.isActive());
        assertEquals(MapSyncCompatibility.ClientMode.INCOMPATIBLE, session.mapSyncMode());
        assertFalse(session.policy().flags().correctionsEnabled());
        assertEquals(
            "confluxmap.screen.config.prediction.sync_incompatible_server",
            session.mapCorrectionDisabledReasonKey()
        );
    }

    @Test
    void multiplayerIdentityWaitsForAnOutstandingHandshake() {
        final CompanionSession session = new CompanionSession();
        assertEquals(WorldIdentity.multiplayer("example.net"), session.resolveWorldIdentity("example.net").orElseThrow());

        session.onHelloSent();
        assertTrue(session.resolveWorldIdentity("example.net").isEmpty());

        session.onPolicy(policy("11111111-2222-3333-4444-555555555555"));
        assertEquals(
            WorldIdentity.companionMultiplayer("example.net", "11111111-2222-3333-4444-555555555555"),
            session.resolveWorldIdentity("example.net").orElseThrow()
        );
    }

    @Test
    void handshakeTimeoutReleasesTheAddressFallback() {
        final CompanionSession session = new CompanionSession();
        session.onHelloSent();
        for (int i = 0; i < CompanionSession.TIMEOUT_TICKS; i++) {
            session.tick();
        }

        assertEquals(WorldIdentity.multiplayer("example.net"), session.resolveWorldIdentity("example.net").orElseThrow());
    }

    @Test
    void lateHandshakeAfterTimeoutStillAppliesSelectionViewDistanceAndInstanceIdAndFreezesOnceActive() {
        final CompanionSession session = new CompanionSession();
        session.onHelloSent();
        for (int i = 0; i < CompanionSession.TIMEOUT_TICKS; i++) {
            session.tick();
        }
        assertEquals(CompanionSession.State.NO_COMPANION, session.state());

        // Late handshake burst arrives after the 100-tick timeout.
        session.onServerInstance(new ServerInstanceS2C(SURVIVAL_INSTANCE));
        session.onServerViewDistance(new ServerViewDistanceS2C(14));
        session.onSelection(compatibility(MapCompatibilityS2C.MODE_RESIDUAL));
        session.onPolicy(policyWithCorrections(true));

        assertEquals(CompanionSession.State.ACTIVE, session.state());
        assertEquals(MapSyncCompatibility.ClientMode.OPTIMAL_RESIDUAL, session.mapSyncMode());
        assertEquals(14, session.serverViewDistance());
        assertEquals(SURVIVAL_INSTANCE, session.companionInstanceId());
        assertEquals(
            WorldIdentity.companionMultiplayer("example.net", SURVIVAL_INSTANCE, SHARED_WORLD),
            session.resolveWorldIdentity("example.net").orElseThrow()
        );

        // Once ACTIVE, stray pre-policy handshake frames cannot overwrite instance id or view distance.
        session.onServerInstance(new ServerInstanceS2C(MIRROR_INSTANCE));
        session.onServerViewDistance(new ServerViewDistanceS2C(6));
        assertEquals(SURVIVAL_INSTANCE, session.companionInstanceId());
        assertEquals(14, session.serverViewDistance());
        assertEquals(SHARED_WORLD, session.companionWorldId());
    }

    @Test
    void onlyAnActiveCompanionPolicyCanForbidEntityRadar() {
        final CompanionSession session = new CompanionSession();
        assertTrue(session.entityRadarAllowed());

        session.onPolicy(policy("11111111-2222-3333-4444-555555555555"));
        assertTrue(session.entityRadarAllowed());

        session.onPolicy(policy("11111111-2222-3333-4444-555555555555", true));
        assertFalse(session.entityRadarAllowed());

        session.reset();
        assertTrue(session.entityRadarAllowed());
    }

    @Test
    void onlyAnActiveCompanionPolicyCanForbidSeedFeatures() {
        final CompanionSession session = new CompanionSession();
        assertTrue(session.biomeMapAllowed());
        assertTrue(session.structureSearchAllowed());

        session.onPolicy(policy(
            "11111111-2222-3333-4444-555555555555", false, true, true
        ));
        assertFalse(session.biomeMapAllowed());
        assertFalse(session.structureSearchAllowed());

        session.reset();
        assertTrue(session.biomeMapAllowed());
        assertTrue(session.structureSearchAllowed());
    }

    @Test
    void activePolicyReportsWithheldSeedAndCorrectionsAsServerDisabled() {
        final CompanionSession session = new CompanionSession();
        assertNull(session.mapCorrectionDisabledReasonKey());
        session.onPolicy(new HelloPolicyS2C(
            new HelloPolicyS2C.Flags(false, false, false, false),
            "11111111-2222-3333-4444-555555555555",
            "1.17.1",
            new HelloPolicyS2C.Budgets(65_536, 8, 300, 2),
            List.of()
        ));

        assertTrue(session.seedSharingDisabledByServer());
        assertTrue(session.mapCorrectionsDisabledByServer());

        session.reset();
        assertFalse(session.seedSharingDisabledByServer());
        assertFalse(session.mapCorrectionsDisabledByServer());
        assertNull(session.mapCorrectionDisabledReasonKey());
    }

    /**
     * A world UUID lives inside the save and travels with a copy, so it cannot tell two servers
     * sharing a synced world apart. The instance id takes over that role when the server sends one.
     */
    @Test
    void advertisedInstanceIdBecomesTheStorageNamespace() {
        final CompanionSession session = activeWithInstance(SURVIVAL_INSTANCE);

        assertEquals(
            WorldIdentity.companionMultiplayer("mc.example.com", SURVIVAL_INSTANCE, SHARED_WORLD),
            session.resolveWorldIdentity("mc.example.com").orElseThrow()
        );
    }

    @Test
    void serverWithoutTheInstanceCapabilityStillUsesTheWorldUuid() {
        final CompanionSession session = activeWithInstance(null);

        assertEquals(
            WorldIdentity.companionMultiplayer("mc.example.com", SHARED_WORLD),
            session.resolveWorldIdentity("mc.example.com").orElseThrow()
        );
    }

    /**
     * The mirror and survival servers reached through one proxy address advertise the same world
     * UUID; only the instance id keeps their map data apart.
     */
    @Test
    void twoInstancesSharingAWorldAndAnAddressResolveApart() {
        final WorldIdentity survival = activeWithInstance(SURVIVAL_INSTANCE)
            .resolveWorldIdentity("play.example.com").orElseThrow();
        final WorldIdentity mirror = activeWithInstance(MIRROR_INSTANCE)
            .resolveWorldIdentity("play.example.com").orElseThrow();

        assertNotEquals(survival, mirror);
    }

    @Test
    void instanceIdIsExposedOnlyWhileTheSessionIsActive() {
        final CompanionSession session = new CompanionSession();
        session.onHelloSent();
        session.onServerInstance(new ServerInstanceS2C(SURVIVAL_INSTANCE));

        assertNull(session.companionInstanceId());

        session.onPolicy(policy(SHARED_WORLD));

        assertEquals(SURVIVAL_INSTANCE, session.companionInstanceId());
    }

    @Test
    void aNewHandshakeForgetsThePreviousInstanceId() {
        final CompanionSession session = activeWithInstance(SURVIVAL_INSTANCE);

        session.onHelloSent();
        session.onPolicy(policy(SHARED_WORLD));

        assertNull(session.companionInstanceId());
    }

    private static CompanionSession activeWithInstance(final String instanceId) {
        final CompanionSession session = new CompanionSession();
        session.onHelloSent();
        if (instanceId != null) {
            session.onServerInstance(new ServerInstanceS2C(instanceId));
        }
        session.onPolicy(policy(SHARED_WORLD));
        return session;
    }

    private static HelloPolicyS2C policy(final String worldId) {
        return policy(worldId, false);
    }

    private static HelloPolicyS2C policy(final String worldId, final boolean entityRadarForbidden) {
        return policy(worldId, entityRadarForbidden, false, false);
    }

    private static HelloPolicyS2C policy(
        final String worldId,
        final boolean entityRadarForbidden,
        final boolean biomeMapForbidden,
        final boolean structureSearchForbidden
    ) {
        return new HelloPolicyS2C(
            new HelloPolicyS2C.Flags(
                false, true, biomeMapForbidden, false, entityRadarForbidden,
                false, false, structureSearchForbidden
            ),
            worldId,
            "1.17.1",
            new HelloPolicyS2C.Budgets(65_536, 8, 300, 2),
            List.of()
        );
    }

    private static HelloPolicyS2C policyWithCorrections(final boolean chunkRange) {
        return new HelloPolicyS2C(
            new HelloPolicyS2C.Flags(
                false, true, false, false, false, chunkRange, chunkRange, false
            ),
            "11111111-2222-3333-4444-555555555555",
            "1.17.1",
            new HelloPolicyS2C.Budgets(65_536, 8, 300, 4),
            List.of()
        );
    }

    private static MapCompatibilityS2C compatibility(final int mode) {
        return new MapCompatibilityS2C(
            MapSyncCompatibility.NEGOTIATION_VERSION,
            "0.2.0",
            Proto.PROTO_MAJOR,
            Proto.PROTO_MINOR,
            PatchCodec.FORMAT_VERSION,
            ChunkPatchCodec.FORMAT_VERSION,
            PredictorVersion.full(),
            mode,
            mode == MapCompatibilityS2C.MODE_RESIDUAL
                ? MapCompatibilityS2C.REASON_NONE
                : mode == MapCompatibilityS2C.MODE_ABSOLUTE
                    ? MapCompatibilityS2C.REASON_BASELINE_MISMATCH
                    : MapCompatibilityS2C.REASON_NO_COMMON_WIRE
        );
    }
}
