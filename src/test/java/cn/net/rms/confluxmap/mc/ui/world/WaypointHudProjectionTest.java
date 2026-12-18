package cn.net.rms.confluxmap.mc.ui.world;

//#if MC>=12100
//$$ import static org.junit.jupiter.api.Assertions.assertFalse;
//$$ import static org.junit.jupiter.api.Assertions.assertTrue;
//$$
//$$ import cn.net.rms.confluxmap.core.waypoint.WaypointVerticalRelation;
//$$ import cn.net.rms.confluxmap.testsupport.BytecodeMethods;
//$$
//$$ import java.lang.reflect.Method;
//$$ import java.util.Arrays;
//$$ import org.joml.Matrix4f;
//$$ import org.joml.Quaternionf;
//$$ import org.joml.Vector4f;
//$$ import org.junit.jupiter.api.Test;
//#endif

final class WaypointHudProjectionTest {
    //#if MC>=12100
    //$$ @Test
    //$$ void cameraViewKeepsAForwardWaypointInsideClipSpaceAfterTurning() {
    //$$     final float yawDegrees = -90f;
    //$$     final Quaternionf cameraRotation = new Quaternionf().rotationYXZ(
    //$$         (float) Math.PI - (float) Math.toRadians(yawDegrees), 0f, 0f
    //$$     );
    //$$     final Matrix4f projection = new Matrix4f().perspective(
    //$$         (float) Math.toRadians(70.0), 1f, 0.05f, 1_000f
    //$$     );
    //$$     final Matrix4f label = new Matrix4f()
    //$$         .translate(10f, 0f, 0f)
    //$$         .rotate(cameraRotation);
    //$$     final Matrix4f cameraView = new Matrix4f().rotation(
    //$$         new Quaternionf(cameraRotation).conjugate()
    //$$     );
    //$$
    //$$     final Vector4f withCameraView = new Matrix4f(projection)
    //$$         .mul(cameraView)
    //$$         .mul(label)
    //$$         .transform(new Vector4f(0f, 0f, 0f, 1f));
    //$$     final Vector4f withIdentityView = new Matrix4f(projection)
    //$$         .mul(label)
    //$$         .transform(new Vector4f(0f, 0f, 0f, 1f));
    //$$
    //$$     assertTrue(insideClipSpace(withCameraView), "a waypoint straight ahead must be visible");
    //$$     assertFalse(
    //$$         insideClipSpace(withIdentityView),
    //$$         "resetting ModelView must reproduce the missing waypoint HUD after the camera turns"
    //$$     );
    //$$ }
    //$$
    //$$ @Test
    //$$ void positiveXBillboardScaleKeepsLabelQuadFrontFacing() {
    //$$     assertTrue(
    //$$         labelQuadSignedArea(1f) > 0f,
    //$$         "vanilla's modern billboard orientation must keep the waypoint quad front-facing"
    //$$     );
    //$$     assertFalse(
    //$$         labelQuadSignedArea(-1f) > 0f,
    //$$         "the legacy negative X scale reproduces the fully culled waypoint HUD on 1.21.1"
    //$$     );
    //$$ }
    //$$
    //$$ @Test
    //$$ void submittedHudDrawsTheVerticalRelationBadge() throws Exception {
    //$$     final Method drawIcon = Arrays.stream(WaypointLabelPainter.class.getDeclaredMethods())
    //$$         .filter(method -> method.getName().equals("drawIcon"))
    //$$         .findFirst()
    //$$         .orElseThrow();
    //$$     assertTrue(
    //$$         Arrays.asList(drawIcon.getParameterTypes()).contains(WaypointVerticalRelation.class),
    //$$         "the in-world waypoint icon must keep receiving the vertical relation"
    //$$     );
    //$$     assertTrue(
    //$$         BytecodeMethods.trace(WaypointLabelPainter.class, "drawIcon").contains("drawHeightBadge"),
    //$$         "the in-world waypoint HUD must draw the vertical-relation height badge"
    //$$     );
    //$$ }
    //$$
    //$$ private static float labelQuadSignedArea(final float xScale) {
    //$$     final Vector4f topLeft = new Vector4f(0f, -1f, -10f, 1f);
    //$$     final Vector4f topRight = new Vector4f(xScale, -1f, -10f, 1f);
    //$$     final Vector4f bottomRight = new Vector4f(xScale, 0f, -10f, 1f);
    //$$     final Matrix4f projection = new Matrix4f().perspective(
    //$$         (float) Math.toRadians(70.0), 1f, 0.05f, 1_000f
    //$$     );
    //$$     projection.transform(topLeft).div(topLeft.w);
    //$$     projection.transform(topRight).div(topRight.w);
    //$$     projection.transform(bottomRight).div(bottomRight.w);
    //$$     return (topRight.x - topLeft.x) * (bottomRight.y - topLeft.y)
    //$$         - (topRight.y - topLeft.y) * (bottomRight.x - topLeft.x);
    //$$ }
    //$$
    //$$ private static boolean insideClipSpace(final Vector4f clip) {
    //$$     return clip.w > 0f
    //$$         && Math.abs(clip.x) <= clip.w
    //$$         && Math.abs(clip.y) <= clip.w
    //$$         && Math.abs(clip.z) <= clip.w;
    //$$ }
    //#endif
}
