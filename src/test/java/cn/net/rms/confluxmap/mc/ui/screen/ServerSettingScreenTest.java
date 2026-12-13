package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;

import cn.net.rms.confluxmap.core.net.shared.SharedWaypointProto;
import org.junit.jupiter.api.Test;

final class ServerSettingScreenTest {
    @Test
    void maxLimitForFallsBackSafelyWhenMaxPerWorldSettingIsMissingOrInvalid() {
        assertEquals(255, ServerSettingScreen.maxLimitFor("maxTilesPerRequest", ""));
        assertEquals(60_000, ServerSettingScreen.maxLimitFor("minRequestIntervalMs", ""));
        assertEquals(128, ServerSettingScreen.maxLimitFor("maxSharedWaypointsPerPlayer", "128"));
        assertEquals(1, ServerSettingScreen.maxLimitFor("maxSharedWaypointsPerPlayer", "0"));
        assertEquals(
            SharedWaypointProto.MAX_SNAPSHOT_WAYPOINTS,
            ServerSettingScreen.maxLimitFor("maxSharedWaypointsPerPlayer", "")
        );
        assertEquals(
            SharedWaypointProto.MAX_SNAPSHOT_WAYPOINTS,
            ServerSettingScreen.maxLimitFor("maxSharedWaypointsPerPlayer", null)
        );
        assertEquals(
            SharedWaypointProto.MAX_SNAPSHOT_WAYPOINTS,
            ServerSettingScreen.maxLimitFor("maxSharedWaypointsPerPlayer", "not-a-number")
        );
    }
}
