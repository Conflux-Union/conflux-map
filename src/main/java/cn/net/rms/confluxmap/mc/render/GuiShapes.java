package cn.net.rms.confluxmap.mc.render;

import cn.net.rms.confluxmap.core.util.Argb;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.List;
import java.util.Optional;
//#if MC>=260100
//$$ import com.mojang.blaze3d.pipeline.ColorTargetState;
//#endif
//#if MC>=260400
//$$ import net.minecraft.client.gui.GuiPipeline;
//$$ import net.minecraft.client.renderer.pipeline.variant.GuiRenderPipelineVariant;
//#elseif MC>=12105
//$$ import com.mojang.blaze3d.pipeline.RenderPipeline;
//#if MC>=260100 && MC<260200
//$$ import com.mojang.blaze3d.shaders.UniformType;
//#elseif MC<260100
//$$ import net.minecraft.client.gl.UniformType;
//#endif
//$$ import net.minecraft.client.gl.RenderPipelines;
//#elseif MC>=12103
//$$ import net.minecraft.client.gl.ShaderProgramKeys;
//#endif
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.GameRenderer;
import net.minecraft.client.render.VertexFormats;
import net.minecraft.client.util.math.MatrixStack;
//#if MC<12104
import org.lwjgl.opengl.GL11;
//#endif
//#if MC>=11904
//$$ import org.joml.Matrix4f;
//#else
import net.minecraft.util.math.Matrix4f;
//#endif
//#if MC>=11900
//$$ import org.joml.Quaternionf;
//#else
import net.minecraft.util.math.Vec3f;
//#endif

/**
 * Flat GUI and world-space shape emission shared by the screens, HUD, radar, and world
 * overlay passes. Render thread only; every call here assumes a current GL context. The
 * version differences live in {@link Mesh} (batch setup/teardown) and in the extra
 * mappings for the {@code GameRenderer} shader accessors, so the geometry is one shared
 * copy across every supported Minecraft version.
 */
public final class GuiShapes {
    //#if MC>=260400
    //$$ private static final GuiPipeline GUI_PIPELINE = GuiPipeline.DEFAULT;
    //$$ private static final GuiPipeline GUI_TEXTURED_PIPELINE = GuiPipeline.TEXTURED;
    //$$ private static final GuiPipeline GUI_PRESERVE_DESTINATION_ALPHA =
    //$$     createGuiPreserveDestinationAlphaPipeline();
    //$$ private static final GuiPipeline GUI_REPLACE = createGuiReplacePipeline();
    //#elseif MC>=12105
    //$$ private static final RenderPipeline GUI_PIPELINE = RenderPipelines.GUI;
    //$$ private static final RenderPipeline GUI_TEXTURED_PIPELINE = RenderPipelines.GUI_TEXTURED;
    //$$ private static final RenderPipeline GUI_PRESERVE_DESTINATION_ALPHA =
    //$$     createGuiPreserveDestinationAlphaPipeline();
    //$$ private static final RenderPipeline GUI_REPLACE = createGuiReplacePipeline();
    //#endif

    /**
     * Alpha multiplier of the interface transitions' reveal frames, applied to every color
     * emitted here so a fading screen scales its fills, tints, and textures alike. Set only
     * through {@code GuiDraw.beginReveal}/{@code endReveal}, which pair it in a try/finally;
     * 1 keeps every color on the unchanged fast path. Render thread only.
     */
    private static float revealAlpha = 1.0f;

    public static void setRevealAlpha(final float alpha) {
        revealAlpha = Math.max(0.0f, Math.min(1.0f, alpha));
    }

    public static float revealAlpha() {
        return revealAlpha;
    }

    private static int reveal(final int argbColor) {
        return revealAlpha == 1.0f ? argbColor : Argb.scaleAlpha(argbColor, revealAlpha);
    }

    //#if MC<12104
    public static void clearGuiDepth() {
    //#if MC>=12103
    //$$     RenderSystem.clear(GL11.GL_DEPTH_BUFFER_BIT);
    //#else
        RenderSystem.clear(GL11.GL_DEPTH_BUFFER_BIT, MinecraftClient.IS_SYSTEM_MAC);
    //#endif
    }
    //#endif

    public static void rotateZ(final MatrixStack matrices, final float degrees) {
        //#if MC>=260300
        //$$ // 26.3 dropped mulPose(Quaternionf); rotate through a matrix instead.
        //$$ matrices.mulPose(new org.joml.Matrix4f().rotation(
        //$$     new Quaternionf().rotationZ((float) Math.toRadians(degrees))));
        //#elseif MC>=11900
        //$$ matrices.multiply(new Quaternionf().rotationZ((float) Math.toRadians(degrees)));
        //#else
        matrices.multiply(Vec3f.POSITIVE_Z.getDegreesQuaternion(degrees));
        //#endif
    }

    /**
     * Draws one axis-aligned textured quad in GUI space. Must be called between
     * {@link TextureBinds#beginTexturedQuads()} and a bound texture ({@link TextureBinds#bindTexture(int)}).
     */
    public static void drawQuad(
        final MatrixStack matrices,
        final float x,
        final float y,
        final float width,
        final float height,
        final float u0,
        final float v0,
        final float u1,
        final float v1
    ) {
        if (revealAlpha != 1.0f) {
            // POSITION_TEXTURE carries no per-vertex color, so a reveal frame reroutes
            // through the tinted twin instead of touching global shader color state.
            drawTintedQuad(
                matrices, x, y, width, height, u0, v0, u1, v1,
                Argb.scaleAlpha(0xFFFFFFFF, revealAlpha)
            );
            return;
        }
        final var model = matrices.peek().getModel();
        //#if MC>=12105
        //$$ final Mesh mesh = Mesh.beginGui(Mesh.Mode.QUADS, Mesh.tintedTextureFormat());
        //$$ mesh.tintedVertex(model, x, y + height, 0, u0, v1, 1f, 1f, 1f, 1f);
        //$$ mesh.tintedVertex(model, x + width, y + height, 0, u1, v1, 1f, 1f, 1f, 1f);
        //$$ mesh.tintedVertex(model, x + width, y, 0, u1, v0, 1f, 1f, 1f, 1f);
        //$$ mesh.tintedVertex(model, x, y, 0, u0, v0, 1f, 1f, 1f, 1f);
        //$$ mesh.drawGui(GUI_TEXTURED_PIPELINE);
        //#else
        final Mesh mesh = Mesh.begin(Mesh.Mode.QUADS, VertexFormats.POSITION_TEXTURE);
        mesh.vertex(model, x, y + height, 0).texture(u0, v1).next();
        mesh.vertex(model, x + width, y + height, 0).texture(u1, v1).next();
        mesh.vertex(model, x + width, y, 0).texture(u1, v0).next();
        mesh.vertex(model, x, y, 0).texture(u0, v0).next();
        mesh.draw();
        //#endif
    }

