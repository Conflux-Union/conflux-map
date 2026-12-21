package cn.net.rms.confluxmap.mc.oblique.gpu;

//#if MC<260200
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.oblique.ContinuousSun;
import cn.net.rms.confluxmap.core.oblique.DaylightAtmosphere;
import cn.net.rms.confluxmap.core.oblique.FreeOrbitCamera;
import cn.net.rms.confluxmap.core.oblique.FreeOrbitProjection;
import cn.net.rms.confluxmap.core.oblique.ObliqueMeshFeed;
import cn.net.rms.confluxmap.core.oblique.ObliqueShadowMath;
import cn.net.rms.confluxmap.core.oblique.ObliqueTileService;
import cn.net.rms.confluxmap.core.oblique.ObliqueUniforms;
import cn.net.rms.confluxmap.core.oblique.TickAccelerationLock;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshData;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshKey;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkShellMesher;
import cn.net.rms.confluxmap.core.oblique.mesh.MeshVertexFormat;
import cn.net.rms.confluxmap.mc.oblique.CpuObliqueBackend;
import cn.net.rms.confluxmap.mc.oblique.ObliqueRenderBackend;
import cn.net.rms.confluxmap.mc.oblique.ObliqueRenderRequest;
import cn.net.rms.confluxmap.mc.snapshot.McChunkShellExtractor;
import com.mojang.blaze3d.systems.RenderSystem;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.SimpleFramebuffer;
import net.minecraft.client.world.ClientWorld;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
//#if MC<12105
import com.mojang.blaze3d.platform.GlStateManager;
//#endif
//#if MC>=12105 && MC<12111
//$$ import com.mojang.blaze3d.textures.FilterMode;
//#endif

/**
 * OpenGL 3.3 oblique terrain backend for Full Mode 3D (MC 1.17.1-26.1.2).
 *
 * <p>Renders the visible M2 chunk meshes offscreen into a vanilla {@link SimpleFramebuffer} color
 * texture through two raw GL passes:
 * <ol>
 *   <li>shadow depth pass into a {@code 2048x2048} (or {@code 1024x1024}) depth texture when
 *       shadows are enabled and the continuous sun/moon shadow strength is non-trivial;</li>
 *   <li>scene pass (opaque + cutout first, then translucent water with depth-write disabled and
 *       standard alpha blending) into the vanilla color texture with a {@code GL_DEPTH_COMPONENT24}
 *       renderbuffer.</li>
 * </ol>
 * Every raw GL call is bracketed by {@link GlStateSnapshot} capture/restore so vanilla
 * {@code GlStateManager}, Sodium, and Iris observe the exact state they had on entry. After the
 * raw passes the color texture is composited in the GUI stage through
 * {@link ObliqueComposite} / {@code TextureBinds}.
 *
 * <p>Per-chunk GPU meshes live in a bounded access-order LRU cache (default 64 MiB of vertex and
 * index bytes). {@link #resetPlanners()} and off-thread {@link #close()} calls only set deferred
 * flags; actual GL deletions run on the render thread on the next frame or on the thread that owns
 * the context.
 */
public final class Gl33ObliqueBackend implements ObliqueRenderBackend {
    private static final int SHADOW_SIZE = 2048;
    private static final int FALLBACK_SHADOW_SIZE = 1024;
    private static final int MIN_TEXTURE_SIZE = 1024;
    private static final long DEFAULT_GPU_MESH_BUDGET_BYTES = 192L * 1024L * 1024L;
    private static final int MIN_TERRAIN_Y = -64;
    private static final int MAX_TERRAIN_Y = 320;
    private static final float SHADOW_BIAS = 0.002f;
    private static final float FOG_DENSITY = 0.35f;
    private static final float SHADOW_POLYGON_OFFSET_FACTOR = 1.2f;
    private static final float SHADOW_POLYGON_OFFSET_UNITS = 2.0f;

    private int program;
    private int shadowLoc = -1;
    private int frameUbo;
    private int shadowFrameUbo;
    private int drawUbo;
    private int shadowFbo;
    private int shadowDepthTex;
    private int dummyDepthTex;
    private int dummyFbo;
    private int sceneFbo;
    private int sceneDepthRbo;
    private SimpleFramebuffer target;
    private int targetW;
    private int targetH;
    private int targetColorId;
    private int maxTextureSize = MIN_TEXTURE_SIZE;
    private int shadowSize = SHADOW_SIZE;

    private final Map<ChunkMeshKey, GpuMesh> meshes = new LinkedHashMap<>(64, 0.75f, true);
    private long gpuMeshBytes;
    private final long gpuMeshBudgetBytes = DEFAULT_GPU_MESH_BUDGET_BYTES;
    private int frameCounter;
    private long lastSessionToken = Long.MIN_VALUE;
    private volatile boolean pendingMeshClear;
    private volatile boolean pendingClose;
    private volatile boolean closed;
    private FrameStats lastStats = new FrameStats(
        DaylightAtmosphere.presetForHour(14), DaylightAtmosphere.LOCKED_SHADOW_SLOT, false, 0, 0, 0
    );
    private final GlStateSnapshot glState = new GlStateSnapshot();
    private final ByteBuffer frameBytes = BufferUtils
        .createByteBuffer(ObliqueUniforms.FRAME_UBO_BYTES)
        .order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer shadowFrameBytes = BufferUtils
        .createByteBuffer(ObliqueUniforms.FRAME_UBO_BYTES)
        .order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer drawBytes = BufferUtils
        .createByteBuffer(ObliqueUniforms.DRAW_UBO_BYTES)
        .order(ByteOrder.LITTLE_ENDIAN);

    private Gl33ObliqueBackend() {
    }

    /**
     * Probes OpenGL 3.3+, compiles the GLSL 330 shaders, and allocates the UBOs, shadow map, dummy
     * depth texture, and scene framebuffer. Throws {@link IllegalStateException} on any failure
     * after quietly deleting everything allocated so far.
     */
    public static ObliqueRenderBackend create() {
        final Gl33ObliqueBackend backend = new Gl33ObliqueBackend();
        try {
            backend.initOnRenderThread();
            return backend;
        } catch (final Throwable error) {
            backend.closeQuietly();
            throw new IllegalStateException("ConfluxMap GL33 oblique backend unavailable", error);
        }
    }

