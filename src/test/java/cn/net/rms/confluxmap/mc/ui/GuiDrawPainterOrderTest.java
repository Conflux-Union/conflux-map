package cn.net.rms.confluxmap.mc.ui;

//#if MC<12104
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
//#else
//$$ import static org.junit.jupiter.api.Assertions.assertThrows;
//#endif

import cn.net.rms.confluxmap.mc.render.GuiShapes;
import org.junit.jupiter.api.Test;

final class GuiDrawPainterOrderTest {
    @Test
    void depthBarrierExistsOnlyWhileVanillaItemsUseGuiDepth() {
        //#if MC<12104
        assertDoesNotThrow(() -> GuiShapes.class.getDeclaredMethod("clearGuiDepth"));
        //#else
        //$$ assertThrows(
        //$$     NoSuchMethodException.class,
        //$$     () -> GuiShapes.class.getDeclaredMethod("clearGuiDepth")
        //$$ );
        //#endif
    }
}