    /**
     * Self-contained (sets its own shader/blend, unlike {@link #drawQuad} which expects
     * {@link TextureBinds#beginTexturedQuads()} to have been called by a tile-drawing loop) single-texture
     * quad with a per-vertex ARGB tint, multiplied over the sampled texture color. Used for radar
     * entity icons: alpha carries the above/below elevation fade, RGB carries the brightness dim,
     * matching the plain {@link #fillRect}/{@link #fillTriangle}/{@link #drawRing} markers'
     * per-call convention.
     */
    public static void drawTintedQuad(
        final MatrixStack matrices,
        final float x,
        final float y,
        final float width,
        final float height,
        final float u0,
        final float v0,
        final float u1,
        final float v1,
        final int argbColor
    ) {
        //#if MC<12105
        useTintedTextureShader();
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        //#endif
        final int revealedColor = reveal(argbColor);
        final float a = Argb.alpha(revealedColor) / 255f;
        final float r = Argb.red(revealedColor) / 255f;
        final float g = Argb.green(revealedColor) / 255f;
        final float b = Argb.blue(revealedColor) / 255f;
        final var model = matrices.peek().getModel();
        final Mesh mesh = Mesh.beginGui(Mesh.Mode.QUADS, Mesh.tintedTextureFormat());
        mesh.tintedVertex(model, x, y + height, 0, u0, v1, r, g, b, a);
        mesh.tintedVertex(model, x + width, y + height, 0, u1, v1, r, g, b, a);
        mesh.tintedVertex(model, x + width, y, 0, u1, v0, r, g, b, a);
        mesh.tintedVertex(model, x, y, 0, u0, v0, r, g, b, a);
        //#if MC>=12105
        //$$ mesh.drawGui(GUI_TEXTURED_PIPELINE);
        //#else
        mesh.draw();
        //#endif
    }

    /**
     * Draws a dark texture-alpha silhouette expanded by {@code radius} GUI pixels. The textured
     * shader multiplies sampled RGB rather than replacing it, so this helper deliberately emits
     * black vertices and accepts opacity only. All shifted copies share one mesh submission;
     * drawing the original texture afterward covers the dark interior, leaving only the contour
     * around non-transparent pixels.
     */
    public static void drawDarkTextureOutline(
        final MatrixStack matrices,
        final float x,
        final float y,
        final float width,
        final float height,
        final float u0,
        final float v0,
        final float u1,
        final float v1,
        final int radius,
        final float opacity
    ) {
        if (radius <= 0) {
            return;
        }
        //#if MC<12105
        useTintedTextureShader();
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        //#endif
        final int diameter = radius * 2 + 1;
        final int copies = diameter * diameter - 1;
        // All shifted silhouettes can cover the same target pixel. Give each draw only the
        // per-layer alpha that converges on the requested fade after source-over accumulation.
        final float a = Argb.alphaForRepeatedOverdraw(opacity * revealAlpha, copies);
        final var model = matrices.peek().getModel();
        final Mesh mesh = Mesh.beginGui(Mesh.Mode.QUADS, Mesh.tintedTextureFormat());
        for (int offsetY = -radius; offsetY <= radius; offsetY++) {
            for (int offsetX = -radius; offsetX <= radius; offsetX++) {
                if (offsetX == 0 && offsetY == 0) {
                    continue;
                }
                final float left = x + offsetX;
                final float top = y + offsetY;
                mesh.tintedVertex(model, left, top + height, 0, u0, v1, 0f, 0f, 0f, a);
                mesh.tintedVertex(model, left + width, top + height, 0, u1, v1, 0f, 0f, 0f, a);
                mesh.tintedVertex(model, left + width, top, 0, u1, v0, 0f, 0f, 0f, a);
                mesh.tintedVertex(model, left, top, 0, u0, v0, 0f, 0f, 0f, a);
            }
        }
        //#if MC>=12105
        //$$ mesh.drawGui(GUI_TEXTURED_PIPELINE);
        //#else
        mesh.draw();
        //#endif
    }

    /** Maps one horizontal texture strip clockwise around a circular frame. */
    public static void drawTexturedRing(
        final MatrixStack matrices,
        final float centerX,
        final float centerY,
        final float outerRadius,
        final float thickness,
        final float u0,
        final float v0,
        final float u1,
        final float v1,
        final int argbColor
    ) {
        //#if MC<12105
        useTintedTextureShader();
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        //#endif
        final int segments = Math.max(32, (int) Math.ceil(outerRadius * Math.PI / 2));
        final float innerRadius = Math.max(0f, outerRadius - thickness);
        final int revealedColor = reveal(argbColor);
        final float a = Argb.alpha(revealedColor) / 255f;
        final float r = Argb.red(revealedColor) / 255f;
        final float g = Argb.green(revealedColor) / 255f;
        final float b = Argb.blue(revealedColor) / 255f;
        final var model = matrices.peek().getModel();
        final Mesh mesh = Mesh.beginGui(Mesh.Mode.QUADS, Mesh.tintedTextureFormat());
        for (int i = 0; i < segments; i++) {
            final float p0 = i / (float) segments;
            final float p1 = (i + 1) / (float) segments;
            final double angle0 = -Math.PI / 2.0 + p0 * Math.PI * 2.0;
            final double angle1 = -Math.PI / 2.0 + p1 * Math.PI * 2.0;
            final float sin0 = (float) Math.sin(angle0);
            final float cos0 = (float) Math.cos(angle0);
            final float sin1 = (float) Math.sin(angle1);
            final float cos1 = (float) Math.cos(angle1);
            final float texU0 = u0 + (u1 - u0) * p0;
            final float texU1 = u0 + (u1 - u0) * p1;

            texturedVertex(
                mesh, model,
                centerX + cos0 * innerRadius, centerY + sin0 * innerRadius,
                texU0, v1, r, g, b, a
            );
            texturedVertex(
                mesh, model,
                centerX + cos1 * innerRadius, centerY + sin1 * innerRadius,
                texU1, v1, r, g, b, a
            );
            texturedVertex(
                mesh, model,
                centerX + cos1 * outerRadius, centerY + sin1 * outerRadius,
                texU1, v0, r, g, b, a
            );
            texturedVertex(
                mesh, model,
                centerX + cos0 * outerRadius, centerY + sin0 * outerRadius,
                texU0, v0, r, g, b, a
            );
        }
        drawGuiTexturedMesh(mesh);
    }

