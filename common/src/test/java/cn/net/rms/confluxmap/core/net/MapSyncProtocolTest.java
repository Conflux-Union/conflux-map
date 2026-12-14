package cn.net.rms.confluxmap.core.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.predict.FlatBaseline;
import cn.net.rms.confluxmap.core.predict.QuadrantLayout;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MapSyncProtocolTest {
    private static final String PREDICTOR = "cb:9afc1038ea5a|shim:9|base:14";

    @Test
    void featureRestrictionsReachClientsBeforeAndAfterNegotiation() throws Exception {
        final FeatureRestrictionsS2C restrictions = new FeatureRestrictionsS2C(
            true, true, true, true, "Maps are disabled."
        );
        final byte[] payload = MsgCodec.encode(restrictions);
        assertEquals(restrictions, MapSyncProtocol.decodeClientbound(payload));
        assertThrows(ProtoException.class, () -> MapSyncProtocol.decodeServerbound(payload));

        final MapSyncProtocol.ServerHandshake handshake = MapSyncProtocol.acceptClient(
            MapSyncProtocol.clientHello("0.2.0", PREDICTOR), "0.2.0", PREDICTOR
        );
        final HelloPolicyS2C policy = new HelloPolicyS2C(
            new HelloPolicyS2C.Flags(false, false, false, false, false, false, false, false),
            "11111111-2222-3333-4444-555555555555", "1.17.1",
            new HelloPolicyS2C.Budgets(65_536, 8, 300, 4), List.of()
        );
        final NegotiatedMapSync client = MapSyncProtocol.acceptServer(handshake.selection(), policy, PREDICTOR);
        assertEquals(restrictions, client.decodeInbound(handshake.session().encodeOutbound(restrictions)));
        assertThrows(ProtoException.class, () -> handshake.session().decodeInbound(payload));
        assertThrows(ProtoException.class, () -> client.encodeOutbound(restrictions));
    }

    @Test
    void currentHelloKeepsItsReleasedShapeAndSelectsTheHighestCommonContract() throws Exception {
        final HelloC2S hello = (HelloC2S) MsgCodec.decode(MsgCodec.encode(
            MapSyncProtocol.clientHello("0.2.0", PREDICTOR)
        ));

        final MapSyncProtocol.ServerHandshake handshake =
            MapSyncProtocol.acceptClient(hello, "0.2.0", PREDICTOR);

        assertEquals(CorrectionProfile.OVERLAY_V4, handshake.session().correctionProfile());
        assertEquals(NegotiatedMapSync.CorrectionMode.RESIDUAL, handshake.session().correctionMode());
        assertTrue(handshake.session().supports(MapSyncCapability.REGION_CORRECTION));
        assertTrue(handshake.session().supports(MapSyncCapability.SERVER_VIEW_DISTANCE));
        assertInstanceOf(MapCapabilitiesS2C.class, handshake.selection());
    }

    @Test
    void currentHelloSelectsTheServerInstanceCapability() throws Exception {
        final HelloC2S hello = (HelloC2S) MsgCodec.decode(MsgCodec.encode(
            MapSyncProtocol.clientHello("0.2.0", PREDICTOR)
        ));

        final MapSyncProtocol.ServerHandshake handshake =
            MapSyncProtocol.acceptClient(hello, "0.2.0", PREDICTOR);

        assertTrue(handshake.session().supports(MapSyncCapability.SERVER_INSTANCE));
    }

    @Test
    void currentHelloSelectsThePlayerPositionsCapability() throws Exception {
        final HelloC2S hello = (HelloC2S) MsgCodec.decode(MsgCodec.encode(
            MapSyncProtocol.clientHello("0.2.0", PREDICTOR)
        ));

        final MapSyncProtocol.ServerHandshake handshake =
            MapSyncProtocol.acceptClient(hello, "0.2.0", PREDICTOR);

        assertTrue(handshake.session().supports(MapSyncCapability.PLAYER_POSITIONS));
    }

    /**
     * Legacy peers advertise capabilities through predictor tokens, and no released token ever
     * meant SERVER_INSTANCE. Granting it would send them a message id their codec rejects.
     */
    @Test
    void legacyHelloNeverSelectsTheServerInstanceCapability() {
        final MapSyncProtocol.ServerHandshake handshake = MapSyncProtocol.acceptClient(
            new HelloC2S("0.2.0", PREDICTOR + "|sync:1|wire:4.0|patch:4|region:2|source-light:1"),
            "0.2.0",
            PREDICTOR
        );

        assertFalse(handshake.session().supports(MapSyncCapability.SERVER_INSTANCE));
    }

    @Test
    void legacyHelloNeverSelectsThePlayerPositionsCapability() {
        final MapSyncProtocol.ServerHandshake handshake = MapSyncProtocol.acceptClient(
            new HelloC2S("0.2.0", PREDICTOR + "|sync:1|wire:4.0|patch:4|region:2|source-light:1"),
            "0.2.0",
            PREDICTOR
        );

        assertFalse(handshake.session().supports(MapSyncCapability.PLAYER_POSITIONS));
    }

    /**
     * The capability check is what actually protects a released client: its codec range stops at
     * 0x12, so an unguarded send would fail its decode rather than being ignored.
     */
    @Test
    void legacySessionRefusesToEncodeTheServerInstanceMessage() {
        final NegotiatedMapSync session = MapSyncProtocol.acceptClient(
            new HelloC2S("0.2.0", PREDICTOR + "|sync:1|wire:4.0|patch:4|region:2|source-light:1"),
            "0.2.0",
            PREDICTOR
        ).session();

        assertThrows(
            ProtoException.class,
            () -> session.encodeOutbound(
                new ServerInstanceS2C("aaaaaaaa-0000-0000-0000-000000000000")
            )
        );
    }

    @Test
    void legacySessionRefusesToEncodePlayerPositions() {
        final NegotiatedMapSync session = MapSyncProtocol.acceptClient(
            new HelloC2S("0.2.0", PREDICTOR + "|sync:1|wire:4.0|patch:4|region:2|source-light:1"),
            "0.2.0",
            PREDICTOR
        ).session();

        final ProtoException error = assertThrows(
            ProtoException.class,
            () -> session.encodeOutbound(new PlayerPositionsS2C(List.of()))
        );
        assertTrue(error.getMessage().contains("PLAYER_POSITIONS"));
    }

    @Test
    void capabilityAwareSessionEncodesTheServerInstanceMessage() throws Exception {
        final HelloC2S hello = (HelloC2S) MsgCodec.decode(MsgCodec.encode(
            MapSyncProtocol.clientHello("0.2.0", PREDICTOR)
        ));
        final NegotiatedMapSync session =
            MapSyncProtocol.acceptClient(hello, "0.2.0", PREDICTOR).session();

        final byte[] encoded = session.encodeOutbound(
            new ServerInstanceS2C("aaaaaaaa-0000-0000-0000-000000000000")
        );

        assertEquals(
            "aaaaaaaa-0000-0000-0000-000000000000",
            ((ServerInstanceS2C) MsgCodec.decode(encoded)).instanceId()
        );
    }

    @Test
    void capabilityAwareSessionEncodesPlayerPositions() throws Exception {
        final HelloC2S hello = (HelloC2S) MsgCodec.decode(MsgCodec.encode(
            MapSyncProtocol.clientHello("0.2.0", PREDICTOR)
        ));
        final NegotiatedMapSync session =
            MapSyncProtocol.acceptClient(hello, "0.2.0", PREDICTOR).session();

        final byte[] encoded = session.encodeOutbound(new PlayerPositionsS2C(List.of()));

        assertEquals(new PlayerPositionsS2C(List.of()), MsgCodec.decode(encoded));
    }

    @Test
    void quadraLayoutIsClientboundThroughTheNegotiatedSession() throws Exception {
        // Regression: MSG_QUADRA_LAYOUT_S2C missing from isClientbound made the server-side
        // sendNegotiated reject the frame as a direction mismatch, so quadrant-masked
        // prediction silently never reached the client.
        final HelloC2S hello = (HelloC2S) MsgCodec.decode(MsgCodec.encode(
            MapSyncProtocol.clientHello("0.2.0", PREDICTOR)
        ));
        final NegotiatedMapSync session =
            MapSyncProtocol.acceptClient(hello, "0.2.0", PREDICTOR).session();

        final QuadraLayoutS2C original = new QuadraLayoutS2C(List.of(
            new QuadraLayoutS2C.Entry(0, new QuadrantLayout(
                QuadrantLayout.Style.FLAT, new FlatBaseline(1, -60, 1, 2, 0),
                QuadrantLayout.Style.CLEARED, null,
                QuadrantLayout.Style.FLAT, new FlatBaseline(47, 0, 9, 255, 0),
                QuadrantLayout.Style.NOISE, null
            ))
        ));

        final byte[] encoded = session.encodeOutbound(original);
        final QuadraLayoutS2C decoded = (QuadraLayoutS2C) MsgCodec.decode(encoded);

        assertEquals(Proto.MSG_QUADRA_LAYOUT_S2C, decoded.typeId());
        assertEquals(1, decoded.entries().size());
        assertEquals(
            original.entries().get(0).layout().style(1),
            decoded.entries().get(0).layout().style(1)
        );
    }

    @Test
    void biomeLangFramesFlowThroughNegotiationInBothDirections() throws Exception {
        final HelloC2S hello = (HelloC2S) MsgCodec.decode(MsgCodec.encode(
            MapSyncProtocol.clientHello("0.2.0", PREDICTOR)
        ));
        final NegotiatedMapSync session =
            MapSyncProtocol.acceptClient(hello, "0.2.0", PREDICTOR).session();
        assertTrue(session.supports(MapSyncCapability.DATAPACK_BIOME_LANGS));

        final BiomeLangS2C reply = new BiomeLangS2C(Map.of("biome.custom.crystal_forest", "Crystal Forest"));
        assertEquals(reply, MsgCodec.decode(session.encodeOutbound(reply)));

        // The serverbound request frame must not encode as clientbound through the same session.
        assertThrows(ProtoException.class, () -> session.encodeOutbound(new BiomeLangReqC2S("zh_cn")));
    }

    @Test
    void legacySessionWithoutTheQuadraCapabilityRefusesItsMessage() {
        final NegotiatedMapSync session = MapSyncProtocol.acceptClient(
            new HelloC2S("0.2.0", PREDICTOR + "|sync:1|wire:4.0|patch:4|region:2|source-light:1"),
            "0.2.0",
            PREDICTOR
        ).session();

        final ProtoException error = assertThrows(
            ProtoException.class,
            () -> session.encodeOutbound(new QuadraLayoutS2C(List.of()))
        );
        assertTrue(error.getMessage().contains("QUADRA_LAYOUT"));
    }

    @Test
    void predictorMismatchKeepsWireFeaturesButUsesAbsoluteCorrections() {
        final HelloC2S hello = MapSyncProtocol.clientHello("0.2.0", "cb:future|shim:10|base:15");

        final MapSyncProtocol.ServerHandshake handshake =
            MapSyncProtocol.acceptClient(hello, "0.2.0", PREDICTOR);

        assertEquals(CorrectionProfile.OVERLAY_V4, handshake.session().correctionProfile());
        assertEquals(NegotiatedMapSync.CorrectionMode.ABSOLUTE, handshake.session().correctionMode());
    }

    @Test
    void peerWithoutTheOverlayProfileNegotiatesDownToMaterialColour() {
        final MapSyncProtocol.ServerHandshake handshake = MapSyncProtocol.acceptClient(
            new HelloC2S("0.2.0", PREDICTOR + releasedAdvertisement() + overlayFreeOffer()),
            "0.2.0", PREDICTOR
        );

        assertEquals(
            CorrectionProfile.MATERIAL_COLOR_V3, handshake.session().correctionProfile()
        );
        assertEquals(NegotiatedMapSync.CorrectionMode.RESIDUAL, handshake.session().correctionMode());
    }

    /** The legacy token block every released client still appends before its caps2 offer. */
    private static String releasedAdvertisement() {
        return "|sync:1|wire:4.0|patch:3|region:1|patch:4|region:2|source-light:1"
            + "|server-view:1";
    }

    /** A released pre-overlay client's offer: negotiation v2, profiles {1, 2, 3}, no caps. */
    private static String overlayFreeOffer() {
        final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (final java.io.DataOutputStream out = new java.io.DataOutputStream(bytes)) {
            out.writeByte(2);
            out.writeByte(3);
            out.writeByte(3);
            out.writeByte(2);
            out.writeByte(1);
            out.writeByte(0);
        } catch (final java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        return "|caps2:" + java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(bytes.toByteArray());
    }

    @Test
    void clientResolvesTheServerSelectionToTheSameSessionContract() {
        final MapSyncProtocol.ServerHandshake server = MapSyncProtocol.acceptClient(
            MapSyncProtocol.clientHello("0.2.0", PREDICTOR), "0.2.0", PREDICTOR
        );
        final NegotiatedMapSync client = MapSyncProtocol.acceptServer(
            server.selection(), policy(true), PREDICTOR
        );

        assertEquals(server.session().correctionProfile(), client.correctionProfile());
        assertEquals(server.session().correctionMode(), client.correctionMode());
        assertEquals(
            server.session().capabilities(), client.capabilities()
        );
    }

    @Test
    void unknownSelectedCapabilitiesAreIgnoredWithoutDroppingKnownOnes() {
        final MapCapabilitiesS2C selection = new MapCapabilitiesS2C(
            MapSyncProtocol.NEGOTIATION_VERSION,
            "0.2.0",
            PREDICTOR,
            MapCompatibilityS2C.MODE_RESIDUAL,
            MapCompatibilityS2C.REASON_NONE,
            CorrectionProfile.SOURCE_LIGHT_V2.id(),
            List.of(
                new MapCapabilitiesS2C.Entry(MapSyncCapability.LOAD_STATE.id(), 1),
                new MapCapabilitiesS2C.Entry(250, 1)
            )
        );

        final NegotiatedMapSync client = MapSyncProtocol.acceptServer(
            selection, policy(true), PREDICTOR
        );

        assertTrue(client.supports(MapSyncCapability.LOAD_STATE));
        assertFalse(client.supports(MapSyncCapability.REGION_CORRECTION));
    }

    @Test
    void unknownNegotiationEnvelopeRejectsAllSelectedCapabilities() {
        final MapCapabilitiesS2C selection = new MapCapabilitiesS2C(
            MapSyncProtocol.NEGOTIATION_VERSION + 1,
            "future",
            PREDICTOR,
            MapCompatibilityS2C.MODE_RESIDUAL,
            MapCompatibilityS2C.REASON_NONE,
            CorrectionProfile.SOURCE_LIGHT_V2.id(),
            List.of(new MapCapabilitiesS2C.Entry(MapSyncCapability.LOAD_STATE.id(), 1))
        );

        final NegotiatedMapSync client = MapSyncProtocol.acceptServer(
            selection, policy(true), PREDICTOR
        );

        assertEquals(NegotiatedMapSync.CorrectionMode.DISABLED, client.correctionMode());
        assertFalse(client.supports(MapSyncCapability.LOAD_STATE));
    }

    @Test
    void clientRejectsResidualSelectionFromADifferentPredictor() {
        final MapCapabilitiesS2C selection = new MapCapabilitiesS2C(
            MapSyncProtocol.NEGOTIATION_VERSION,
            "0.2.0",
            "cb:other|shim:10|base:15",
            MapCompatibilityS2C.MODE_RESIDUAL,
            MapCompatibilityS2C.REASON_NONE,
            CorrectionProfile.SOURCE_LIGHT_V2.id(),
            List.of()
        );

        final NegotiatedMapSync client = MapSyncProtocol.acceptServer(
            selection, policy(true), PREDICTOR
        );

        assertEquals(NegotiatedMapSync.CorrectionMode.DISABLED, client.correctionMode());
    }

    @Test
    void releasedPlainHelloUsesLegacyProfileWithoutSendingUnknownSelection() {
        final MapSyncProtocol.ServerHandshake handshake = MapSyncProtocol.acceptClient(
            new HelloC2S("0.1.0", PREDICTOR), "0.2.0", PREDICTOR
        );

        assertEquals(CorrectionProfile.LEGACY_V1, handshake.session().correctionProfile());
        assertEquals(NegotiatedMapSync.CorrectionMode.RESIDUAL, handshake.session().correctionMode());
        assertEquals(null, handshake.selection());
    }

    @Test
    void sync1PeerSelectsItsHighestPublishedProfileAndReceivesLegacySelection() {
        final MapSyncProtocol.ServerHandshake handshake = MapSyncProtocol.acceptClient(
            new HelloC2S(
                "0.1.1",
                PREDICTOR + "|sync:1|wire:4.0|patch:3|region:1"
            ),
            "0.2.0",
            PREDICTOR
        );

        assertEquals(CorrectionProfile.LEGACY_V1, handshake.session().correctionProfile());
        assertEquals(NegotiatedMapSync.CorrectionMode.RESIDUAL, handshake.session().correctionMode());
        assertFalse(handshake.session().supports(MapSyncCapability.SERVER_VIEW_DISTANCE));
        assertInstanceOf(MapCompatibilityS2C.class, handshake.selection());
    }

    @Test
    void sourceLightLegacyAdvertisementStillSelectsItsPublishedProfile() {
        final MapSyncProtocol.ServerHandshake handshake = MapSyncProtocol.acceptClient(
            new HelloC2S(
                "0.1.1",
                PREDICTOR + "|sync:1|wire:4.0|patch:4|region:2|source-light:1"
            ),
            "0.2.0",
            PREDICTOR
        );

        assertEquals(CorrectionProfile.SOURCE_LIGHT_V2, handshake.session().correctionProfile());
        assertEquals(NegotiatedMapSync.CorrectionMode.RESIDUAL, handshake.session().correctionMode());
        assertInstanceOf(MapCompatibilityS2C.class, handshake.selection());

        final NegotiatedMapSync client = MapSyncProtocol.acceptServer(
            handshake.selection(), policy(true), PREDICTOR
        );
        assertEquals(1, handshake.session().capabilityVersion(MapSyncCapability.REGION_INVALIDATION));
        assertEquals(1, client.capabilityVersion(MapSyncCapability.REGION_INVALIDATION));
        assertFalse(client.supports(MapSyncCapability.SERVER_INSTANCE));
        assertFalse(client.supports(MapSyncCapability.PLAYER_POSITIONS));
        assertFalse(client.supports(MapSyncCapability.QUADRA_LAYOUT));
    }

    @Test
    void unknownPlainHelloDisablesOnlyCorrections() {
        final MapSyncProtocol.ServerHandshake handshake = MapSyncProtocol.acceptClient(
            new HelloC2S("beta.1", "cb:unknown|shim:1|base:1"), "0.2.0", PREDICTOR
        );

        assertEquals(NegotiatedMapSync.CorrectionMode.DISABLED, handshake.session().correctionMode());
        assertFalse(handshake.session().correctionsEnabled());
    }

    @Test
    void malformedCaps2DoesNotFallBackToBroaderLegacyClaims() {
        final MapSyncProtocol.ServerHandshake handshake = MapSyncProtocol.acceptClient(
            new HelloC2S(
                "0.2.0",
                PREDICTOR
                    + "|sync:1|wire:4.0|patch:4|region:2|source-light:1|caps2:not-base64!"
            ),
            "0.2.0",
            PREDICTOR
        );

        assertEquals(NegotiatedMapSync.CorrectionMode.DISABLED, handshake.session().correctionMode());
        assertInstanceOf(MapCapabilitiesS2C.class, handshake.selection());
    }

    @Test
    void legacySessionOwnsCorrectionBodyDowngrade() throws Exception {
        final byte[] evaluated = new byte[PatchCodec.MASK_BYTES];
        PatchCodec.setEvaluated(evaluated, 0);
        final long[] revisions = new long[PatchCodec.PIXELS];
        Arrays.fill(revisions, Long.MIN_VALUE);
        revisions[0] = 42L;
        final byte[] light = new byte[PatchCodec.PIXELS];
        light[0] = 12;
        final MapPatchS2C enhanced = new MapPatchS2C(
            1, 0, 0, 0, 0, Proto.PATCH_MODE_ABSOLUTE, 7L,
            new byte[Proto.PATCH_PRESENCE_BYTES],
            PatchCodec.encode(new PatchCodec.Patch(
                evaluated,
                List.of(new PatchCodec.Sample(0, 1, 64, 1, 1, 0)),
                revisions,
                light
            ))
        );
        final NegotiatedMapSync legacy = NegotiatedMapSync.server(
            CorrectionProfile.LEGACY_V1,
            NegotiatedMapSync.CorrectionMode.RESIDUAL,
            PREDICTOR,
            MapSyncCapability.all()
        );

        final MapPatchS2C decoded = (MapPatchS2C) MsgCodec.decode(
            legacy.encodeOutbound(enhanced)
        );
        final PatchCodec.Patch body = PatchCodec.decode(decoded.body());

        assertEquals(Long.MIN_VALUE, body.sourceRevisionAt(0));
        assertEquals(0, body.blockLightAt(0));
    }

    @Test
    void sourceLightSessionDropsOnlyMaterialIdentity() throws Exception {
        final byte[] evaluated = new byte[PatchCodec.MASK_BYTES];
        PatchCodec.setEvaluated(evaluated, 0);
        final long[] revisions = new long[PatchCodec.PIXELS];
        Arrays.fill(revisions, Long.MIN_VALUE);
        revisions[0] = 42L;
        final byte[] light = new byte[PatchCodec.PIXELS];
        light[0] = 12;
        final MapPatchS2C material = new MapPatchS2C(
            1, 0, 0, 0, 0, Proto.PATCH_MODE_ABSOLUTE, 7L,
            new byte[Proto.PATCH_PRESENCE_BYTES],
            PatchCodec.encode(new PatchCodec.Patch(
                evaluated,
                List.of(new PatchCodec.Sample(
                    0, 1, 64, 1, 18, 0, 255, "minecraft:glowstone", ""
                )),
                revisions,
                light
            ))
        );
        final NegotiatedMapSync sourceLight = NegotiatedMapSync.server(
            CorrectionProfile.SOURCE_LIGHT_V2,
            NegotiatedMapSync.CorrectionMode.RESIDUAL,
            PREDICTOR,
            MapSyncCapability.all()
        );

        final MapPatchS2C decoded = (MapPatchS2C) MsgCodec.decode(
            sourceLight.encodeOutbound(material)
        );
        final PatchCodec.Patch body = PatchCodec.decode(decoded.body());

        assertEquals("", body.sampleAt(0).materialId());
        assertEquals(42L, body.sourceRevisionAt(0));
        assertEquals(12, body.blockLightAt(0));
    }

    @Test
    void legacySessionDowngradesRegionCorrectionMetadata() throws Exception {
        final ChunkPatchCodec.Patch body = new ChunkPatchCodec.Patch(
            1, 1, 1, new byte[] {1}, new byte[] {1}, List.of(),
            new long[] {42L}, new byte[] {12}
        );
        final MapRegionPatchS2C current = new MapRegionPatchS2C(
            1, 0, 4, 0, 0, 0, 0, 0, 0,
            Proto.PATCH_MODE_RESIDUAL, 9L, ChunkPatchCodec.encode(body)
        );
        final NegotiatedMapSync legacy = NegotiatedMapSync.server(
            CorrectionProfile.LEGACY_V1,
            NegotiatedMapSync.CorrectionMode.RESIDUAL,
            PREDICTOR,
            MapSyncCapability.all()
        );

        final MapRegionPatchS2C decoded = (MapRegionPatchS2C) MsgCodec.decode(
            legacy.encodeOutbound(current)
        );
        final ChunkPatchCodec.Patch decodedBody = ChunkPatchCodec.decode(decoded.body());

        assertEquals(Long.MIN_VALUE, decodedBody.sourceRevisionAt(0));
        assertEquals(0, decodedBody.blockLightAt(0));
    }

    @Test
    void negotiatedSessionRejectsMessagesInTheWrongDirection() {
        final NegotiatedMapSync server = NegotiatedMapSync.server(
            CorrectionProfile.SOURCE_LIGHT_V2,
            NegotiatedMapSync.CorrectionMode.RESIDUAL,
            PREDICTOR,
            MapSyncCapability.all()
        );

        assertThrows(ProtoException.class, () -> server.encodeOutbound(
            new MapViewReqC2S(1, 0, 0, List.of())
        ));
    }

    @Test
    void negotiatedSessionRejectsMessagesForAnUnselectedCapability() {
        final NegotiatedMapSync client = NegotiatedMapSync.client(
            CorrectionProfile.SOURCE_LIGHT_V2,
            NegotiatedMapSync.CorrectionMode.RESIDUAL,
            PREDICTOR,
            Map.of(MapSyncCapability.LOAD_STATE, 1)
        );

        assertThrows(ProtoException.class, () -> client.encodeOutbound(
            new MapRegionViewReqC2S(1, 0, 0, List.of(
                new MapRegionViewReqC2S.RegionReq(0, 0, 0, 0, 0, 0, 0L)
            ))
        ));
    }

    @Test
    void legacySessionAllowListExcludesNewerCapabilitiesAndPinsVersionsToV1() {
        final MapSyncProtocol.ServerHandshake handshake = MapSyncProtocol.acceptClient(
            new HelloC2S("0.2.0", PREDICTOR + "|sync:1|wire:4.0|patch:4|region:2|source-light:1"),
            "0.2.0",
            PREDICTOR
        );
        final NegotiatedMapSync serverSession = handshake.session();
        assertEquals(1, serverSession.capabilityVersion(MapSyncCapability.FLAT_BASELINE));
        assertEquals(1, serverSession.capabilityVersion(MapSyncCapability.REGION_INVALIDATION));
        assertFalse(serverSession.supports(MapSyncCapability.DATAPACK_BIOME_LANGS));
        assertFalse(serverSession.supports(MapSyncCapability.FULL_SYNC));
        assertFalse(serverSession.supports(MapSyncCapability.QUADRA_LAYOUT));
        assertFalse(serverSession.supports(MapSyncCapability.SERVER_VIEW_DISTANCE));

        final NegotiatedMapSync clientSession = MapSyncProtocol.acceptServer(
            handshake.selection(),
            policy(true),
            PREDICTOR
        );
        assertEquals(1, clientSession.capabilityVersion(MapSyncCapability.FLAT_BASELINE));
        assertEquals(1, clientSession.capabilityVersion(MapSyncCapability.REGION_INVALIDATION));
        assertEquals(1, clientSession.capabilityVersion(MapSyncCapability.SERVER_VIEW_DISTANCE));
        assertFalse(clientSession.supports(MapSyncCapability.DATAPACK_BIOME_LANGS));
        assertFalse(clientSession.supports(MapSyncCapability.FULL_SYNC));
    }

    private static HelloPolicyS2C policy(final boolean corrections) {
        return new HelloPolicyS2C(
            new HelloPolicyS2C.Flags(false, corrections, false, false),
            "world",
            "1.17",
            new HelloPolicyS2C.Budgets(65_536, 8, 100, 4),
            List.of()
        );
    }
}
