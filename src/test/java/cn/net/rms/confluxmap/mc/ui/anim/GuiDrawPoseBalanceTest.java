package cn.net.rms.confluxmap.mc.ui.anim;

import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import cn.net.rms.confluxmap.mc.ui.screen.ConfluxScreen;
import cn.net.rms.confluxmap.testsupport.BytecodeMethods;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Pins the shape that keeps GuiDraw's context pose balanced on 1.21.8+, where GuiDraw owns its
 * own MatrixStack while the vanilla DrawContext owns a JOML Matrix3x2fStack. An unbalanced
 * fold/pop consumed one context-pose level per push/pop pair until JOML threw at the bottom of
 * the stack, and the per-frame waypoint-label caller turned that into a crash, so the shape is
 * pinned here against the compiled class of each version.
 */
final class GuiDrawPoseBalanceTest {
    @Test
    void revealFrameFoldsTheContextPoseAroundTheScreenTransform() throws IOException {
        final List<String> begin = BytecodeMethods.trace(ConfluxScreen.class, "beginRevealFrame");
        final int foldAt = begin.indexOf("applyToContextPose");
        assertTrue(
            foldAt >= 0 && begin.indexOf("beginScreenTransform") > foldAt,
            "the pose fold must push its level before the screen transform re-folds onto it"
        );
        final List<String> end = BytecodeMethods.trace(ConfluxScreen.class, "endRevealFrame");
        final int restoreAt = end.indexOf("restoreContextPose");
        assertTrue(
            restoreAt >= 0 && end.indexOf("endScreenTransform") > restoreAt,
            "the context pose level must be popped before the screen transform's stack level is"
        );
    }

    //#if MC>=12108
    //$$ @Test
    //$$ void pushTransformPushesTheContextPoseBeforeFolding() throws IOException {
    //$$     final List<String> push = BytecodeMethods.trace(GuiDraw.class, "pushTransform");
    //$$     final int pushAt = push.indexOf("pushMatrix");
    //$$     assertTrue(
    //$$         pushAt >= 0 && push.indexOf("foldContextPose") > pushAt,
    //$$         "pushTransform must push a context pose level and then fold the transform onto it,"
    //$$             + " or context-routed draws ignore the transform and popTransform drains the JOML stack"
    //$$     );
    //$$ }
    //$$
    //$$ @Test
    //$$ void midScopeMutationsReachContextRoutedDraws() throws IOException {
    //$$     assertTrue(
    //$$         BytecodeMethods.trace(GuiDraw.class, "translate").contains("foldContextPose"),
    //$$         "translate must re-fold the pose so mid-scope translations reach context-routed draws"
    //$$     );
    //$$     assertTrue(
    //$$         BytecodeMethods.trace(GuiDraw.class, "scale").contains("foldContextPose"),
    //$$         "scale must re-fold the pose so mid-scope scales reach context-routed draws"
    //$$     );
    //$$ }
    //$$
    //$$ @Test
    //$$ void popTransformPopsThePushedContextPoseLevel() throws IOException {
    //$$     assertTrue(
    //$$         BytecodeMethods.trace(GuiDraw.class, "popTransform").contains("popMatrix"),
    //$$         "popTransform must pop the context pose level, or every push/pop pair drains the JOML stack"
    //$$     );
    //$$ }
    //#endif
}