    private static void texturedVertex(
        final Mesh mesh,
        //#if MC>=11904
        //$$ final org.joml.Matrix4f model,
        //#else
        final Matrix4f model,
        //#endif
        final float x,
        final float y,
        final float u,
        final float v,
        final float r,
        final float g,
        final float b,
        final float a
    ) {
        mesh.tintedVertex(model, x, y, 0, u, v, r, g, b, a);
    }

    private static void drawGuiTexturedMesh(final Mesh mesh) {
        //#if MC>=12105
        //$$ mesh.drawGui(GUI_TEXTURED_PIPELINE);
        //#else
        mesh.draw();
        //#endif
    }

    /**
     * Draws already-projected textured model quads into the current target. The array uses
     * {@code x,y,z,u,v} per vertex and must contain complete groups of four vertices.
     */
    public static void drawProjectedTexturedQuads(
        final MatrixStack matrices,
        final float[] vertices,
        final int argbColor
    ) {
        if (vertices.length == 0) {
            return;
        }
        if (vertices.length % 20 != 0) {
            throw new IllegalArgumentException("projected textured quads require 20 floats per quad");
        }
        //#if MC<12105
        useTintedTextureShader();
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        //#endif
        final int revealedColor = reveal(argbColor);
        final float a = Argb.alpha(revealedColor) / 255f;
        final float r = Argb.red(revealedColor) / 255f;
        final float g = Argb.green(revealedColor) / 255f;
        final float b = Argb.blue(argbColor) / 255f;
        final var model = matrices.peek().getModel();
        final Mesh mesh = Mesh.beginGui(Mesh.Mode.QUADS, Mesh.tintedTextureFormat());
        for (int i = 0; i < vertices.length; i += 5) {
            mesh.tintedVertex(
                model, vertices[i], vertices[i + 1], vertices[i + 2],
                vertices[i + 3], vertices[i + 4], r, g, b, a
            );
        }
        //#if MC>=12105
        //$$ mesh.drawGui(GUI_TEXTURED_PIPELINE);
        //#else
        mesh.draw();
        //#endif
    }

    /** Replaces one rectangle in the current render target with fully transparent pixels. */
    public static void clearTargetRect(
        final MatrixStack matrices,
        final float x,
        final float y,
        final float width,
        final float height
    ) {
        //#if MC<12105
        useColorShader();
        RenderSystem.disableBlend();
        //#endif
        final var model = matrices.peek().getModel();
        final Mesh mesh = Mesh.beginGui(Mesh.Mode.QUADS, VertexFormats.POSITION_COLOR);
        appendRect(mesh, model, x, y, width, height, 0);
        //#if MC>=12105
        //$$ mesh.drawGui(GUI_REPLACE);
        //#else
        mesh.draw();
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        //#endif
    }

    /** Flat-colored filled triangle in GUI space (player arrow etc.). */
    public static void fillTriangle(
        final MatrixStack matrices,
        final float x0, final float y0,
        final float x1, final float y1,
        final float x2, final float y2,
        final int argbColor
    ) {
        //#if MC<12105
        useColorShader();
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        //#endif
        final int revealedColor = reveal(argbColor);
        final float a = Argb.alpha(revealedColor) / 255f;
        final float r = Argb.red(revealedColor) / 255f;
        final float g = Argb.green(revealedColor) / 255f;
        final float b = Argb.blue(revealedColor) / 255f;
        final var model = matrices.peek().getModel();
        //#if MC>=12105
        //$$ final Mesh mesh = Mesh.beginGui(Mesh.Mode.QUADS, VertexFormats.POSITION_COLOR);
        //#else
        final Mesh mesh = Mesh.begin(Mesh.Mode.TRIANGLES, VertexFormats.POSITION_COLOR);
        //#endif
        mesh.vertex(model, x0, y0, 0).color(r, g, b, a).next();
        mesh.vertex(model, x1, y1, 0).color(r, g, b, a).next();
        mesh.vertex(model, x2, y2, 0).color(r, g, b, a).next();
        //#if MC>=12105
        //$$ mesh.vertex(model, x2, y2, 0).color(r, g, b, a).next();
        //$$ // Callers pass either winding (compare the two halves of a StructureMarkerRenderer
        //$$ // diamond), and 1.21.5 pipelines cull back faces. Emitting both windings of a flat
        //$$ // triangle costs nothing at raster time: exactly one of them survives the cull.
        //$$ mesh.vertex(model, x2, y2, 0).color(r, g, b, a).next();
        //$$ mesh.vertex(model, x1, y1, 0).color(r, g, b, a).next();
        //$$ mesh.vertex(model, x0, y0, 0).color(r, g, b, a).next();
        //$$ mesh.vertex(model, x0, y0, 0).color(r, g, b, a).next();
        //$$ mesh.drawGui(GUI_PIPELINE);
        //#else
        // Callers pass either winding, and this immediate path inherits the global cull state
        // (enabled during HUD passes). Disable it for the draw like the disk fan below does.
        RenderSystem.disableCull();
        mesh.draw();
        RenderSystem.enableCull();
        //#endif
    }

