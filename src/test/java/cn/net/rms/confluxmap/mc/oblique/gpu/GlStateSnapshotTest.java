package cn.net.rms.confluxmap.mc.oblique.gpu;

//#if MC<260200
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.MemoryUtil;

/**
 * Tests for {@link GlStateSnapshot} UBO range preservation across {@link GlStateSnapshot#capture()}
 * and {@link GlStateSnapshot#restore()}.
 */
final class GlStateSnapshotTest {

    @Test
    void shouldRestoreUniformRangeDistinguishesRangedFromBaseAndUnbound() {
        assertTrue(GlStateSnapshot.shouldRestoreUniformRange(7, 256L, 128L));
        assertTrue(GlStateSnapshot.shouldRestoreUniformRange(7, 0L, 128L));
        assertFalse(GlStateSnapshot.shouldRestoreUniformRange(7, 0L, 0L));
        assertFalse(GlStateSnapshot.shouldRestoreUniformRange(7, 256L, 0L));
        assertFalse(GlStateSnapshot.shouldRestoreUniformRange(7, -16L, 128L));
        assertFalse(GlStateSnapshot.shouldRestoreUniformRange(0, 256L, 128L));
        assertFalse(GlStateSnapshot.shouldRestoreUniformRange(0, 0L, 0L));
    }

    @Test
    void captureAndRestorePreservesIndexedUniformBufferRangesAndGenericBinding() {
        final boolean glfwReady;
        try {
            glfwReady = GLFW.glfwInit();
        } catch (final Throwable t) {
            Assumptions.assumeTrue(false, "GLFW unavailable in test environment: " + t);
            return;
        }
        Assumptions.assumeTrue(glfwReady, "GLFW failed to initialize in headless environment");

        long window = MemoryUtil.NULL;
        try {
            GLFW.glfwDefaultWindowHints();
            GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
            GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, 3);
            GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, 3);
            GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_PROFILE, GLFW.GLFW_OPENGL_CORE_PROFILE);
            window = GLFW.glfwCreateWindow(16, 16, "GlStateSnapshotTest", MemoryUtil.NULL, MemoryUtil.NULL);
            Assumptions.assumeTrue(window != MemoryUtil.NULL, "Unable to create offscreen OpenGL 3.3 context");

            GLFW.glfwMakeContextCurrent(window);
            final GLCapabilities caps = GL.createCapabilities();
            Assumptions.assumeTrue(caps != null && caps.OpenGL33, "OpenGL 3.3 capabilities unavailable");

            final int alignment = Math.max(256, GL11.glGetInteger(GL31.GL_UNIFORM_BUFFER_OFFSET_ALIGNMENT));
            final long offset0 = alignment;
            final long size0 = 128L;
            final long offset1 = alignment * 2L;
            final long size1 = 64L;
            final long bufferBytes = Math.max(4096L, offset1 + 256L);

            final int callerUbo = GL15.glGenBuffers();
            final int genericUbo = GL15.glGenBuffers();
            final int scratchUbo = GL15.glGenBuffers();
            try {
                GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, callerUbo);
                GL15.glBufferData(GL31.GL_UNIFORM_BUFFER, bufferBytes, GL15.GL_DYNAMIC_DRAW);
                GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, genericUbo);
                GL15.glBufferData(GL31.GL_UNIFORM_BUFFER, 256L, GL15.GL_DYNAMIC_DRAW);
                GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, scratchUbo);
                GL15.glBufferData(GL31.GL_UNIFORM_BUFFER, bufferBytes, GL15.GL_DYNAMIC_DRAW);
                assertEquals(GL11.GL_NO_ERROR, GL11.glGetError(), "buffer setup should not produce GL errors");

                final GlStateSnapshot snapshot = new GlStateSnapshot();

                // Case 1: Both slots bound with non-zero offsets and distinct generic UBO binding.
                GL30.glBindBufferRange(GL31.GL_UNIFORM_BUFFER, 0, callerUbo, offset0, size0);
                GL30.glBindBufferRange(GL31.GL_UNIFORM_BUFFER, 1, callerUbo, offset1, size1);
                GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, genericUbo);

                snapshot.capture();
                GL30.glBindBufferBase(GL31.GL_UNIFORM_BUFFER, 0, scratchUbo);
                GL30.glBindBufferRange(GL31.GL_UNIFORM_BUFFER, 1, scratchUbo, 0L, 64L);
                GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, scratchUbo);
                snapshot.restore();

                assertEquals(GL11.GL_NO_ERROR, GL11.glGetError(), "ranged restore must not emit GL errors");
                assertEquals(callerUbo, GL30.glGetIntegeri(GL31.GL_UNIFORM_BUFFER_BINDING, 0));
                assertEquals(offset0, GL32.glGetInteger64i(GL31.GL_UNIFORM_BUFFER_START, 0));
                assertEquals(size0, GL32.glGetInteger64i(GL31.GL_UNIFORM_BUFFER_SIZE, 0));
                assertEquals(callerUbo, GL30.glGetIntegeri(GL31.GL_UNIFORM_BUFFER_BINDING, 1));
                assertEquals(offset1, GL32.glGetInteger64i(GL31.GL_UNIFORM_BUFFER_START, 1));
                assertEquals(size1, GL32.glGetInteger64i(GL31.GL_UNIFORM_BUFFER_SIZE, 1));
                assertEquals(genericUbo, GL11.glGetInteger(GL31.GL_UNIFORM_BUFFER_BINDING));

                // Case 2: Whole-buffer glBindBufferBase on slot 0 and unbound on slot 1.
                GL30.glBindBufferBase(GL31.GL_UNIFORM_BUFFER, 0, callerUbo);
                GL30.glBindBufferBase(GL31.GL_UNIFORM_BUFFER, 1, 0);
                GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, 0);

                snapshot.capture();
                GL30.glBindBufferRange(GL31.GL_UNIFORM_BUFFER, 0, scratchUbo, offset0, size0);
                GL30.glBindBufferRange(GL31.GL_UNIFORM_BUFFER, 1, scratchUbo, offset1, size1);
                GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, scratchUbo);
                snapshot.restore();

                assertEquals(GL11.GL_NO_ERROR, GL11.glGetError(), "base/unbound restore must not emit GL errors");
                assertEquals(callerUbo, GL30.glGetIntegeri(GL31.GL_UNIFORM_BUFFER_BINDING, 0));
                assertEquals(0L, GL32.glGetInteger64i(GL31.GL_UNIFORM_BUFFER_START, 0));
                assertEquals(0L, GL32.glGetInteger64i(GL31.GL_UNIFORM_BUFFER_SIZE, 0));
                assertEquals(0, GL30.glGetIntegeri(GL31.GL_UNIFORM_BUFFER_BINDING, 1));
                assertEquals(0L, GL32.glGetInteger64i(GL31.GL_UNIFORM_BUFFER_START, 1));
                assertEquals(0L, GL32.glGetInteger64i(GL31.GL_UNIFORM_BUFFER_SIZE, 1));
                assertEquals(0, GL11.glGetInteger(GL31.GL_UNIFORM_BUFFER_BINDING));
            } finally {
                GL15.glDeleteBuffers(callerUbo);
                GL15.glDeleteBuffers(genericUbo);
                GL15.glDeleteBuffers(scratchUbo);
            }
        } finally {
            if (window != MemoryUtil.NULL) {
                GLFW.glfwMakeContextCurrent(MemoryUtil.NULL);
                GL.setCapabilities(null);
                GLFW.glfwDestroyWindow(window);
            }
            GLFW.glfwTerminate();
        }
    }
}
//#endif
