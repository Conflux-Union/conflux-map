package cn.net.rms.confluxmap.relief.render.gpu;

//#if MC==260400
//$$ import static org.lwjgl.opengl.GL33C.*;
//#endif
//#if MC==260300
import com.mojang.renderpearl.backend.opengl.GlStateManager;
//#endif
//#if MC>=12105 && MC<=260200
//$$ import com.mojang.blaze3d.opengl.GlStateManager;
//#endif
//#if MC<=12104
//$$ import com.mojang.blaze3d.platform.GlStateManager;
//#endif

/**
 * The OpenGL state Minecraft keeps a copy of, which the raw OpenGL bake changes only through
 * Minecraft's own calls so that copy stays true; vanilla skips calls its copy says are already
 * done. The few that differ between versions are here.
 */
final class GlState {
	private GlState() {
	}

	static void bindFramebuffer(int target, int framebuffer) {
        //#if MC==260400
		//$$ glBindFramebuffer(target, framebuffer);
        //#endif
        //#if MC<=260300
		GlStateManager._glBindFramebuffer(target, framebuffer);
        //#endif
	}

	static void activeTexture(int unit) {
        //#if MC==260400
		//$$ glActiveTexture(org.lwjgl.opengl.GL13C.GL_TEXTURE0 + unit);
        //#endif
        //#if MC<=260300
		GlStateManager._activeTexture(org.lwjgl.opengl.GL13C.GL_TEXTURE0 + unit);
        //#endif
	}

	static void bindTexture(int texture) {
        //#if MC==260400
		//$$ glBindTexture(GL_TEXTURE_2D, texture);
        //#endif
        //#if MC<=260300
		GlStateManager._bindTexture(texture);
        //#endif
	}

	static void blend(boolean on) {
        //#if MC>=260200
		// Blending is kept per attachment; the bake draws to at most two.
		for (int i = 0; i < 2; i++) {
			if (on) {
        //#endif
                //#if MC==260400
				//$$ glEnablei(GL_BLEND, i);
                //#endif
                //#if MC>=260200 && MC<=260300
				GlStateManager._enableBlend(i);
                //#endif
            //#if MC>=260200
			} else {
            //#endif
                //#if MC==260400
				//$$ glDisablei(GL_BLEND, i);
                //#endif
                //#if MC>=260200 && MC<=260300
				GlStateManager._disableBlend(i);
                //#endif
            //#if MC>=260200
			}
            //#endif
        //#if MC<=260102
		//$$ if (on) {
			//$$ GlStateManager._enableBlend();
		//$$ } else {
			//$$ GlStateManager._disableBlend();
        //#endif
		}
	}

	static void blendFuncSeparate(int srcColor, int dstColor, int srcAlpha, int dstAlpha) {
        //#if MC==260400
		//$$ glBlendFuncSeparate(srcColor, dstColor, srcAlpha, dstAlpha);
        //#endif
        //#if MC<=260300
		GlStateManager._blendFuncSeparate(srcColor, dstColor, srcAlpha, dstAlpha);
        //#endif
	}

	static void depthTest(boolean on) {
		if (on) {
            //#if MC==260400
			//$$ glEnable(GL_DEPTH_TEST);
            //#endif
            //#if MC<=260300
			GlStateManager._enableDepthTest();
            //#endif
		} else {
            //#if MC==260400
			//$$ glDisable(GL_DEPTH_TEST);
            //#endif
            //#if MC<=260300
			GlStateManager._disableDepthTest();
            //#endif
		}
	}

	static void depthFunc(int func) {
        //#if MC==260400
		//$$ glDepthFunc(func);
        //#endif
        //#if MC<=260300
		GlStateManager._depthFunc(func);
        //#endif
	}

	static void depthMask(boolean write) {
        //#if MC==260400
		//$$ glDepthMask(write);
        //#endif
        //#if MC<=260300
		GlStateManager._depthMask(write);
        //#endif
	}

	static void colorMaskAll() {
        //#if MC==260400
		//$$ glColorMask(true, true, true, true);
        //#endif
        //#if MC>=260102 && MC<=260300
		GlStateManager._colorMask(15);
        //#endif
        //#if MC<=12111
		//$$ GlStateManager._colorMask(true, true, true, true);
        //#endif
	}