    /**
     * Small pixel-style diamond with a top-left highlight, lower-right shading, and a restrained
     * drop shadow. Every layer is appended to one mesh so dense radar views still issue one draw.
     */
    public static void fillBeveledDiamond(
        final MatrixStack matrices,
        final float centerX,
        final float centerY,
        final float radius,
        final int argbColor
    ) {
        //#if MC<12105
        useColorShader();
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        //#endif
        final var model = matrices.peek().getModel();
        final Mesh mesh = Mesh.beginGui(Mesh.Mode.QUADS, VertexFormats.POSITION_COLOR);
        final int revealedColor = reveal(argbColor);
        final int dropShadow = Argb.scaleAlpha(
            0xA0000000, Argb.alpha(revealedColor) / 255f
        );
        appendDiamond(
            mesh, model, centerX + 0.5f, centerY + 0.5f,
            Math.max(0f, radius - 0.25f), dropShadow
        );
        final int topLeft = Argb.blendOver(revealedColor, 0x70FFFFFF);
        final int topRight = Argb.blendOver(revealedColor, 0x28FFFFFF);
        final int bottomRight = Argb.scale(revealedColor, 0.5f);
        final int bottomLeft = Argb.scale(revealedColor, 0.72f);
        appendTriangleQuad(
            mesh, model,
            centerX, centerY - radius,
            centerX - radius, centerY,
            centerX, centerY,
            topLeft
        );
        appendTriangleQuad(
            mesh, model,
            centerX, centerY - radius,
            centerX, centerY,
            centerX + radius, centerY,
            topRight
        );
        appendTriangleQuad(
            mesh, model,
            centerX, centerY + radius,
            centerX + radius, centerY,
            centerX, centerY,
            bottomRight
        );
        appendTriangleQuad(
            mesh, model,
            centerX, centerY + radius,
            centerX, centerY,
            centerX - radius, centerY,
            bottomLeft
        );
        //#if MC>=12105
        //$$ mesh.drawGui(GUI_PIPELINE);
        //#else
        mesh.draw();
        //#endif
    }

    private static void appendDiamond(
        final Mesh mesh,
        final Matrix4f model,
        final float centerX,
        final float centerY,
        final float radius,
        final int argbColor
    ) {
        appendColoredVertex(mesh, model, centerX, centerY + radius, argbColor);
        appendColoredVertex(mesh, model, centerX + radius, centerY, argbColor);
        appendColoredVertex(mesh, model, centerX, centerY - radius, argbColor);
        appendColoredVertex(mesh, model, centerX - radius, centerY, argbColor);
    }

    private static void appendTriangleQuad(
        final Mesh mesh,
        final Matrix4f model,
        final float x0,
        final float y0,
        final float x1,
        final float y1,
        final float x2,
        final float y2,
        final int argbColor
    ) {
        appendColoredVertex(mesh, model, x0, y0, argbColor);
        appendColoredVertex(mesh, model, x1, y1, argbColor);
        appendColoredVertex(mesh, model, x2, y2, argbColor);
        appendColoredVertex(mesh, model, x2, y2, argbColor);
    }

    private static void appendColoredVertex(
        final Mesh mesh,
        final Matrix4f model,
        final float x,
        final float y,
        final int argbColor
    ) {
        mesh.vertex(model, x, y, 0).color(
            Argb.red(argbColor) / 255f,
            Argb.green(argbColor) / 255f,
            Argb.blue(argbColor) / 255f,
            Argb.alpha(argbColor) / 255f
        ).next();
    }

    /**
     * Textured disk sampling an {@link OffscreenCanvas}: rim UVs walk the unit circle
     * around (0.5, 0.5), V flipped because FBO row 0 is the bottom. The currently bound
     * texture must be the canvas contents; call between {@link TextureBinds#beginTexturedQuads()} and
     * a bound texture.
     */
    public static void drawTexturedDisk(
        final MatrixStack matrices,
        final float centerX,
        final float centerY,
        final float radius
    ) {
        if (revealAlpha != 1.0f) {
            // The untinted fan has no per-vertex color to scale; reroute through the
            // tinted twin so a reveal frame fades the composite.
            drawTexturedDisk(
                matrices, centerX, centerY, radius,
                Argb.scaleAlpha(0xFFFFFFFF, revealAlpha)
            );
            return;
        }
        drawTexturedDisk(matrices, centerX, centerY, radius, 0xFFFFFFFF);
    }

