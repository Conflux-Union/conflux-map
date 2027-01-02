package cn.net.rms.confluxmap.mc.oblique.gpu;

//#if MC<260200
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL33;
import org.lwjgl.opengl.GLCapabilities;

/**
 * Complete raw OpenGL state snapshot and {@link #restore()} for try/finally isolation from
 * vanilla {@code GlStateManager}, Sodium, and Iris.
 *
 * <p>The GL33 oblique backend issues raw LWJGL calls while running inside the GUI stage. Raw GL
 * bypasses vanilla's state cache, so every piece of context state the backend can touch is read
 * on entry and written back on exit, leaving both the raw driver state and vanilla's cached
 * assumptions exactly as they were before the frame. The snapshot covers:
 *
 * <ul>
 *   <li>FBO bindings (framebuffer, read, draw), viewport, renderbuffer binding;</li>
 *   <li>active program, VAO, array/element/uniform/pixel-unpack buffer bindings and UBO binding points 0/1 (buffer, offset, and size);</li>
 *   <li>active texture unit plus the unit-0..4 and active-unit 2D texture and sampler bindings;</li>
 *   <li>depth test/func/mask, color write mask, blend enable/func/equations, cull face/mode and
 *       front face, scissor test/box, polygon offset fill/factor/units, clear color and depth.</li>
 * </ul>
 *
 * <p>Instances are reusable on the render thread: call {@link #capture()} before raw GL work and
 * {@link #restore()} in a {@code finally} block.
 */
public final class GlStateSnapshot {
    private int framebufferBinding;
    private int readFramebufferBinding;
    private int drawFramebufferBinding;
    private final int[] viewport = new int[4];
    private int currentProgram;
    private int vertexArrayBinding;
    private int arrayBufferBinding;
    private int elementArrayBufferBinding;
    private static final int SAVED_UNIFORM_BINDINGS = 2;

    private int uniformBufferBinding;
    private int pixelUnpackBufferBinding;
    private final int[] uniformBindingBuffers = new int[SAVED_UNIFORM_BINDINGS];
    private final long[] uniformBindingStarts = new long[SAVED_UNIFORM_BINDINGS];
    private final long[] uniformBindingSizes = new long[SAVED_UNIFORM_BINDINGS];
    private int renderbufferBinding;
    private static final int SAVED_TEXTURE_UNITS = 5;

    private int activeTexture;
    private final int[] unitTextureBindings = new int[SAVED_TEXTURE_UNITS];
    private final int[] unitSamplerBindings = new int[SAVED_TEXTURE_UNITS];
    private int activeUnitTextureBinding;
    private int activeUnitSamplerBinding;
    private boolean samplerObjectsSupported;
    private boolean depthTest;
    private boolean blend;
    private boolean cullFace;
    private boolean scissorTest;
    private boolean polygonOffsetFill;
    private int depthFunc;
    private boolean depthWriteMask;
    private final int[] colorWriteMask = new int[4];
    private int cullFaceMode;
    private int frontFace;
    private int blendSrcRgb;
    private int blendDstRgb;
    private int blendSrcAlpha;
    private int blendDstAlpha;
    private int blendEquationRgb;
    private int blendEquationAlpha;
    private float polygonOffsetFactor;
    private float polygonOffsetUnits;
    private final float[] clearColor = new float[4];
    private float clearDepth;

    public GlStateSnapshot() {
    }