    @Override
    public String id() {
        return "gl33";
    }

    @Override
    public boolean isOperational() {
        return !closed && !pendingClose
            && program != 0 && frameUbo != 0 && shadowFrameUbo != 0 && drawUbo != 0
            && shadowFbo != 0 && shadowDepthTex != 0 && dummyDepthTex != 0
            && sceneFbo != 0;
    }

    @Override
    public FrameStats lastStats() {
        return lastStats;
    }

    @Override
    public void resetPlanners() {
        if (!closed) {
            pendingMeshClear = true;
        }
    }

    @Override
    public void render(final ObliqueRenderRequest request) {
        if (pendingClose) {
            if (RenderSystem.isOnRenderThread()) {
                closeOnRenderThread();
            }
            closed = true;
            throw new IllegalStateException("Gl33ObliqueBackend is closed");
        }
        if (closed) {
            throw new IllegalStateException("Gl33ObliqueBackend is closed");
        }
        if (!RenderSystem.isOnRenderThread()) {
            throw new IllegalStateException("Gl33ObliqueBackend.render must run on the render thread");
        }
        if (request == null || !request.full3d() || request.freeOrbit() == null || request.meshFeed() == null) {
            throw new IllegalArgumentException("Gl33ObliqueBackend requires a full-3D request");
        }

        if (pendingMeshClear) {
            pendingMeshClear = false;
            clearGpuMeshesOnRenderThread();
        }
        final long sessionToken = request.session() != null ? request.session().token() : 0L;
        if (sessionToken != lastSessionToken) {
            lastSessionToken = sessionToken;
            clearGpuMeshesOnRenderThread();
        }

        final int viewportWidth = request.viewportWidth();
        final int viewportHeight = request.viewportHeight();
        if (viewportWidth <= 0 || viewportHeight <= 0) {
            return;
        }

        final FreeOrbitProjection freeOrbit = request.freeOrbit();
        final ObliqueMeshFeed meshFeed = request.meshFeed();
        final ConfluxConfig config = request.config();
        final ObliqueTileService service = request.obliqueService();

        // Continuous sun/moon lighting, tick-acceleration lock, and synchronized shadow slot.
        final ClientWorld mcWorld = MinecraftClient.getInstance().world;
        final long nowMs = System.nanoTime() / 1_000_000L;
        final long dayTime = mcWorld != null ? McChunkShellExtractor.currentDayTime(mcWorld) : 8000L;
        final float tickRate = mcWorld != null ? McChunkShellExtractor.currentTickRate(mcWorld) : 20.0f;
        final boolean sprinting = mcWorld != null && McChunkShellExtractor.isTickSprinting(mcWorld);
        final boolean tickAccelLocked = service != null
            && service.tickAccelerationLock().update(nowMs, dayTime, tickRate, sprinting);
        final boolean autoDaylight = config == null || config.obliqueAutoDaylight;
        final int manualHour = config != null ? config.obliqueManualHour : 14;
        final DaylightAtmosphere.HourPreset activePreset = autoDaylight
            ? (tickAccelLocked
                ? TickAccelerationLock.LOCKED_PRESET
                : DaylightAtmosphere.presetForDayTime(dayTime))
            : DaylightAtmosphere.presetForHour(manualHour);
        final ContinuousSun.State sun = autoDaylight
            ? (tickAccelLocked
                ? ContinuousSun.atHour(TickAccelerationLock.LOCKED_PRESET.hour24())
                : ContinuousSun.atTicks(dayTime))
            : ContinuousSun.atHour(manualHour);
        final int displaySlot = service != null
            ? service.resolveSynchronizedShadowSlot(activePreset)
            : activePreset.shadowSlot();
        final boolean shadowsEnabled = config == null || config.obliqueShowShadows;
        final boolean shadowPassActive = shadowsEnabled && sun.shadowStrength() > 0.001f;
        final int lod = selectGpuObliqueLod(
            freeOrbit.camera().blocksPerPixel(),
            config != null ? config.mapQuality : null
        );

        // Collect the visible chunk meshes on the CPU before opening the raw GL bracket.
        final List<ObliqueMeshFeed.MeshEntry> drawableEntries = new ArrayList<>();
        final DimensionId dimension = request.session() != null && request.session().dimension() != null
            ? request.session().dimension()
            : DimensionId.OVERWORLD;
        final MapLayer.Type layerType = request.baseLayer() != null && request.baseLayer().type() != null
            ? request.baseLayer().type()
            : MapLayer.Type.SURFACE;
        meshFeed.collectVisible(
            dimension, layerType, freeOrbit, lod, MIN_TERRAIN_Y, MAX_TERRAIN_Y, sessionToken,
            entry -> {
                if (entry == null || entry.key() == null || entry.data() == null) {
                    return;
                }
                final ChunkMeshData data = entry.data();
                if (data.vertexCount() == 0
                    || data.opaqueIndexCount() + data.translucentIndexCount() == 0) {
                    return;
                }
                drawableEntries.add(entry);
            }
        );
        final int visibleSlots = drawableEntries.size();
        final FrameStats stats = new FrameStats(
            activePreset,
            displaySlot,
            tickAccelLocked,
            lod,
            visibleSlots,
            shadowsEnabled ? visibleSlots : 0
        );

        // Target pixel size from GUI viewport * window scale, clamped uniformly to GL_MAX_TEXTURE_SIZE.
        final double scaleFactor = MinecraftClient.getInstance().getWindow().getScaleFactor();
        final int guiScale = Math.max(1, (int) Math.round(scaleFactor));
        int pxW = (int) Math.max(1L, Math.min(Integer.MAX_VALUE, (long) viewportWidth * guiScale));
        int pxH = (int) Math.max(1L, Math.min(Integer.MAX_VALUE, (long) viewportHeight * guiScale));
        final int maxDim = Math.max(pxW, pxH);
        if (maxDim > maxTextureSize) {
            final double clamp = maxTextureSize / (double) maxDim;
            pxW = Math.max(1, (int) Math.floor(pxW * clamp));
            pxH = Math.max(1, (int) Math.floor(pxH * clamp));
        }

        // Pack the frame UBO (OpenGL clip depth is [-1, 1] so isZZeroToOne = false).
        final FreeOrbitCamera camera = freeOrbit.camera();
        final float[] viewProj = camera.viewProjectionMatrix();
        final FreeOrbitProjection.VisibleBounds visibleBounds =
            freeOrbit.visibleWorldBounds(MIN_TERRAIN_Y, MAX_TERRAIN_Y);
        final FreeOrbitProjection.WorldBounds shadowBounds = new FreeOrbitProjection.WorldBounds(
            visibleBounds.minX(), visibleBounds.maxX(),
            MIN_TERRAIN_Y, MAX_TERRAIN_Y,
            visibleBounds.minZ(), visibleBounds.maxZ()
        );
        final float[] lightViewProj = ObliqueShadowMath.computeLightViewProj(
            shadowBounds, sun.dirX(), sun.dirY(), sun.dirZ(), shadowSize
        );
        final double radius = Math.max(
            64.0,
            Math.hypot(camera.halfWidthBlocks(), camera.halfHeightBlocks())
        );
        final float fogStart = (float) (radius * 0.9);
        final float fogEnd = (float) Math.max(fogStart + 16.0, radius * 2.2);
        ObliqueUniforms.packFrame(
            frameBytes,
            viewProj,
            lightViewProj,
            sun,
            SHADOW_BIAS,
            FOG_DENSITY,
            fogStart,
            fogEnd,
            (float) camera.centerX(),
            (float) camera.centerY(),
            (float) camera.centerZ(),
            (float) Math.toRadians(camera.pitchDeg()),
            false,
            shadowSize,
            shadowsEnabled
        );
        // Shadow pass: the vertex shader always projects with uViewProj, so feed the light
        // matrix there and disable shadow sampling for this pass.
        ObliqueUniforms.packFrame(
            shadowFrameBytes,
            lightViewProj,
            lightViewProj,
            sun,
            SHADOW_BIAS,
            FOG_DENSITY,
            fogStart,
            fogEnd,
            (float) camera.centerX(),
            (float) camera.centerY(),
            (float) camera.centerZ(),
            (float) Math.toRadians(camera.pitchDeg()),
            false,
            shadowSize,
            false
        );

        // Create/recreate the vanilla target outside the raw bracket so GlStateManager-managed
        // constructors stay cache-consistent with the driver; the raw FBO attach happens inside.
        final boolean targetRecreated = ensureTarget(pxW, pxH);

        final int frameIndex = nextFrameIndex();
        glState.capture();
        try {
            if (targetRecreated) {
                try {
                    attachSceneFbo(pxW, pxH);
                } catch (final RuntimeException | Error error) {
                    targetW = 0;
                    targetH = 0;
                    throw error;
                }
            }

            final List<GpuMesh> drawList = new ArrayList<>(drawableEntries.size());
            for (final ObliqueMeshFeed.MeshEntry entry : drawableEntries) {
                final GpuMesh mesh = obtainGpuMesh(entry, frameIndex);
                if (mesh != null) {
                    drawList.add(mesh);
                }
            }
            evictGpuMeshes(frameIndex);

            drawFrame(drawList, shadowPassActive, request.backgroundColorArgb());
        } finally {
            glState.restore();
        }

        composite(request);
        lastStats = stats;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (RenderSystem.isOnRenderThread()) {
            try {
                closeOnRenderThread();
            } catch (final Throwable ignored) {
            }
        } else {
            pendingClose = true;
        }
    }