    /**
     * Tinted twin of the disk fan: an ARGB tint multiplied over the sampled canvas. The
     * minimap HUD passes its fade alpha; a reveal frame scales the tint here.
     */
    public static void drawTexturedDisk(
        final MatrixStack matrices,
        final float centerX,
        final float centerY,
        final float radius,
        final int argbTint
    ) {
        final int revealedTint = reveal(argbTint);
        final boolean opaque = revealedTint == 0xFFFFFFFF;
        final float a = Argb.alpha(revealedTint) / 255f;
        final float r = Argb.red(revealedTint) / 255f;
        final float g = Argb.green(revealedTint) / 255f;
        final float b = Argb.blue(revealedTint) / 255f;
        final var model = matrices.peek().getModel();
        //#if MC>=12105
        //$$ final Mesh mesh = Mesh.beginGui(Mesh.Mode.QUADS, Mesh.tintedTextureFormat());
        //$$ final int segments = 48;
        //$$ for (int i = 0; i < segments; i++) {
        //$$     final double angle0 = 2.0 * Math.PI * i / segments;
        //$$     final double angle1 = 2.0 * Math.PI * (i + 1) / segments;
        //$$     final float cos0 = (float) Math.cos(angle0);
        //$$     final float sin0 = (float) Math.sin(angle0);
        //$$     final float cos1 = (float) Math.cos(angle1);
        //$$     final float sin1 = (float) Math.sin(angle1);
        //$$     // Wound backwards through the segment so the fan matches the front-facing
        //$$     // order of fillRect; the legacy path called disableCull here instead.
        //$$     if (opaque) {
        //$$         mesh.tintedVertex(model, centerX, centerY, 0, 0.5f, 0.5f, 1f, 1f, 1f, 1f);
        //$$         mesh.tintedVertex(
        //$$             model, centerX + cos1 * radius, centerY + sin1 * radius, 0,
        //$$             0.5f + 0.5f * cos1, 0.5f - 0.5f * sin1, 1f, 1f, 1f, 1f
        //$$         );
        //$$         mesh.tintedVertex(
        //$$             model, centerX + cos0 * radius, centerY + sin0 * radius, 0,
        //$$             0.5f + 0.5f * cos0, 0.5f - 0.5f * sin0, 1f, 1f, 1f, 1f
        //$$         );
        //$$         mesh.tintedVertex(model, centerX, centerY, 0, 0.5f, 0.5f, 1f, 1f, 1f, 1f);
        //$$     } else {
        //$$         mesh.tintedVertex(model, centerX, centerY, 0, 0.5f, 0.5f, r, g, b, a);
        //$$         mesh.tintedVertex(
        //$$             model, centerX + cos1 * radius, centerY + sin1 * radius, 0,
        //$$             0.5f + 0.5f * cos1, 0.5f - 0.5f * sin1, r, g, b, a
        //$$         );
        //$$         mesh.tintedVertex(
        //$$             model, centerX + cos0 * radius, centerY + sin0 * radius, 0,
        //$$             0.5f + 0.5f * cos0, 0.5f - 0.5f * sin0, r, g, b, a
        //$$         );
        //$$         mesh.tintedVertex(model, centerX, centerY, 0, 0.5f, 0.5f, r, g, b, a);
        //$$     }
        //$$ }
        //$$ mesh.drawGui(GUI_TEXTURED_PIPELINE);
        //#else
        RenderSystem.disableCull();
        if (opaque) {
            final Mesh mesh = Mesh.begin(Mesh.Mode.TRIANGLE_FAN, VertexFormats.POSITION_TEXTURE);
            mesh.vertex(model, centerX, centerY, 0).texture(0.5f, 0.5f).next();
            final int segments = 48;
            for (int i = 0; i <= segments; i++) {
                final double angle = 2.0 * Math.PI * i / segments;
                final float cos = (float) Math.cos(angle);
                final float sin = (float) Math.sin(angle);
                mesh.vertex(model, centerX + cos * radius, centerY + sin * radius, 0)
                    .texture(0.5f + 0.5f * cos, 0.5f - 0.5f * sin).next();
            }
            mesh.draw();
        } else {
            useTintedTextureShader();
            RenderSystem.enableBlend();
            RenderSystem.defaultBlendFunc();
            final Mesh mesh = Mesh.begin(Mesh.Mode.TRIANGLE_FAN, Mesh.tintedTextureFormat());
            mesh.tintedVertex(model, centerX, centerY, 0, 0.5f, 0.5f, r, g, b, a);
            final int segments = 48;
            for (int i = 0; i <= segments; i++) {
                final double angle = 2.0 * Math.PI * i / segments;
                final float cos = (float) Math.cos(angle);
                final float sin = (float) Math.sin(angle);
                mesh.tintedVertex(
                    model, centerX + cos * radius, centerY + sin * radius, 0,
                    0.5f + 0.5f * cos, 0.5f - 0.5f * sin, r, g, b, a
                );
            }
            mesh.draw();
        }
        RenderSystem.enableCull();
        //#endif
    }

    /** Ring outline (circle border), as a triangle strip pre-1.21.5 and segment quads after. */
    public static void drawRing(
        final MatrixStack matrices,
        final float centerX,
        final float centerY,
        final float outerRadius,
        final float thickness,
        final int argbColor
    ) {
        //#if MC<12105
        useColorShader();
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        //#endif
        final int revealedColor = reveal(argbColor);
        final float a = Argb.alpha(revealedColor) / 255f;
        final float r = Argb.red(revealedColor) / 255f;
        final float g = Argb.green(revealedColor) / 255f;
        final float b = Argb.blue(revealedColor) / 255f;
        final var model = matrices.peek().getModel();
        //#if MC>=12105
        //$$ final Mesh mesh = Mesh.beginGui(Mesh.Mode.QUADS, VertexFormats.POSITION_COLOR);
        //#else
        final Mesh mesh = Mesh.begin(Mesh.Mode.TRIANGLE_STRIP, VertexFormats.POSITION_COLOR);
        //#endif
        final int segments = 48;
        final float inner = outerRadius - thickness;
        //#if MC>=12105
        //$$ for (int i = 0; i < segments; i++) {
        //$$     final double angle0 = 2.0 * Math.PI * i / segments;
        //$$     final double angle1 = 2.0 * Math.PI * (i + 1) / segments;
        //$$     final float cos0 = (float) Math.cos(angle0);
        //$$     final float sin0 = (float) Math.sin(angle0);
        //$$     final float cos1 = (float) Math.cos(angle1);
        //$$     final float sin1 = (float) Math.sin(angle1);
        //$$     // Inner edge first, so each segment quad winds like fillRect and survives the
        //$$     // back-face cull that 1.21.5 pipelines apply to GUI geometry.
        //$$     mesh.vertex(model, centerX + cos0 * inner, centerY + sin0 * inner, 0).color(r, g, b, a).next();
        //$$     mesh.vertex(model, centerX + cos1 * inner, centerY + sin1 * inner, 0).color(r, g, b, a).next();
        //$$     mesh.vertex(model, centerX + cos1 * outerRadius, centerY + sin1 * outerRadius, 0).color(r, g, b, a).next();
        //$$     mesh.vertex(model, centerX + cos0 * outerRadius, centerY + sin0 * outerRadius, 0).color(r, g, b, a).next();
        //$$ }
        //$$ mesh.drawGui(GUI_PIPELINE);
        //#else
        for (int i = 0; i <= segments; i++) {
            final double angle = 2.0 * Math.PI * i / segments;
            final float cos = (float) Math.cos(angle);
            final float sin = (float) Math.sin(angle);
            mesh.vertex(model, centerX + cos * outerRadius, centerY + sin * outerRadius, 0).color(r, g, b, a).next();
            mesh.vertex(model, centerX + cos * inner, centerY + sin * inner, 0).color(r, g, b, a).next();
        }
        mesh.draw();
        //#endif
    }

