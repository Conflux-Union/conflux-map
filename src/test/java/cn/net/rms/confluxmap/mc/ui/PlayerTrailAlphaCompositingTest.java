package cn.net.rms.confluxmap.mc.ui;

//#if MC>=12105
//$$ import static org.junit.jupiter.api.Assertions.assertFalse;
//$$ import static org.junit.jupiter.api.Assertions.assertTrue;
//$$
//$$ import cn.net.rms.confluxmap.mc.render.GuiShapes;
//$$ import com.mojang.blaze3d.pipeline.RenderPipeline;
//#if MC>=260300
//$$ // Inactive //$$ lines pass through earlier links verbatim without mapping, so this
//$$ // import must already use the 26.3 package name.
//$$ import com.mojang.renderpearl.api.pipeline.ColorTargetState;
//#endif
//$$ import java.lang.reflect.Field;
//$$ import org.junit.jupiter.api.Test;
//#endif

final class PlayerTrailAlphaCompositingTest {
    //#if MC>=12105
    //$$ @Test
    //$$ void trailPipelineWritesFadingRgbButPreservesDestinationAlpha() throws Exception {
    //$$     final Field field = GuiShapes.class.getDeclaredField("GUI_PRESERVE_DESTINATION_ALPHA");
    //$$     field.setAccessible(true);
    //#if MC>=260400
    //$$     final RenderPipeline pipeline = ((net.minecraft.client.gui.GuiPipeline) field.get(null)).pipeline();
    //#else
    //$$     final RenderPipeline pipeline = (RenderPipeline) field.get(null);
    //#endif
    //#if MC>=260300
    //$$     // 26.3 replaced the per-channel write accessors with a writeMask bit field.
    //$$     final ColorTargetState state = pipeline.getColorTargetStates().get(0);
    //$$     assertTrue((state.writeMask() & ColorTargetState.WRITE_RED) != 0);
    //$$     assertTrue((state.writeMask() & ColorTargetState.WRITE_GREEN) != 0);
    //$$     assertTrue((state.writeMask() & ColorTargetState.WRITE_BLUE) != 0);
    //$$     assertTrue((state.writeMask() & ColorTargetState.WRITE_ALPHA) == 0);
    //#elseif MC>=260100
    //$$     assertTrue(pipeline.getColorTargetState().writeRed());
    //$$     assertTrue(pipeline.getColorTargetState().writeGreen());
    //$$     assertTrue(pipeline.getColorTargetState().writeBlue());
    //$$     assertFalse(pipeline.getColorTargetState().writeAlpha());
    //#else
    //$$     assertTrue(pipeline.isWriteColor());
    //$$     assertFalse(pipeline.isWriteAlpha());
    //#endif
    //$$ }
    //#endif
}