    // ------------------------------------------------------------------------------------
    // Initialisation / capability probe
    // ------------------------------------------------------------------------------------

    private void initOnRenderThread() {
        if (!RenderSystem.isOnRenderThread()) {
            throw new IllegalStateException("Gl33ObliqueBackend must be initialized on the render thread");
        }
        final String version = GL11.glGetString(GL11.GL_VERSION);
        if (!supportsGl32(version)) {
            throw new IllegalStateException("OpenGL 3.2+ required, found: " + version);
        }
        final int maxTex = GL11.glGetInteger(GL11.GL_MAX_TEXTURE_SIZE);
        if (maxTex < MIN_TEXTURE_SIZE) {
            throw new IllegalStateException("GL_MAX_TEXTURE_SIZE too small: " + maxTex);
        }
        maxTextureSize = maxTex;
        shadowSize = maxTex >= SHADOW_SIZE ? SHADOW_SIZE : FALLBACK_SHADOW_SIZE;

        final GlStateSnapshot snapshot = new GlStateSnapshot();
        snapshot.capture();
        try {
            createProgram();
            createUbos();
            createShadowResources();
            sceneFbo = GL30.glGenFramebuffers();
            if (sceneFbo == 0) {
                throw new IllegalStateException("glGenFramebuffers failed for scene target");
            }
        } finally {
            snapshot.restore();
        }
    }

    /**
     * Selects mesh LOD {@code 0..4} for GPU Full-3D rendering. Keeps LOD 0 (real ChunkShells and
     * predicted 3D tree trunks) active across normal interactive map zoom up to ~0.90 blocks/px.
     */
    private static int selectGpuObliqueLod(
        final double blocksPerPixel,
        final ConfluxConfig.MapQuality quality
    ) {
        final double slope = quality == null ? 1.0 : quality.slope();
        final double scaled = blocksPerPixel * slope;
        if (scaled <= 0.90) return 0;
        if (scaled <= 1.80) return 1;
        if (scaled <= 3.60) return 2;
        if (scaled <= 7.20) return 3;
        return ChunkShellMesher.MAX_LOD;
    }

    private static boolean supportsGl32(final String version) {
        if (version == null) {
            return false;
        }
        final String[] parts = version.trim().split("[ .]");
        if (parts.length < 2) {
            return false;
        }
        try {
            final int major = Integer.parseInt(parts[0]);
            final int minor = Integer.parseInt(parts[1]);
            return major > 3 || (major == 3 && minor >= 2);
        } catch (final NumberFormatException ignored) {
            return false;
        }
    }