    /** Flat-colored axis-aligned quad (background/border), independent of any bound texture. */
    public static void fillRect(final MatrixStack matrices, final float x, final float y, final float width, final float height, final int argbColor) {
        fillRect(matrices, x, y, width, height, argbColor, true);
    }

    /** Draws many flat GUI rectangles in one batch. */
    public static void fillRects(final MatrixStack matrices, final List<ColoredRect> rects) {
        fillRects(matrices, rects, false);
    }

    /** Draws translucent GUI rectangles without replacing the target's existing alpha. */
    public static void fillRectsPreservingDestinationAlpha(
        final MatrixStack matrices,
        final List<ColoredRect> rects
    ) {
        fillRects(matrices, rects, true);
    }

    private static void fillRects(
        final MatrixStack matrices,
        final List<ColoredRect> rects,
        final boolean preserveDestinationAlpha
    ) {
        if (rects.isEmpty()) {
            return;
        }
        //#if MC<12105
        useColorShader();
        RenderSystem.enableBlend();
        if (preserveDestinationAlpha) {
            RenderSystem.blendFuncSeparate(
                com.mojang.blaze3d.platform.GlStateManager.SrcFactor.SRC_ALPHA,
                com.mojang.blaze3d.platform.GlStateManager.DstFactor.ONE_MINUS_SRC_ALPHA,
                com.mojang.blaze3d.platform.GlStateManager.SrcFactor.ZERO,
                com.mojang.blaze3d.platform.GlStateManager.DstFactor.ONE
            );
        } else {
            RenderSystem.defaultBlendFunc();
        }
        //#endif
        final var model = matrices.peek().getModel();
        final Mesh mesh = Mesh.beginGui(Mesh.Mode.QUADS, VertexFormats.POSITION_COLOR);
        for (final ColoredRect rect : rects) {
            appendRect(
                mesh, model, rect.x(), rect.y(), rect.width(), rect.height(),
                reveal(rect.argbColor())
            );
        }
        //#if MC>=12105
        //$$ mesh.drawGui(
        //$$     preserveDestinationAlpha ? GUI_PRESERVE_DESTINATION_ALPHA : GUI_PIPELINE
        //$$ );
        //#else
        mesh.draw();
        if (preserveDestinationAlpha) {
            RenderSystem.defaultBlendFunc();
        }
        //#endif
    }

