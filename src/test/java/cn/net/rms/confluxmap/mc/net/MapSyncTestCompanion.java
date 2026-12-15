package cn.net.rms.confluxmap.mc.net;

import cn.net.rms.confluxmap.core.net.ChunkPatchCodec;
import cn.net.rms.confluxmap.core.net.CorrectionProfile;
import cn.net.rms.confluxmap.core.net.HelloPolicyS2C;
import cn.net.rms.confluxmap.core.net.MapCapabilitiesS2C;
import cn.net.rms.confluxmap.core.net.MapCompatibilityS2C;
import cn.net.rms.confluxmap.core.net.MapSyncCapability;
import cn.net.rms.confluxmap.core.net.MapSyncCompatibility;
import cn.net.rms.confluxmap.core.net.MapSyncProtocol;
import cn.net.rms.confluxmap.core.net.PatchCodec;
import cn.net.rms.confluxmap.core.net.Proto;
import cn.net.rms.confluxmap.nativepredict.PredictorVersion;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Activates a test session as a current negotiation-aware companion. */
final class MapSyncTestCompanion {
    private MapSyncTestCompanion() {
    }

    static void activate(
        final CompanionSession session,
        final HelloPolicyS2C policy
    ) {
        session.onHelloSent();
        session.onSelection(new MapCompatibilityS2C(
            MapSyncCompatibility.NEGOTIATION_VERSION,
            "test",
            Proto.PROTO_MAJOR,
            Proto.PROTO_MINOR,
            PatchCodec.FORMAT_VERSION,
            ChunkPatchCodec.FORMAT_VERSION,
            PredictorVersion.full(),
            MapCompatibilityS2C.MODE_RESIDUAL,
            MapCompatibilityS2C.REASON_NONE
        ));
        session.onPolicy(policy);
    }

    static void activateWithCapabilities(
        final CompanionSession session,
        final HelloPolicyS2C policy,
        final Map<MapSyncCapability, Integer> capabilities
    ) {
        session.onHelloSent();
        final List<MapCapabilitiesS2C.Entry> entries = new ArrayList<>();
        for (final Map.Entry<MapSyncCapability, Integer> entry : capabilities.entrySet()) {
            entries.add(new MapCapabilitiesS2C.Entry(entry.getKey().id(), entry.getValue()));
        }
        session.onSelection(new MapCapabilitiesS2C(
            MapSyncProtocol.NEGOTIATION_VERSION,
            "test",
            PredictorVersion.full(),
            MapCompatibilityS2C.MODE_RESIDUAL,
            MapCompatibilityS2C.REASON_NONE,
            CorrectionProfile.SOURCE_LIGHT_V2.id(),
            entries
        ));
        session.onPolicy(policy);
    }
}