    private void createProgram() {
        final int vertex = compileShader(GL20.GL_VERTEX_SHADER, ObliqueShaderSources.GL_VERTEX, "vertex");
        final int fragment;
        try {
            fragment = compileShader(
                GL20.GL_FRAGMENT_SHADER, ObliqueShaderSources.GL_FRAGMENT, "fragment"
            );
        } catch (final RuntimeException | Error error) {
            GL20.glDeleteShader(vertex);
            throw error;
        }
        int linked = 0;
        try {
            linked = GL20.glCreateProgram();
            if (linked == 0) {
                throw new IllegalStateException("glCreateProgram failed");
            }
            GL20.glAttachShader(linked, vertex);
            GL20.glAttachShader(linked, fragment);
            // Bind attribute and fragment-output locations explicitly so GLSL 150 core works on
            // strict OpenGL 3.2 Core contexts (Intel Windows, macOS, Mesa) without GL 3.3 layout().
            GL20.glBindAttribLocation(linked, 0, "Position");
            GL20.glBindAttribLocation(linked, 1, "Packed");
            GL20.glBindAttribLocation(linked, 2, "Color");
            GL30.glBindFragDataLocation(linked, 0, "fragColor");
            GL20.glLinkProgram(linked);
            final int[] status = new int[1];
            GL20.glGetProgramiv(linked, GL20.GL_LINK_STATUS, status);
            if (status[0] == 0) {
                throw new IllegalStateException(
                    "GL33 program link failed: " + GL20.glGetProgramInfoLog(linked, 8192)
                );
            }
            GL20.glDetachShader(linked, vertex);
            GL20.glDetachShader(linked, fragment);
            program = linked;
            linked = 0;
        } finally {
            if (linked != 0) {
                GL20.glDeleteProgram(linked);
            }
            GL20.glDeleteShader(vertex);
            GL20.glDeleteShader(fragment);
        }

        final int frameBlock = GL31.glGetUniformBlockIndex(program, "ObliqueFrame");
        if (frameBlock == GL31.GL_INVALID_INDEX) {
            throw new IllegalStateException("GL33 shader is missing the ObliqueFrame uniform block");
        }
        GL31.glUniformBlockBinding(program, frameBlock, 0);
        final int drawBlock = GL31.glGetUniformBlockIndex(program, "ObliqueDraw");
        if (drawBlock == GL31.GL_INVALID_INDEX) {
            throw new IllegalStateException("GL33 shader is missing the ObliqueDraw uniform block");
        }
        GL31.glUniformBlockBinding(program, drawBlock, 1);
        shadowLoc = GL20.glGetUniformLocation(program, "ShadowMap");
    }

    private static int compileShader(final int type, final String source, final String label) {
        final int shader = GL20.glCreateShader(type);
        if (shader == 0) {
            throw new IllegalStateException("glCreateShader failed for " + label + " shader");
        }
        GL20.glShaderSource(shader, source);
        GL20.glCompileShader(shader);
        final int[] status = new int[1];
        GL20.glGetShaderiv(shader, GL20.GL_COMPILE_STATUS, status);
        if (status[0] == 0) {
            final String log = GL20.glGetShaderInfoLog(shader, 8192);
            GL20.glDeleteShader(shader);
            throw new IllegalStateException("GL33 " + label + " shader compile failed: " + log);
        }
        return shader;
    }

