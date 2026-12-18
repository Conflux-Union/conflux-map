package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class FullscreenMapSettingsButtonTest {
    @Test
    void waypointGroupWrapsBeforeTheBottomOfAShortMap() {
        assertEquals(5, FullscreenMapScreen.waypointGroupRows(95, 240));
        assertTrue(FullscreenMapScreen.waypointGroupRows(95, 280) >= 7);
    }
}