    //#if MC>=260400
    //$$ private static GuiPipeline createGuiPreserveDestinationAlphaPipeline() {
    //$$     final ColorTargetState defaults = GuiRenderPipelineVariant.DEFAULT.colorTargetState();
    //$$     return GuiPipeline.of(new GuiRenderPipelineVariant(
    //$$         "confluxmap_gui_preserve_destination_alpha",
    //$$         false,
    //$$         new ColorTargetState(defaults.blendFunction(), ColorTargetState.WRITE_COLOR)
    //$$     ));
    //$$ }
    //$$
    //$$ private static GuiPipeline createGuiReplacePipeline() {
    //$$     return GuiPipeline.of(new GuiRenderPipelineVariant(
    //$$         "confluxmap_gui_replace",
    //$$         false,
    //$$         new ColorTargetState(Optional.empty(), ColorTargetState.WRITE_ALL)
    //$$     ));
    //$$ }
    //#elseif MC>=12105
    //$$ private static RenderPipeline createGuiPreserveDestinationAlphaPipeline() {
    //$$     final RenderPipeline gui = RenderPipelines.GUI;
    //#if MC>=260200
    //$$     final RenderPipeline.Builder builder = RenderPipeline.builder()
    //$$         .withLocation("pipeline/confluxmap_gui_preserve_destination_alpha")
    //#if MC>=260300
    //$$         .withVertexShader(gui.getShaders().get(com.mojang.renderpearl.api.pipeline.ShaderType.VERTEX))
    //$$         .withFragmentShader(gui.getShaders().get(com.mojang.renderpearl.api.pipeline.ShaderType.FRAGMENT))
    //#else
    //$$         .withVertexShader(gui.getVertexShader())
    //$$         .withFragmentShader(gui.getFragmentShader())
    //#endif
    //$$         .withCull(gui.isCull())
    //$$         .withColorTargetState(new ColorTargetState(
    //#if MC>=260300
    //$$             // 26.3 dropped the singular accessor; the list holds one entry for GUI.
    //$$             gui.getColorTargetStates().get(0).blendFunction(),
    //$$             gui.getColorTargetStates().get(0).format(),
    //#else
    //$$             gui.getColorTargetState().blendFunction(),
    //$$             gui.getColorTargetState().format(),
    //#endif
    //$$             ColorTargetState.WRITE_COLOR
    //$$         ))
    //$$         .withVertexBinding(0, gui.getVertexFormatBinding(0))
    //$$         .withPrimitiveTopology(gui.getPrimitiveTopology());
    //$$     for (final var bindGroupLayout : gui.getBindGroupLayouts()) {
    //$$         builder.withBindGroupLayout(bindGroupLayout);
    //$$     }
    //#else
    //$$     final RenderPipeline.Builder builder = RenderPipeline.builder()
    //$$         .withLocation("pipeline/confluxmap_gui_preserve_destination_alpha")
    //#if MC>=260300
    //$$         .withVertexShader(gui.getShaders().get(com.mojang.renderpearl.api.pipeline.ShaderType.VERTEX))
    //$$         .withFragmentShader(gui.getShaders().get(com.mojang.renderpearl.api.pipeline.ShaderType.FRAGMENT))
    //#else
    //$$         .withVertexShader(gui.getVertexShader())
    //$$         .withFragmentShader(gui.getFragmentShader())
    //#endif
    //$$         .withVertexFormat(gui.getVertexFormat(), gui.getVertexFormatMode());
    //#if MC>=260100
    //$$     builder
    //$$         .withCull(gui.isCull())
    //$$         .withColorTargetState(new ColorTargetState(
    //$$             gui.getColorTargetState().blendFunction(),
    //$$             ColorTargetState.WRITE_COLOR
    //$$         ));
    //#else
    //$$     builder
    //$$         .withBlend(gui.getBlendFunction().orElseThrow())
    //$$         .withColorWrite(true, false);
    //#endif
    //#if MC>=12108
    //$$     builder
    //$$         .withUniform("DynamicTransforms", UniformType.UNIFORM_BUFFER)
    //$$         .withUniform("Projection", UniformType.UNIFORM_BUFFER);
    //#else
    //$$     builder
    //$$         .withUniform("ModelViewMat", UniformType.MATRIX4X4)
    //$$         .withUniform("ProjMat", UniformType.MATRIX4X4)
    //$$         .withUniform("ColorModulator", UniformType.VEC4);
    //#endif
    //#endif
    //$$     return builder.build();
    //$$ }
    //$$
    //$$ private static RenderPipeline createGuiReplacePipeline() {
    //$$     final RenderPipeline gui = RenderPipelines.GUI;
    //#if MC>=260200
    //$$     final RenderPipeline.Builder builder = RenderPipeline.builder()
    //$$         .withLocation("pipeline/confluxmap_gui_replace")
    //#if MC>=260300
    //$$         .withVertexShader(gui.getShaders().get(com.mojang.renderpearl.api.pipeline.ShaderType.VERTEX))
    //$$         .withFragmentShader(gui.getShaders().get(com.mojang.renderpearl.api.pipeline.ShaderType.FRAGMENT))
    //#else
    //$$         .withVertexShader(gui.getVertexShader())
    //$$         .withFragmentShader(gui.getFragmentShader())
    //#endif
    //$$         .withCull(gui.isCull())
    //$$         .withColorTargetState(new ColorTargetState(
    //#if MC>=260300
    //$$             Optional.empty(), gui.getColorTargetStates().get(0).format(), ColorTargetState.WRITE_ALL
    //#else
    //$$             Optional.empty(), gui.getColorTargetState().format(), ColorTargetState.WRITE_ALL
    //#endif
    //$$         ))
    //$$         .withVertexBinding(0, gui.getVertexFormatBinding(0))
    //$$         .withPrimitiveTopology(gui.getPrimitiveTopology());
    //$$     for (final var bindGroupLayout : gui.getBindGroupLayouts()) {
    //$$         builder.withBindGroupLayout(bindGroupLayout);
    //$$     }
    //#else
    //$$     final RenderPipeline.Builder builder = RenderPipeline.builder()
    //$$         .withLocation("pipeline/confluxmap_gui_replace")
    //#if MC>=260300
    //$$         .withVertexShader(gui.getShaders().get(com.mojang.renderpearl.api.pipeline.ShaderType.VERTEX))
    //$$         .withFragmentShader(gui.getShaders().get(com.mojang.renderpearl.api.pipeline.ShaderType.FRAGMENT))
    //#else
    //$$         .withVertexShader(gui.getVertexShader())
    //$$         .withFragmentShader(gui.getFragmentShader())
    //#endif
    //$$         .withVertexFormat(gui.getVertexFormat(), gui.getVertexFormatMode());
    //#if MC>=260100
    //$$     builder
    //$$         .withCull(gui.isCull())
    //$$         .withColorTargetState(new ColorTargetState(Optional.empty(), ColorTargetState.WRITE_ALL));
    //#else
    //$$     builder
    //$$         .withoutBlend()
    //$$         .withColorWrite(true, true);
    //#endif
    //#if MC>=12108
    //$$     builder
    //$$         .withUniform("DynamicTransforms", UniformType.UNIFORM_BUFFER)
    //$$         .withUniform("Projection", UniformType.UNIFORM_BUFFER);
    //#else
    //$$     builder
    //$$         .withUniform("ModelViewMat", UniformType.MATRIX4X4)
    //$$         .withUniform("ProjMat", UniformType.MATRIX4X4)
    //$$         .withUniform("ColorModulator", UniformType.VEC4);
    //#endif
    //#endif
    //$$     return builder.build();
    //$$ }
    //#endif

    /**
     * The same quad as {@link #fillRect}, drawn as world geometry from a {@code WorldRenderEvents}
     * callback (waypoint label plates) rather than as part of the GUI. The distinction only
     * matters from 1.21.6, where GUI drawing is recorded for a later pass and world drawing is not
     * - see {@link Mesh#beginGui}.
     */
    public static void fillRect3D(final MatrixStack matrices, final float x, final float y, final float width, final float height, final int argbColor) {
        fillRect(matrices, x, y, width, height, argbColor, false);
    }

    private static void fillRect(
        final MatrixStack matrices,
        final float x,
        final float y,
        final float width,
        final float height,
        final int argbColor,
        final boolean gui
    ) {
        //#if MC<12105
        useColorShader();
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        //#endif
        final var model = matrices.peek().getModel();
        final Mesh mesh = gui
            ? Mesh.beginGui(Mesh.Mode.QUADS, VertexFormats.POSITION_COLOR)
            : Mesh.begin(Mesh.Mode.QUADS, VertexFormats.POSITION_COLOR);
        appendRect(mesh, model, x, y, width, height, reveal(argbColor));
        //#if MC>=260400
        //$$ if (gui) {
        //$$     mesh.drawGui(GUI_PIPELINE);
        //$$ } else {
        //$$     mesh.draw(GUI_PIPELINE.pipeline());
        //$$ }
        //#elseif MC>=12105
        //$$ if (gui) {
        //$$     mesh.drawGui(GUI_PIPELINE);
        //$$ } else {
        //$$     mesh.draw(GUI_PIPELINE);
        //$$ }
        //#else
        mesh.draw();
        //#endif
    }

    private static void appendRect(
        final Mesh mesh,
        final Matrix4f model,
        final float x,
        final float y,
        final float width,
        final float height,
        final int argbColor
    ) {
        final float a = Argb.alpha(argbColor) / 255f;
        final float r = Argb.red(argbColor) / 255f;
        final float g = Argb.green(argbColor) / 255f;
        final float b = Argb.blue(argbColor) / 255f;
        mesh.vertex(model, x, y + height, 0).color(r, g, b, a).next();
        mesh.vertex(model, x + width, y + height, 0).color(r, g, b, a).next();
        mesh.vertex(model, x + width, y, 0).color(r, g, b, a).next();
        mesh.vertex(model, x, y, 0).color(r, g, b, a).next();
    }