	static void noCullNoScissor() {
        //#if MC==260400
		//$$ glDisable(GL_CULL_FACE);
		//$$ glDisable(GL_SCISSOR_TEST);
        //#endif
        //#if MC<=260300
		GlStateManager._disableCull();
		GlStateManager._disableScissorTest();
        //#endif
	}

	static void cull(boolean on) {
		if (on) {
            //#if MC==260400
			//$$ glEnable(GL_CULL_FACE);
            //#endif
            //#if MC<=260300
			GlStateManager._enableCull();
            //#endif
		} else {
            //#if MC==260400
			//$$ glDisable(GL_CULL_FACE);
            //#endif
            //#if MC<=260300
			GlStateManager._disableCull();
            //#endif
		}
	}

	static void scissor(boolean on) {
		if (on) {
            //#if MC==260400
			//$$ glEnable(GL_SCISSOR_TEST);
            //#endif
            //#if MC<=260300
			GlStateManager._enableScissorTest();
            //#endif
		} else {
            //#if MC==260400
			//$$ glDisable(GL_SCISSOR_TEST);
            //#endif
            //#if MC<=260300
			GlStateManager._disableScissorTest();
            //#endif
		}
	}

	static void colorMask(boolean red, boolean green, boolean blue, boolean alpha) {
        //#if MC==260400
		//$$ glColorMask(red, green, blue, alpha);
        //#endif
        //#if MC>=260102 && MC<=260300
		GlStateManager._colorMask((red ? 1 : 0) | (green ? 2 : 0) | (blue ? 4 : 0) | (alpha ? 8 : 0));
        //#endif
        //#if MC<=12111
		//$$ GlStateManager._colorMask(red, green, blue, alpha);
        //#endif
	}

	/** Blending as it was on the first two attachments; before 26.2 there is one switch for all. */
	static void restoreBlend(boolean first, boolean second) {
        //#if MC>=260200
		for (int i = 0; i < 2; i++) {
			if (i == 0 ? first : second) {
        //#endif
                //#if MC==260400
				//$$ glEnablei(GL_BLEND, i);
                //#endif
                //#if MC>=260200 && MC<=260300
				GlStateManager._enableBlend(i);
                //#endif
            //#if MC>=260200
			} else {
            //#endif
                //#if MC==260400
				//$$ glDisablei(GL_BLEND, i);
                //#endif
                //#if MC>=260200 && MC<=260300
				GlStateManager._disableBlend(i);
                //#endif
            //#if MC>=260200
			}
            //#endif
        //#if MC<=260102
		//$$ if (first) {
			//$$ GlStateManager._enableBlend();
		//$$ } else {
			//$$ GlStateManager._disableBlend();
        //#endif
		}
	}

	static void viewport(int width, int height) {
        //#if MC==260400
		//$$ glViewport(0, 0, width, height);
        //#endif
        //#if MC<=260300
		GlStateManager._viewport(0, 0, width, height);
        //#endif
	}

	static void viewportAt(int x, int y, int width, int height) {
        //#if MC==260400
		//$$ glViewport(x, y, width, height);
        //#endif
        //#if MC<=260300
		GlStateManager._viewport(x, y, width, height);
        //#endif
	}

	static void useProgram(int program) {
        //#if MC==260400
		//$$ glUseProgram(program);
        //#endif
        //#if MC<=260300
		GlStateManager._glUseProgram(program);
        //#endif
	}

	static void bindVertexArray(int vao) {
        //#if MC==260400
		//$$ glBindVertexArray(vao);
        //#endif
        //#if MC<=260300
		GlStateManager._glBindVertexArray(vao);
        //#endif
	}

	/** Before 1.21.5 vanilla's immediate-mode uploader remembers the last buffer it bound. */
	static void forgetBuffers() {
        //#if MC>=12001 && MC<=12104
		//$$ net.minecraft.client.render.BufferRenderer.resetCurrentVertexBuffer();
        //#endif
        // 1.17 and 1.18 only expose unbindAll(), which detaches the index buffer
        // from the currently bound VAO. Keep vanilla's binding cache intact here.
        // GlBakeBackend restores the exact VAO and array buffer it found.
	}
}
