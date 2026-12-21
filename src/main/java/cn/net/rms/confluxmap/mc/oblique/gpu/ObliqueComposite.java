package cn.net.rms.confluxmap.mc.oblique.gpu;

import cn.net.rms.confluxmap.mc.render.GuiShapes;
import cn.net.rms.confluxmap.mc.render.TextureBinds;
import net.minecraft.client.util.math.MatrixStack;
//#if MC>=12111
//$$ import com.mojang.blaze3d.textures.GpuTextureView;
//#elseif MC>=12108
//$$ import com.mojang.blaze3d.textures.GpuTextureView;
//#elseif MC>=12105
//$$ import com.mojang.blaze3d.textures.GpuTexture;
//#endif

/**
 * GUI-stage compositing helper for Full Mode GPU backends (M5).
 *
 * <p>Draws the backend's offscreen RGBA color texture over the full map viewport at
 * {@code (0, 0, viewportWidth, viewportHeight)} through the shared GUI textured-quad path so
 * version-specific batch recording, blending, and scissoring stay consistent with the CPU tile
 * renderer. OpenGL framebuffer and Vulkan render-target rows both run bottom-up relative to GUI
 * rows, so the vertical UVs are flipped ({@code v0 = 1}, {@code v1 = 0}).
 */
public final class ObliqueComposite {
    private ObliqueComposite() {
    }

    /**
     * Composites the offscreen color texture at full viewport size. Render thread only; must run
     * in the GUI stage so retained GUI renderers replay the quad with the screen projection.
     */
    //#if MC>=12111
    //$$ public static void draw(
    //$$     final MatrixStack matrices,
    //$$     final GpuTextureView colorTexture,
    //$$     final float viewportWidth,
    //$$     final float viewportHeight
    //$$ ) {
    //$$     if (colorTexture == null || viewportWidth <= 0f || viewportHeight <= 0f) {
    //$$         return;
    //$$     }
    //$$     TextureBinds.beginTexturedQuads();
    //$$     TextureBinds.bindTextureLinear(colorTexture);
    //$$     GuiShapes.drawQuad(matrices, 0f, 0f, viewportWidth, viewportHeight, 0f, 1f, 1f, 0f);
    //$$ }
    //#elseif MC>=12108
    //$$ public static void draw(
    //$$     final MatrixStack matrices,
    //$$     final GpuTextureView colorTexture,
    //$$     final float viewportWidth,
    //$$     final float viewportHeight
    //$$ ) {
    //$$     if (colorTexture == null || viewportWidth <= 0f || viewportHeight <= 0f) {
    //$$         return;
    //$$     }
    //$$     TextureBinds.beginTexturedQuads();
    //$$     TextureBinds.bindTexture(colorTexture);
    //$$     GuiShapes.drawQuad(matrices, 0f, 0f, viewportWidth, viewportHeight, 0f, 1f, 1f, 0f);
    //$$ }
    //#elseif MC>=12105
    //$$ public static void draw(
    //$$     final MatrixStack matrices,
    //$$     final GpuTexture colorTexture,
    //$$     final float viewportWidth,
    //$$     final float viewportHeight
    //$$ ) {
    //$$     if (colorTexture == null || viewportWidth <= 0f || viewportHeight <= 0f) {
    //$$         return;
    //$$     }
    //$$     TextureBinds.beginTexturedQuads();
    //$$     TextureBinds.bindTexture(colorTexture);
    //$$     GuiShapes.drawQuad(matrices, 0f, 0f, viewportWidth, viewportHeight, 0f, 1f, 1f, 0f);
    //$$ }
    //#else
    public static void draw(
        final MatrixStack matrices,
        final int colorTextureGlId,
        final float viewportWidth,
        final float viewportHeight
    ) {
        if (colorTextureGlId <= 0 || viewportWidth <= 0f || viewportHeight <= 0f) {
            return;
        }
        TextureBinds.beginTexturedQuads();
        TextureBinds.bindTexture(colorTextureGlId);
        GuiShapes.drawQuad(matrices, 0f, 0f, viewportWidth, viewportHeight, 0f, 1f, 1f, 0f);
    }
    //#endif
}
