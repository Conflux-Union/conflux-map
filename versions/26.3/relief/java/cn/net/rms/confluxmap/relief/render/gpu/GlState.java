package cn.net.rms.confluxmap.relief.render.gpu;

import com.mojang.renderpearl.backend.opengl.GlStateManager;

/**
 * The OpenGL state Minecraft keeps a copy of, which the raw OpenGL bake changes only through
 * Minecraft's own calls so that copy stays true; vanilla skips calls its copy says are already
 * done. The few that differ between versions are here.
 */
final class GlState {
	private GlState() {
	}

	static void bindFramebuffer(int target, int framebuffer) {
		GlStateManager._glBindFramebuffer(target, framebuffer);
	}

	static void activeTexture(int unit) {
		GlStateManager._activeTexture(org.lwjgl.opengl.GL13C.GL_TEXTURE0 + unit);
	}

	static void bindTexture(int texture) {
		GlStateManager._bindTexture(texture);
	}

	static void blend(boolean on) {

		// Blending is kept per attachment; the bake draws to at most two.
		for (int i = 0; i < 2; i++) {
			if (on) {
				GlStateManager._enableBlend(i);
			} else {
				GlStateManager._disableBlend(i);
			}
		}

	}

	static void blendFuncSeparate(int srcColor, int dstColor, int srcAlpha, int dstAlpha) {
		GlStateManager._blendFuncSeparate(srcColor, dstColor, srcAlpha, dstAlpha);
	}

	static void depthTest(boolean on) {
		if (on) {
			GlStateManager._enableDepthTest();
		} else {
			GlStateManager._disableDepthTest();
		}
	}

	static void depthFunc(int func) {
		GlStateManager._depthFunc(func);
	}

	static void depthMask(boolean write) {
		GlStateManager._depthMask(write);
	}

	static void colorMaskAll() {

		GlStateManager._colorMask(15);

	}

	static void noCullNoScissor() {
		GlStateManager._disableCull();
		GlStateManager._disableScissorTest();
	}

	static void cull(boolean on) {
		if (on) {
			GlStateManager._enableCull();
		} else {
			GlStateManager._disableCull();
		}
	}

	static void scissor(boolean on) {
		if (on) {
			GlStateManager._enableScissorTest();
		} else {
			GlStateManager._disableScissorTest();
		}
	}

	static void colorMask(boolean red, boolean green, boolean blue, boolean alpha) {

		GlStateManager._colorMask((red ? 1 : 0) | (green ? 2 : 0) | (blue ? 4 : 0) | (alpha ? 8 : 0));

	}

	/** Blending as it was on the first two attachments; before 26.2 there is one switch for all. */
	static void restoreBlend(boolean first, boolean second) {

		for (int i = 0; i < 2; i++) {
			if (i == 0 ? first : second) {
				GlStateManager._enableBlend(i);
			} else {
				GlStateManager._disableBlend(i);
			}
		}

	}

	static void viewport(int width, int height) {
		GlStateManager._viewport(0, 0, width, height);
	}

	static void viewportAt(int x, int y, int width, int height) {
		GlStateManager._viewport(x, y, width, height);
	}

	static void useProgram(int program) {
		GlStateManager._glUseProgram(program);
	}

	static void bindVertexArray(int vao) {
		GlStateManager._glBindVertexArray(vao);
	}

	/** Before 1.21.5 vanilla's immediate-mode uploader remembers the last buffer it bound. */
	static void forgetBuffers() {

	}
}
