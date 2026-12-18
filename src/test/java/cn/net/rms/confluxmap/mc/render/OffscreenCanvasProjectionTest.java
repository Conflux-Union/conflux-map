package cn.net.rms.confluxmap.mc.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

//#if MC>=11904
//$$ import org.joml.Matrix4f;
//$$ import org.joml.Vector4f;
//#elseif MC<11904
import net.minecraft.util.math.Matrix4f;
import net.minecraft.util.math.Vector4f;
//#endif
import org.junit.jupiter.api.Test;

final class OffscreenCanvasProjectionTest {
    @Test
    void targetScissorMatchesTheCanvasYAxis() {
        assertEquals(928, RenderTargetState.targetScissorY(64, 32, 1024));
    }

    //#if MC>=12100
    //$$ /** Canvas rendering installs its own identity model-view, so its quads always sit on z=0. */
    //$$ private static final float CANVAS_DRAW_PLANE_Z = 0f;
    //#endif
    //#if MC>=12100
    //$$
    //$$ @Test
    //$$ void canvasProjectionContainsTheCanvasDrawPlane() throws Exception {
    //$$     final Matrix4f projection = canvasProjection();
    //$$     final Vector4f clip = projection.transform(
    //$$         new Vector4f(64f, 64f, CANVAS_DRAW_PLANE_Z, 1f)
    //$$     );
    //$$
    //$$     assertTrue(
    //$$         Math.abs(clip.z) <= Math.abs(clip.w),
    //$$         () -> "canvas draw plane is clipped: z=" + clip.z + ", w=" + clip.w
    //$$     );
    //$$ }
    //$$
    //$$ @Test
    //$$ void canvasProjectionKeepsGuiQuadsFrontFacing() throws Exception {
    //$$     final Matrix4f projection = canvasProjection();
    //$$     final Vector4f topLeft = project(projection, 0f, 128f);
    //$$     final Vector4f topRight = project(projection, 128f, 128f);
    //$$     final Vector4f bottomRight = project(projection, 128f, 0f);
    //$$     final float signedArea =
    //$$         (topRight.x - topLeft.x) * (bottomRight.y - topLeft.y)
    //$$             - (topRight.y - topLeft.y) * (bottomRight.x - topLeft.x);
    //$$
    //$$     assertTrue(
    //$$         signedArea > 0f,
    //$$         () -> "GUI quad becomes a culled clockwise face: signedArea=" + signedArea
    //$$     );
    //$$ }
    //$$
    //$$ private static Matrix4f canvasProjection() throws Exception {
    //$$     final var projection = OffscreenCanvas.class.getDeclaredMethod(
    //$$         "canvasProjection", int.class
    //$$     );
    //$$     projection.setAccessible(true);
    //$$     return (Matrix4f) projection.invoke(null, 128);
    //$$ }
    //$$
    //$$ private static Vector4f project(final Matrix4f projection, final float x, final float y) {
    //$$     final Vector4f clip = projection.transform(
    //$$         new Vector4f(x, y, CANVAS_DRAW_PLANE_Z, 1f)
    //$$     );
    //$$     return clip.div(clip.w);
    //$$ }
    //#elseif MC>=11904
    //$$ @Test
    //$$ void canvasProjectionContainsTheAtlasDrawPlane() throws Exception {
    //$$     final var method = OffscreenCanvas.class.getDeclaredMethod("canvasProjection", int.class);
    //$$     method.setAccessible(true);
    //$$     final Matrix4f projection = (Matrix4f) method.invoke(null, 128);
    //$$     final Vector4f clip = projection.transform(new Vector4f(
    //$$         64f, 64f, OffscreenCanvas.atlasDrawPlaneZ(), 1f
    //$$     ));
    //$$
    //$$     assertTrue(
    //$$         Math.abs(clip.z) <= Math.abs(clip.w),
    //$$         () -> "atlas draw plane is clipped: z=" + clip.z + ", w=" + clip.w
    //$$     );
    //$$ }
    //#else
    @Test
    void canvasProjectionContainsTheAtlasDrawPlane() throws Exception {
        final var method = OffscreenCanvas.class.getDeclaredMethod("canvasProjection", int.class);
        method.setAccessible(true);
        final Matrix4f projection = (Matrix4f) method.invoke(null, 128);
        final Vector4f clip = new Vector4f(
            64f, 64f, OffscreenCanvas.atlasDrawPlaneZ(), 1f
        );
        clip.transform(projection);

        assertTrue(
            Math.abs(clip.getZ()) <= Math.abs(clip.getW()),
            () -> "atlas draw plane is clipped: z=" + clip.getZ() + ", w=" + clip.getW()
        );
    }
    //#endif
}