    /** Captures the current raw GL state. Render thread only. */
    public void capture() {
        framebufferBinding = GL11.glGetInteger(GL30.GL_FRAMEBUFFER_BINDING);
        readFramebufferBinding = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        drawFramebufferBinding = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        getInt(GL11.GL_VIEWPORT, viewport);
        currentProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        vertexArrayBinding = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        arrayBufferBinding = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        elementArrayBufferBinding = GL11.glGetInteger(GL15.GL_ELEMENT_ARRAY_BUFFER_BINDING);
        uniformBufferBinding = GL11.glGetInteger(GL31.GL_UNIFORM_BUFFER_BINDING);
        pixelUnpackBufferBinding = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        if (pixelUnpackBufferBinding != 0) {
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        }
        final GLCapabilities caps = GL.getCapabilities();
        final boolean indexed64Supported = caps != null && caps.OpenGL32;
        for (int i = 0; i < SAVED_UNIFORM_BINDINGS; i++) {
            final int buffer = GL30.glGetIntegeri(GL31.GL_UNIFORM_BUFFER_BINDING, i);
            uniformBindingBuffers[i] = buffer;
            if (buffer != 0 && indexed64Supported) {
                uniformBindingStarts[i] = GL32.glGetInteger64i(GL31.GL_UNIFORM_BUFFER_START, i);
                uniformBindingSizes[i] = GL32.glGetInteger64i(GL31.GL_UNIFORM_BUFFER_SIZE, i);
            } else {
                uniformBindingStarts[i] = 0L;
                uniformBindingSizes[i] = 0L;
            }
        }
        renderbufferBinding = GL11.glGetInteger(GL30.GL_RENDERBUFFER_BINDING);

        samplerObjectsSupported = caps != null && (caps.OpenGL33 || caps.GL_ARB_sampler_objects);
        activeTexture = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        for (int u = 0; u < SAVED_TEXTURE_UNITS; u++) {
            GL13.glActiveTexture(GL13.GL_TEXTURE0 + u);
            unitTextureBindings[u] = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            unitSamplerBindings[u] =
                samplerObjectsSupported ? GL11.glGetInteger(GL33.GL_SAMPLER_BINDING) : 0;
            // Sampler objects override texture filter/wrap parameters; our raw passes sample
            // shadow, offscreen scene, block atlas, and UV lookup textures with their own parameters.
            if (samplerObjectsSupported) {
                GL33.glBindSampler(u, 0);
            }
        }
        final int activeUnitIdx = activeTexture - GL13.GL_TEXTURE0;
        if (activeUnitIdx < 0 || activeUnitIdx >= SAVED_TEXTURE_UNITS) {
            if (activeUnitIdx >= 0) {
                GL13.glActiveTexture(activeTexture);
                activeUnitTextureBinding = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
                activeUnitSamplerBinding =
                    samplerObjectsSupported ? GL11.glGetInteger(GL33.GL_SAMPLER_BINDING) : 0;
            }
        } else {
            activeUnitTextureBinding = unitTextureBindings[activeUnitIdx];
            activeUnitSamplerBinding = unitSamplerBindings[activeUnitIdx];
        }

        depthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        blend = GL11.glIsEnabled(GL11.GL_BLEND);
        cullFace = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        scissorTest = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        polygonOffsetFill = GL11.glIsEnabled(GL11.GL_POLYGON_OFFSET_FILL);
        depthFunc = GL11.glGetInteger(GL11.GL_DEPTH_FUNC);
        depthWriteMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        getInt(GL11.GL_COLOR_WRITEMASK, colorWriteMask);
        cullFaceMode = GL11.glGetInteger(GL11.GL_CULL_FACE_MODE);
        frontFace = GL11.glGetInteger(GL11.GL_FRONT_FACE);
        blendSrcRgb = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB);
        blendDstRgb = GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
        blendSrcAlpha = GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA);
        blendDstAlpha = GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
        blendEquationRgb = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_RGB);
        blendEquationAlpha = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_ALPHA);
        polygonOffsetFactor = GL11.glGetFloat(GL11.GL_POLYGON_OFFSET_FACTOR);
        polygonOffsetUnits = GL11.glGetFloat(GL11.GL_POLYGON_OFFSET_UNITS);
        GL11.glGetFloatv(GL11.GL_COLOR_CLEAR_VALUE, clearColor);
        clearDepth = GL11.glGetFloat(GL11.GL_DEPTH_CLEAR_VALUE);
    }

    /** Restores the state captured by {@link #capture()}. Safe to call in a finally block. */
    public void restore() {
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, drawFramebufferBinding);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, readFramebufferBinding);
        GL11.glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
        setEnabled(GL11.GL_SCISSOR_TEST, scissorTest);
        GL20.glUseProgram(currentProgram);

        final int activeUnitIdx = activeTexture - GL13.GL_TEXTURE0;
        if (activeUnitIdx >= SAVED_TEXTURE_UNITS) {
            GL13.glActiveTexture(activeTexture);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, activeUnitTextureBinding);
            if (samplerObjectsSupported) {
                GL33.glBindSampler(activeUnitIdx, activeUnitSamplerBinding);
            }
        }
        for (int u = SAVED_TEXTURE_UNITS - 1; u >= 0; u--) {
            GL13.glActiveTexture(GL13.GL_TEXTURE0 + u);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, unitTextureBindings[u]);
            if (samplerObjectsSupported) {
                GL33.glBindSampler(u, unitSamplerBindings[u]);
            }
        }
        if (activeUnitIdx >= 0) {
            GL13.glActiveTexture(activeTexture);
        }

        GL30.glBindVertexArray(vertexArrayBinding);
        for (int i = 0; i < SAVED_UNIFORM_BINDINGS; i++) {
            restoreUniformBindingPoint(
                i, uniformBindingBuffers[i], uniformBindingStarts[i], uniformBindingSizes[i]
            );
        }
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, arrayBufferBinding);
        if (vertexArrayBinding != 0) {
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, elementArrayBufferBinding);
        }
        GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, uniformBufferBinding);
        GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, pixelUnpackBufferBinding);
        GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, renderbufferBinding);

        setEnabled(GL11.GL_BLEND, blend);
        GL14.glBlendFuncSeparate(blendSrcRgb, blendDstRgb, blendSrcAlpha, blendDstAlpha);
        GL20.glBlendEquationSeparate(blendEquationRgb, blendEquationAlpha);
        setEnabled(GL11.GL_DEPTH_TEST, depthTest);
        GL11.glDepthFunc(depthFunc);
        GL11.glDepthMask(depthWriteMask);
        GL11.glColorMask(
            colorWriteMask[0] != 0,
            colorWriteMask[1] != 0,
            colorWriteMask[2] != 0,
            colorWriteMask[3] != 0
        );
        setEnabled(GL11.GL_CULL_FACE, cullFace);
        GL11.glCullFace(cullFaceMode);
        GL11.glFrontFace(frontFace);
        setEnabled(GL11.GL_POLYGON_OFFSET_FILL, polygonOffsetFill);
        GL11.glPolygonOffset(polygonOffsetFactor, polygonOffsetUnits);
        GL11.glClearColor(clearColor[0], clearColor[1], clearColor[2], clearColor[3]);
        GL11.glClearDepth(clearDepth);
    }

    private static void restoreUniformBindingPoint(
        final int index,
        final int buffer,
        final long start,
        final long size
    ) {
        if (shouldRestoreUniformRange(buffer, start, size)) {
            GL30.glBindBufferRange(GL31.GL_UNIFORM_BUFFER, index, buffer, start, size);
        } else {
            GL30.glBindBufferBase(GL31.GL_UNIFORM_BUFFER, index, buffer);
        }
    }

    static boolean shouldRestoreUniformRange(final int buffer, final long start, final long size) {
        return buffer != 0 && start >= 0L && size > 0L;
    }

    private static void setEnabled(final int capability, final boolean enabled) {
        if (enabled) {
            GL11.glEnable(capability);
        } else {
            GL11.glDisable(capability);
        }
    }

    private static void getInt(final int pname, final int[] out) {
        GL11.glGetIntegerv(pname, out);
    }

    // ---- Package-private readers used to resynchronise vanilla GlStateManager on MC < 1.21.5 ----

    int framebufferBinding() {
        return framebufferBinding;
    }

    int readFramebufferBinding() {
        return readFramebufferBinding;
    }

    int activeTexture() {
        return activeTexture;
    }

    int unit0TextureBinding() {
        return unitTextureBindings[0];
    }

    int activeUnitTextureBinding() {
        return activeUnitTextureBinding;
    }

    boolean depthTestEnabled() {
        return depthTest;
    }

    boolean blendEnabled() {
        return blend;
    }

    int[] colorWriteMask() {
        return colorWriteMask;
    }

    boolean depthWriteMask() {
        return depthWriteMask;
    }

    float[] clearColor() {
        return clearColor;
    }

    float clearDepth() {
        return clearDepth;
    }

    int[] viewport() {
        return viewport;
    }
}
//#endif