    private void createUbos() {
        frameUbo = GL15.glGenBuffers();
        if (frameUbo == 0) {
            throw new IllegalStateException("glGenBuffers failed for frame UBO");
        }
        GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, frameUbo);
        GL15.glBufferData(
            GL31.GL_UNIFORM_BUFFER, ObliqueUniforms.FRAME_UBO_BYTES, GL15.GL_DYNAMIC_DRAW
        );
        shadowFrameUbo = GL15.glGenBuffers();
        if (shadowFrameUbo == 0) {
            throw new IllegalStateException("glGenBuffers failed for shadow frame UBO");
        }
        GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, shadowFrameUbo);
        GL15.glBufferData(
            GL31.GL_UNIFORM_BUFFER, ObliqueUniforms.FRAME_UBO_BYTES, GL15.GL_DYNAMIC_DRAW
        );
        drawUbo = GL15.glGenBuffers();
        if (drawUbo == 0) {
            throw new IllegalStateException("glGenBuffers failed for draw UBO");
        }
        GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, drawUbo);
        GL15.glBufferData(
            GL31.GL_UNIFORM_BUFFER, ObliqueUniforms.DRAW_UBO_BYTES, GL15.GL_DYNAMIC_DRAW
        );
    }

    private void createShadowResources() {
        shadowDepthTex = createDepthTexture(shadowSize, shadowSize);
        shadowFbo = GL30.glGenFramebuffers();
        if (shadowFbo == 0) {
            throw new IllegalStateException("glGenFramebuffers failed for shadow map");
        }
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, shadowFbo);
        GL30.glFramebufferTexture2D(
            GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, shadowDepthTex, 0
        );
        GL11.glDrawBuffer(GL11.GL_NONE);
        GL11.glReadBuffer(GL11.GL_NONE);
        final int shadowStatus = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
        if (shadowStatus != GL30.GL_FRAMEBUFFER_COMPLETE) {
            throw new IllegalStateException(
                "GL33 shadow framebuffer incomplete: 0x" + Integer.toHexString(shadowStatus)
            );
        }

        dummyDepthTex = createDepthTexture(1, 1);
        dummyFbo = GL30.glGenFramebuffers();
        if (dummyFbo == 0) {
            throw new IllegalStateException("glGenFramebuffers failed for dummy depth texture");
        }
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, dummyFbo);
        GL30.glFramebufferTexture2D(
            GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, dummyDepthTex, 0
        );
        GL11.glDrawBuffer(GL11.GL_NONE);
        GL11.glReadBuffer(GL11.GL_NONE);
        final int dummyStatus = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
        if (dummyStatus != GL30.GL_FRAMEBUFFER_COMPLETE) {
            throw new IllegalStateException(
                "GL33 dummy depth framebuffer incomplete: 0x" + Integer.toHexString(dummyStatus)
            );
        }
        GL11.glDepthMask(true);
        GL11.glDisable(GL11.GL_SCISSOR_TEST);
        GL11.glClearDepth(1.0);
        GL11.glClear(GL11.GL_DEPTH_BUFFER_BIT);
        GL30.glDeleteFramebuffers(dummyFbo);
        dummyFbo = 0;
    }

    private static int createDepthTexture(final int width, final int height) {
        final int texture = GL11.glGenTextures();
        if (texture == 0) {
            throw new IllegalStateException("glGenTextures failed for depth texture");
        }
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
        GL11.glTexImage2D(
            GL11.GL_TEXTURE_2D, 0, GL14.GL_DEPTH_COMPONENT24, width, height, 0,
            GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, (ByteBuffer) null
        );
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        // Manual PCF comparison in the shader: never enable hardware depth compare mode.
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL14.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);
        return texture;
    }

    // ------------------------------------------------------------------------------------
    // Offscreen target management
    // ------------------------------------------------------------------------------------

    private boolean ensureTarget(final int pxW, final int pxH) {
        if (target != null && targetW == pxW && targetH == pxH) {
            return false;
        }
        recreateTarget(pxW, pxH);
        return true;
    }

    private void recreateTarget(final int pxW, final int pxH) {
        final GlStateSnapshot pre = new GlStateSnapshot();
        pre.capture();
        try {
            detachSceneFboRaw();
            if (target != null) {
                target.delete();
                target = null;
            }
            targetW = 0;
            targetH = 0;
            targetColorId = 0;
            //#if MC>=12105
            //$$ target = new SimpleFramebuffer("Conflux Map 3D", pxW, pxH, false);
            //#elseif MC>=12103
            //$$ target = new SimpleFramebuffer(pxW, pxH, false);
            //#else
            target = new SimpleFramebuffer(pxW, pxH, false, MinecraftClient.IS_SYSTEM_MAC);
            //#endif
            //#if MC>=12105
            //$$ targetColorId = rawGlTextureId(target);
            //#else
            targetColorId = target.getColorAttachment();
            //#endif
            if (targetColorId <= 0) {
                throw new IllegalStateException(
                    "GL33 target framebuffer exposes no raw GL color texture id"
                );
            }
            targetW = pxW;
            targetH = pxH;
        } catch (final RuntimeException | Error error) {
            if (target != null) {
                try {
                    target.delete();
                } catch (final RuntimeException | Error ignored) {
                }
                target = null;
            }
            targetW = 0;
            targetH = 0;
            targetColorId = 0;
            throw error;
        } finally {
            restoreVanillaManagedState(pre);
        }
    }

    private void attachSceneFbo(final int pxW, final int pxH) {
        if (sceneFbo == 0) {
            sceneFbo = GL30.glGenFramebuffers();
            if (sceneFbo == 0) {
                throw new IllegalStateException("glGenFramebuffers failed for scene target");
            }
        }
        sceneDepthRbo = GL30.glGenRenderbuffers();
        if (sceneDepthRbo == 0) {
            throw new IllegalStateException("glGenRenderbuffers failed for scene depth");
        }
        GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, sceneDepthRbo);
        GL30.glRenderbufferStorage(
            GL30.GL_RENDERBUFFER, GL14.GL_DEPTH_COMPONENT24, pxW, pxH
        );
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, sceneFbo);
        GL30.glFramebufferTexture2D(
            GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
            GL11.GL_TEXTURE_2D, targetColorId, 0
        );
        GL30.glFramebufferRenderbuffer(
            GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT,
            GL30.GL_RENDERBUFFER, sceneDepthRbo
        );
        GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);
        GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
        final int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
        if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
            throw new IllegalStateException(
                "GL33 scene framebuffer incomplete: 0x" + Integer.toHexString(status)
            );
        }
    }

    private void detachSceneFboRaw() {
        if (sceneFbo != 0) {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, sceneFbo);
            GL30.glFramebufferTexture2D(
                GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, 0, 0
            );
            GL30.glFramebufferRenderbuffer(
                GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL30.GL_RENDERBUFFER, 0
            );
        }
        if (sceneDepthRbo != 0) {
            GL30.glDeleteRenderbuffers(sceneDepthRbo);
            sceneDepthRbo = 0;
        }
    }

    /**
     * Restores raw GL state and resynchronises vanilla's {@code GlStateManager} cache on versions
     * that have one (< 1.21.5). The vanilla target constructor and {@code delete()} go through
     * {@code GlStateManager}, so restoring raw state alone would leave the cache stale.
     */
    private static void restoreVanillaManagedState(final GlStateSnapshot state) {
        state.restore();
        //#if MC<12105
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, state.framebufferBinding());
        if (state.readFramebufferBinding() != state.framebufferBinding()) {
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, state.readFramebufferBinding());
        }
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        GlStateManager._bindTexture(state.unit0TextureBinding());
        if (state.activeTexture() != GL13.GL_TEXTURE0) {
            GlStateManager._activeTexture(state.activeTexture());
            GlStateManager._bindTexture(state.activeUnitTextureBinding());
        }
        if (state.depthTestEnabled()) {
            GlStateManager._enableDepthTest();
        } else {
            GlStateManager._disableDepthTest();
        }
        if (state.blendEnabled()) {
            GlStateManager._enableBlend();
        } else {
            GlStateManager._disableBlend();
        }
        final int[] colorMask = state.colorWriteMask();
        GlStateManager._colorMask(
            colorMask[0] != 0, colorMask[1] != 0, colorMask[2] != 0, colorMask[3] != 0
        );
        GlStateManager._depthMask(state.depthWriteMask());
        final float[] clearColor = state.clearColor();
        GlStateManager._clearColor(clearColor[0], clearColor[1], clearColor[2], clearColor[3]);
        GlStateManager._clearDepth(state.clearDepth());
        final int[] viewport = state.viewport();
        GlStateManager._viewport(viewport[0], viewport[1], viewport[2], viewport[3]);
        //#endif
    }

    /**
     * Resolves the raw GL texture name backing a vanilla framebuffer's color attachment across
     * Yarn 1.21.5-1.21.11 ({@code getColorAttachment}, {@code getGlId()}) and unobfuscated
     * 26.x ({@code getColorTexture}, {@code glId()}), including {@code GpuTextureView} indirection.
     */
    private static int rawGlTextureId(final Object framebuffer) {
        if (framebuffer == null) {
            return 0;
        }
        for (final String getter : new String[] {"getColorAttachment", "getColorTexture"}) {
            final Object value = invokeNoArg(framebuffer, getter);
            if (value == null) {
                continue;
            }
            final int id = glIdOf(value);
            if (id > 0) {
                return id;
            }
            final int viaTexture = glIdOf(invokeNoArg(value, "texture"));
            if (viaTexture > 0) {
                return viaTexture;
            }
        }
        for (final String getter : new String[] {"getColorAttachmentView", "getColorTextureView"}) {
            final Object view = invokeNoArg(framebuffer, getter);
            if (view == null) {
                continue;
            }
            final int id = glIdOf(view);
            if (id > 0) {
                return id;
            }
            final int viaTexture = glIdOf(invokeNoArg(view, "texture"));
            if (viaTexture > 0) {
                return viaTexture;
            }
        }
        return glIdOf(framebuffer);
    }

    private static int glIdOf(final Object object) {
        if (object == null) {
            return 0;
        }
        if (object instanceof Number) {
            return ((Number) object).intValue();
        }
        Object value = invokeNoArg(object, "getGlId");
        if (!(value instanceof Number)) {
            value = invokeNoArg(object, "glId");
        }
        return value instanceof Number ? ((Number) value).intValue() : 0;
    }

    private static Object invokeNoArg(final Object target, final String name) {
        if (target == null) {
            return null;
        }
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                final Method method = type.getDeclaredMethod(name);
                try {
                    method.setAccessible(true);
                } catch (final Throwable ignored) {
                }
                return method.invoke(target);
            } catch (final NoSuchMethodException ignored) {
                type = type.getSuperclass();
            } catch (final Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------------------------
    // Frame passes
    // ------------------------------------------------------------------------------------

    private void drawFrame(
        final List<GpuMesh> drawList,
        final boolean shadowPassActive,
        final int backgroundColorArgb
    ) {
        GL30.glBindBufferBase(GL31.GL_UNIFORM_BUFFER, 1, drawUbo);
        GL20.glUseProgram(program);
        if (shadowLoc >= 0) {
            GL20.glUniform1i(shadowLoc, 0);
        }

        if (shadowPassActive) {
            GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, shadowFrameUbo);
            GL15.glBufferSubData(GL31.GL_UNIFORM_BUFFER, 0L, shadowFrameBytes);
            GL30.glBindBufferBase(GL31.GL_UNIFORM_BUFFER, 0, shadowFrameUbo);
            drawShadowPass(drawList);
        }
        GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, frameUbo);
        GL15.glBufferSubData(GL31.GL_UNIFORM_BUFFER, 0L, frameBytes);
        GL30.glBindBufferBase(GL31.GL_UNIFORM_BUFFER, 0, frameUbo);
        drawScenePass(drawList, shadowPassActive, backgroundColorArgb);
    }

    private void drawShadowPass(final List<GpuMesh> drawList) {
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, shadowFbo);
        GL11.glViewport(0, 0, shadowSize, shadowSize);
        GL11.glDisable(GL11.GL_SCISSOR_TEST);
        GL11.glEnable(GL11.GL_DEPTH_TEST);
        GL11.glDepthFunc(GL11.GL_LESS);
        GL11.glDepthMask(true);
        GL11.glColorMask(false, false, false, false);
        GL11.glDisable(GL11.GL_BLEND);
        GL11.glDisable(GL11.GL_CULL_FACE);
        GL11.glEnable(GL11.GL_POLYGON_OFFSET_FILL);
        GL11.glPolygonOffset(SHADOW_POLYGON_OFFSET_FACTOR, SHADOW_POLYGON_OFFSET_UNITS);
        GL11.glClearDepth(1.0);
        GL11.glClear(GL11.GL_DEPTH_BUFFER_BIT);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        // Avoid sampling the shadow depth texture while writing to it.
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, dummyDepthTex);

        for (final GpuMesh mesh : drawList) {
            if (mesh.opaqueCount <= 0) {
                continue;
            }
            GL30.glBindVertexArray(mesh.vao);
            updateDrawUbo(mesh);
            GL11.glDrawElements(GL11.GL_TRIANGLES, mesh.opaqueCount, GL11.GL_UNSIGNED_INT, 0L);
        }
        GL11.glDisable(GL11.GL_POLYGON_OFFSET_FILL);
    }

    private void drawScenePass(
        final List<GpuMesh> drawList,
        final boolean shadowPassActive,
        final int backgroundColorArgb
    ) {
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, sceneFbo);
        GL11.glViewport(0, 0, targetW, targetH);
        GL11.glDisable(GL11.GL_SCISSOR_TEST);
        GL11.glDisable(GL11.GL_POLYGON_OFFSET_FILL);
        GL11.glColorMask(true, true, true, true);
        GL11.glDepthMask(true);
        GL11.glEnable(GL11.GL_DEPTH_TEST);
        GL11.glDepthFunc(GL11.GL_LEQUAL);
        GL11.glEnable(GL11.GL_CULL_FACE);
        GL11.glCullFace(GL11.GL_BACK);
        GL11.glFrontFace(GL11.GL_CCW);
        GL11.glDisable(GL11.GL_BLEND);

        final float bgR = ((backgroundColorArgb >> 16) & 0xFF) / 255.0f;
        final float bgG = ((backgroundColorArgb >> 8) & 0xFF) / 255.0f;
        final float bgB = (backgroundColorArgb & 0xFF) / 255.0f;
        GL11.glClearColor(bgR, bgG, bgB, 1.0f);
        GL11.glClearDepth(1.0);
        GL11.glClear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT);

        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        GL11.glBindTexture(
            GL11.GL_TEXTURE_2D, shadowPassActive ? shadowDepthTex : dummyDepthTex
        );

        for (final GpuMesh mesh : drawList) {
            if (mesh.opaqueCount <= 0) {
                continue;
            }
            GL30.glBindVertexArray(mesh.vao);
            updateDrawUbo(mesh);
            GL11.glDrawElements(GL11.GL_TRIANGLES, mesh.opaqueCount, GL11.GL_UNSIGNED_INT, 0L);
        }

        boolean translucentPassStarted = false;
        for (final GpuMesh mesh : drawList) {
            if (mesh.translucentCount <= 0) {
                continue;
            }
            if (!translucentPassStarted) {
                GL11.glEnable(GL11.GL_BLEND);
                GL14.glBlendFuncSeparate(
                    GL11.GL_SRC_ALPHA,
                    GL11.GL_ONE_MINUS_SRC_ALPHA,
                    GL11.GL_ONE,
                    GL11.GL_ONE_MINUS_SRC_ALPHA
                );
                GL20.glBlendEquationSeparate(GL14.GL_FUNC_ADD, GL14.GL_FUNC_ADD);
                GL11.glDepthMask(false);
                translucentPassStarted = true;
            }
            GL30.glBindVertexArray(mesh.vao);
            updateDrawUbo(mesh);
            GL11.glDrawElements(
                GL11.GL_TRIANGLES,
                mesh.translucentCount,
                GL11.GL_UNSIGNED_INT,
                (long) mesh.translucentOffset * MeshVertexFormat.INDEX_BYTES
            );
        }
        if (translucentPassStarted) {
            GL11.glDepthMask(true);
        }
    }

    private void updateDrawUbo(final GpuMesh mesh) {
        ObliqueUniforms.packDraw(drawBytes, mesh.originX, mesh.originY, mesh.originZ);
        GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, drawUbo);
        GL15.glBufferSubData(GL31.GL_UNIFORM_BUFFER, 0L, drawBytes);
    }

    private void composite(final ObliqueRenderRequest request) {
        if (target == null) {
            return;
        }
        //#if MC>=12111
        //$$ ObliqueComposite.draw(
        //$$     request.matrices(), target.getColorAttachmentView(),
        //$$     (float) request.viewportWidth(), (float) request.viewportHeight()
        //$$ );
        //#elseif MC>=12108
        //$$ target.setFilter(FilterMode.LINEAR);
        //$$ ObliqueComposite.draw(
        //$$     request.matrices(), target.getColorAttachmentView(),
        //$$     (float) request.viewportWidth(), (float) request.viewportHeight()
        //$$ );
        //#elseif MC>=12105
        //$$ target.setFilter(FilterMode.LINEAR);
        //$$ ObliqueComposite.draw(
        //$$     request.matrices(), target.getColorAttachment(),
        //$$     (float) request.viewportWidth(), (float) request.viewportHeight()
        //$$ );
        //#else
        target.setTexFilter(GL11.GL_LINEAR);
        ObliqueComposite.draw(
            request.matrices(), targetColorId,
            (float) request.viewportWidth(), (float) request.viewportHeight()
        );
        //#endif
    }

    // ------------------------------------------------------------------------------------
    // Per-mesh GPU resource cache
    // ------------------------------------------------------------------------------------

    private int nextFrameIndex() {
        if (frameCounter == Integer.MAX_VALUE) {
            for (final GpuMesh mesh : meshes.values()) {
                mesh.lastFrame = 0;
            }
            frameCounter = 1;
            return frameCounter;
        }
        return ++frameCounter;
    }

    private GpuMesh obtainGpuMesh(final ObliqueMeshFeed.MeshEntry entry, final int frameIndex) {
        final ChunkMeshKey key = entry.key();
        final ChunkMeshData data = entry.data();
        GpuMesh existing = meshes.get(key);
        if (existing != null && (existing.revision != entry.revision() || existing.data != data)) {
            meshes.remove(key);
            gpuMeshBytes -= existing.gpuBytes;
            deleteGpuMesh(existing);
            existing = null;
        }
        if (existing != null) {
            existing.originX = entry.originX();
            existing.originY = entry.originY();
            existing.originZ = entry.originZ();
            existing.lastFrame = frameIndex;
            return existing;
        }
        final GpuMesh created = uploadGpuMesh(entry, frameIndex);
        meshes.put(key, created);
        gpuMeshBytes += created.gpuBytes;
        return created;
    }

    private static GpuMesh uploadGpuMesh(
        final ObliqueMeshFeed.MeshEntry entry,
        final int frameIndex
    ) {
        final ChunkMeshData data = entry.data();
        final int vertexCount = data.vertexCount();
        final int indexCount = data.indexCount();
        final int opaqueCount = data.opaqueIndexCount();
        final int translucentCount = data.translucentIndexCount();
        final int translucentOffset = opaqueCount;
        int vao = 0;
        int vbo = 0;
        int ibo = 0;
        try {
            vao = GL30.glGenVertexArrays();
            if (vao == 0) {
                throw new IllegalStateException("glGenVertexArrays failed");
            }
            GL30.glBindVertexArray(vao);
            vbo = GL15.glGenBuffers();
            if (vbo == 0) {
                throw new IllegalStateException("glGenBuffers failed for mesh VBO");
            }
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GL15.glBufferData(
                GL15.GL_ARRAY_BUFFER,
                directBytes(data.vertexBuffer(), vertexCount * MeshVertexFormat.VERTEX_BYTES),
                GL15.GL_STATIC_DRAW
            );
            GL20.glVertexAttribPointer(
                0, 3, GL11.GL_FLOAT, false,
                MeshVertexFormat.VERTEX_BYTES, (long) MeshVertexFormat.OFFSET_POSITION
            );
            GL30.glVertexAttribIPointer(
                1, 1, GL11.GL_UNSIGNED_INT,
                MeshVertexFormat.VERTEX_BYTES, (long) MeshVertexFormat.OFFSET_ATTRIBUTES
            );
            GL20.glVertexAttribPointer(
                2, 4, GL11.GL_UNSIGNED_BYTE, true,
                MeshVertexFormat.VERTEX_BYTES, (long) MeshVertexFormat.OFFSET_COLOR
            );
            GL20.glEnableVertexAttribArray(0);
            GL20.glEnableVertexAttribArray(1);
            GL20.glEnableVertexAttribArray(2);

            ibo = GL15.glGenBuffers();
            if (ibo == 0) {
                throw new IllegalStateException("glGenBuffers failed for mesh IBO");
            }
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, ibo);
            GL15.glBufferData(
                GL15.GL_ELEMENT_ARRAY_BUFFER,
                directInts(data.indexBuffer(), indexCount),
                GL15.GL_STATIC_DRAW
            );
            final long gpuBytes = (long) vertexCount * MeshVertexFormat.VERTEX_BYTES
                + (long) indexCount * MeshVertexFormat.INDEX_BYTES;
            return new GpuMesh(
                vao, vbo, ibo, entry.revision(), data,
                vertexCount, opaqueCount, translucentOffset, translucentCount,
                entry.originX(), entry.originY(), entry.originZ(),
                gpuBytes, frameIndex
            );
        } catch (final RuntimeException | Error error) {
            if (ibo != 0) {
                GL15.glDeleteBuffers(ibo);
            }
            if (vbo != 0) {
                GL15.glDeleteBuffers(vbo);
            }
            if (vao != 0) {
                GL30.glDeleteVertexArrays(vao);
            }
            throw error;
        }
    }

    private static ByteBuffer directBytes(final ByteBuffer source, final int length) {
        final ByteBuffer src = source.duplicate();
        src.position(0);
        src.limit(Math.min(length, src.capacity()));
        final ByteBuffer dst = BufferUtils.createByteBuffer(src.remaining());
        dst.put(src);
        dst.flip();
        return dst;
    }

    private static IntBuffer directInts(final ByteBuffer source, final int intCount) {
        final ByteBuffer src = source.duplicate();
        src.position(0);
        src.limit(Math.min(intCount * MeshVertexFormat.INDEX_BYTES, src.capacity()));
        final IntBuffer ints = src.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        final IntBuffer dst = BufferUtils.createIntBuffer(ints.remaining());
        dst.put(ints);
        dst.flip();
        return dst;
    }

    private void evictGpuMeshes(final int frameIndex) {
        if (gpuMeshBytes <= gpuMeshBudgetBytes) {
            return;
        }
        final Iterator<Map.Entry<ChunkMeshKey, GpuMesh>> iterator = meshes.entrySet().iterator();
        while (gpuMeshBytes > gpuMeshBudgetBytes && iterator.hasNext()) {
            final GpuMesh mesh = iterator.next().getValue();
            if (mesh.lastFrame == frameIndex) {
                continue;
            }
            iterator.remove();
            gpuMeshBytes -= mesh.gpuBytes;
            deleteGpuMesh(mesh);
        }
    }

    private void clearGpuMeshesOnRenderThread() {
        if (meshes.isEmpty()) {
            gpuMeshBytes = 0L;
            return;
        }
        final GlStateSnapshot snapshot = new GlStateSnapshot();
        snapshot.capture();
        try {
            clearGpuMeshesRaw();
        } finally {
            snapshot.restore();
        }
    }

    private void clearGpuMeshesRaw() {
        for (final GpuMesh mesh : meshes.values()) {
            deleteGpuMesh(mesh);
        }
        meshes.clear();
        gpuMeshBytes = 0L;
    }

    private static void deleteGpuMesh(final GpuMesh mesh) {
        if (mesh == null) {
            return;
        }
        if (mesh.vao != 0) {
            GL30.glDeleteVertexArrays(mesh.vao);
        }
        if (mesh.vbo != 0) {
            GL15.glDeleteBuffers(mesh.vbo);
        }
        if (mesh.ibo != 0) {
            GL15.glDeleteBuffers(mesh.ibo);
        }
    }

    // ------------------------------------------------------------------------------------
    // Lifecycle helpers
    // ------------------------------------------------------------------------------------

    private void closeQuietly() {
        closed = true;
        try {
            if (RenderSystem.isOnRenderThread()) {
                closeOnRenderThread();
            } else {
                pendingClose = true;
            }
        } catch (final Throwable ignored) {
        }
    }

    private void closeOnRenderThread() {
        pendingClose = false;
        pendingMeshClear = false;
        final GlStateSnapshot snapshot = new GlStateSnapshot();
        snapshot.capture();
        try {
            clearGpuMeshesRaw();
            // Delete raw FBOs before the vanilla target they may reference.
            if (sceneFbo != 0) {
                GL30.glDeleteFramebuffers(sceneFbo);
                sceneFbo = 0;
            }
            if (sceneDepthRbo != 0) {
                GL30.glDeleteRenderbuffers(sceneDepthRbo);
                sceneDepthRbo = 0;
            }
            if (shadowFbo != 0) {
                GL30.glDeleteFramebuffers(shadowFbo);
                shadowFbo = 0;
            }
            if (dummyFbo != 0) {
                GL30.glDeleteFramebuffers(dummyFbo);
                dummyFbo = 0;
            }
            if (shadowDepthTex != 0) {
                GL11.glDeleteTextures(shadowDepthTex);
                shadowDepthTex = 0;
            }
            if (dummyDepthTex != 0) {
                GL11.glDeleteTextures(dummyDepthTex);
                dummyDepthTex = 0;
            }
            if (program != 0) {
                GL20.glDeleteProgram(program);
                program = 0;
            }
            if (frameUbo != 0) {
                GL15.glDeleteBuffers(frameUbo);
                frameUbo = 0;
            }
            if (shadowFrameUbo != 0) {
                GL15.glDeleteBuffers(shadowFrameUbo);
                shadowFrameUbo = 0;
            }
            if (drawUbo != 0) {
                GL15.glDeleteBuffers(drawUbo);
                drawUbo = 0;
            }
            shadowLoc = -1;
        } finally {
            snapshot.restore();
        }
        if (target != null) {
            final GlStateSnapshot pre = new GlStateSnapshot();
            pre.capture();
            try {
                target.delete();
            } catch (final RuntimeException | Error ignored) {
            } finally {
                restoreVanillaManagedState(pre);
            }
            target = null;
        }
        targetW = 0;
        targetH = 0;
        targetColorId = 0;
    }

    /** One cached GPU chunk mesh. */
    private static final class GpuMesh {
        final int vao;
        final int vbo;
        final int ibo;
        final long revision;
        final ChunkMeshData data;
        final int vertexCount;
        final int opaqueCount;
        final int translucentOffset;
        final int translucentCount;
        final long gpuBytes;
        float originX;
        float originY;
        float originZ;
        int lastFrame;

        GpuMesh(
            final int vao,
            final int vbo,
            final int ibo,
            final long revision,
            final ChunkMeshData data,
            final int vertexCount,
            final int opaqueCount,
            final int translucentOffset,
            final int translucentCount,
            final float originX,
            final float originY,
            final float originZ,
            final long gpuBytes,
            final int lastFrame
        ) {
            this.vao = vao;
            this.vbo = vbo;
            this.ibo = ibo;
            this.revision = revision;
            this.data = data;
            this.vertexCount = vertexCount;
            this.opaqueCount = opaqueCount;
            this.translucentOffset = translucentOffset;
            this.translucentCount = translucentCount;
            this.originX = originX;
            this.originY = originY;
            this.originZ = originZ;
            this.gpuBytes = gpuBytes;
            this.lastFrame = lastFrame;
        }
    }
}
//#endif
