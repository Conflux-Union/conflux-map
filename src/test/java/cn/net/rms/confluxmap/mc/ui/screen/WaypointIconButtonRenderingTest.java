package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

final class WaypointIconButtonRenderingTest {
    @Test
    void itemChoiceButtonsRespectTheRetainedRenderingBoundary() {
        //#if MC>=260200
        //$$ assertEquals(
        //$$     "Diamond",
        //$$     WaypointIconPickerScreen.itemChoiceButtonMessage("Diamond").getString(),
        //$$     "26.2 can retain the accessible item name because its item layer fully covers it"
        //$$ );
        //#else
        assertEquals(
            "",
            WaypointIconPickerScreen.itemChoiceButtonMessage("Diamond").getString(),
            "1.17.1 through 26.1.2 must not draw fallback text behind the item model"
        );
        //#endif
    }
}