    public record ColoredRect(float x, float y, float width, float height, int argbColor) {
    }

    /**
     * Batched flat-colored GUI geometry submission (triangles and thick line segments)
     * backed by one {@link Mesh} of {@code QUADS}. Enforces consistent front-facing
     * screen-space winding so translucent fills never double-draw and never get culled
     * on MC 1.21.5+ pipelines.
     */
    public static ColorBatch beginColorBatch(final MatrixStack matrices) {
        return new ColorBatch(matrices);
    }

    public static final class ColorBatch implements AutoCloseable {
        /**
         * Caps one mesh submission to stay comfortably below MC 26.2+'s 1 MiB
         * {@code StagedVertexBuffer} (16,384 POSITION_COLOR quads at 64 bytes/quad) when
         * rendering into immediate off-screen FBOs such as the circular minimap.
         */
        private static final int MAX_QUADS_PER_FLUSH = 8_192;

        private final Matrix4f model;
        private Mesh mesh;
        private int quadCount;
        private boolean closed;

        private ColorBatch(final MatrixStack matrices) {
            this.model = matrices.peek().getModel();
        }

        private Mesh ensureMesh() {
            if (mesh != null && quadCount >= MAX_QUADS_PER_FLUSH) {
                flushCurrent();
            }
            if (mesh == null) {
                //#if MC<12105
                useColorShader();
                RenderSystem.enableBlend();
                RenderSystem.defaultBlendFunc();
                //#endif
                mesh = Mesh.beginGui(Mesh.Mode.QUADS, VertexFormats.POSITION_COLOR);
                quadCount = 0;
            }
            return mesh;
        }

        private void flushCurrent() {
            if (quadCount <= 0 || mesh == null) {
                mesh = null;
                quadCount = 0;
                return;
            }
            final Mesh current = mesh;
            mesh = null;
            quadCount = 0;
            //#if MC>=12105
            //$$ current.drawGui(GUI_PIPELINE);
            //#else
            current.draw();
            //#endif
        }

        /** Appends one filled triangle as a front-facing degenerate quad. */
        public void triangle(
            final float x0, final float y0,
            float x1, float y1,
            float x2, float y2,
            final int argbColor
        ) {
            final int color = reveal(argbColor);
            if ((color >>> 24) == 0) {
                return;
            }
            final float cross = (x1 - x0) * (y2 - y0) - (y1 - y0) * (x2 - x0);
            if (Math.abs(cross) < 1e-4f) {
                return;
            }
            if (cross > 0f) {
                final float tx = x1;
                final float ty = y1;
                x1 = x2;
                y1 = y2;
                x2 = tx;
                y2 = ty;
            }
            final Mesh target = ensureMesh();
            appendColoredVertex(target, model, x0, y0, color);
            appendColoredVertex(target, model, x1, y1, color);
            appendColoredVertex(target, model, x2, y2, color);
            appendColoredVertex(target, model, x2, y2, color);
            quadCount++;
        }

        /** Appends one screen-space line segment of thickness {@code widthPx} as a front-facing quad. */
        public void segment(
            final float x0, final float y0,
            final float x1, final float y1,
            final float widthPx,
            final int argbColor
        ) {
            final int color = reveal(argbColor);
            if ((color >>> 24) == 0 || widthPx <= 0f) {
                return;
            }
            final float dx = x1 - x0;
            final float dy = y1 - y0;
            final float len = (float) Math.hypot(dx, dy);
            if (len < 1e-4f) {
                return;
            }
            final float halfW = widthPx * 0.5f;
            final float nx = -dy / len * halfW;
            final float ny = dx / len * halfW;
            final float ax = x0 + nx;
            final float ay = y0 + ny;
            final float bx = x1 + nx;
            final float by = y1 + ny;
            final float cx = x1 - nx;
            final float cy = y1 - ny;
            final float ex = x0 - nx;
            final float ey = y0 - ny;
            final Mesh target = ensureMesh();
            // Winding check: (b - a) x (c - a) = (dx, dy) x (-2nx, -2ny) = -2*halfW*len < 0 (front-facing).
            appendColoredVertex(target, model, ax, ay, color);
            appendColoredVertex(target, model, bx, by, color);
            appendColoredVertex(target, model, cx, cy, color);
            appendColoredVertex(target, model, ex, ey, color);
            quadCount++;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            flushCurrent();
        }
    }

    /*
     * 1.20 renamed the core shader accessors and changed their return type (Shader ->
     * ShaderProgram), so these three cannot be expressed as extra mappings and fork here instead.
     */

    public static void useTextureShader() {
        //#if MC>=12105
        //$$ // Pipeline selection happens at draw time.
        //#elseif MC>=12103
        //$$ RenderSystem.setShader(ShaderProgramKeys.POSITION_TEX);
        //#elseif MC>=12000
        //$$ RenderSystem.setShader(GameRenderer::getPositionTexProgram);
        //#else
        RenderSystem.setShader(GameRenderer::getPositionTexShader);
        //#endif
    }

    public static void useColorShader() {
        //#if MC>=12105
        //$$ // Pipeline selection happens at draw time.
        //#elseif MC>=12103
        //$$ RenderSystem.setShader(ShaderProgramKeys.POSITION_COLOR);
        //#elseif MC>=12000
        //$$ RenderSystem.setShader(GameRenderer::getPositionColorProgram);
        //#else
        RenderSystem.setShader(GameRenderer::getPositionColorShader);
        //#endif
    }

    private static void useTintedTextureShader() {
        //#if MC>=12105
        //$$ // Pipeline selection happens at draw time.
        //#elseif MC>=12103
        //$$ RenderSystem.setShader(ShaderProgramKeys.POSITION_TEX_COLOR);
        //#elseif MC>=12100
        //$$ RenderSystem.setShader(GameRenderer::getPositionTexColorProgram);
        //#elseif MC>=12000
        //$$ RenderSystem.setShader(GameRenderer::getPositionColorTexProgram);
        //#else
        RenderSystem.setShader(GameRenderer::getPositionColorTexShader);
        //#endif
    }
}
