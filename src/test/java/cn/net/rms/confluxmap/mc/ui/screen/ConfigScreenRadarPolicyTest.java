package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ConfigScreenRadarPolicyTest {
    @Test
    void allowedPolicyKeepsControlsInteractiveWithoutANotice() {
        final RadarSettingsAccess access = RadarSettingsAccess.from(true);

        assertEquals(RadarSettingsAccess.ALLOWED, access);
        assertTrue(access.controlsActive());
        assertNull(access.noticeKey());
        assertNull(access.tooltipKey());
    }

    @Test
    void forbiddenPolicyDisablesControlsAndExplainsWhy() {
        final RadarSettingsAccess access = RadarSettingsAccess.from(false);

        assertEquals(RadarSettingsAccess.FORBIDDEN_BY_SERVER, access);
        assertFalse(access.controlsActive());
        assertEquals("confluxmap.screen.config.radar.disabled_by_server", access.noticeKey());
        assertEquals("confluxmap.screen.config.radar.disabled_by_server", access.tooltipKey());
    }
}
