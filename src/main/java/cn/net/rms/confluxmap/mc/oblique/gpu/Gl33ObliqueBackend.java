package cn.net.rms.confluxmap.mc.oblique.gpu;

//#if MC<260200
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.oblique.ContinuousSun;
import cn.net.rms.confluxmap.core.oblique.DaylightAtmosphere;
import cn.net.rms.confluxmap.core.oblique.FreeOrbitCamera;
import cn.net.rms.confluxmap.core.oblique.FreeOrbitProjection;
import cn.net.rms.confluxmap.core.oblique.ObliqueColumnSource;
import cn.net.rms.confluxmap.core.oblique.ObliqueHeightfieldField;
import cn.net.rms.confluxmap.core.oblique.ObliqueMeshFeed;
import cn.net.rms.confluxmap.core.oblique.ObliqueShadowMath;
import cn.net.rms.confluxmap.core.oblique.ObliqueTileService;
import cn.net.rms.confluxmap.core.oblique.ObliqueUniforms;
import cn.net.rms.confluxmap.core.oblique.TickAccelerationLock;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshData;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshKey;
import cn.net.rms.confluxmap.core.oblique.mesh.MeshVertexFormat;
import cn.net.rms.confluxmap.mc.oblique.ObliqueRenderBackend;
import cn.net.rms.confluxmap.mc.oblique.ObliqueRenderRequest;
import cn.net.rms.confluxmap.mc.snapshot.McChunkShellExtractor;
import com.mojang.blaze3d.systems.RenderSystem;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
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
 * texture through raw GL passes:
 * <ol>
 *   <li>shadow depth pass into a {@code 2048x2048} (or {@code 1024x1024}) depth texture when
 *       shadows are enabled and near-field LOD0 meshes are drawn;</li>
 *   <li>scene pass: near-field LOD0 opaque+cutout meshes, mid/far GPU Heightfield DDA raymarching
 *       (with hierarchical max-height mipmap traversal and shadow raymarching), and near-field
 *       translucent water with depth-write disabled and standard alpha blending.</li>
 * </ol>
 * Every raw GL call is bracketed by {@link GlStateSnapshot} capture/restore so vanilla
 * {@code GlStateManager}, Sodium, and Iris observe the exact state they had on entry. After the
 * raw passes the color texture is composited in the GUI stage through
 * {@link ObliqueComposite} / {@code TextureBinds}.
 *
 * <p>Per-chunk GPU meshes live in a bounded access-order LRU cache (default 192 MiB of vertex and
 * index bytes). {@link #resetPlanners()} and off-thread {@link #close()} calls only set deferred
 * flags; actual GL deletions run on the render thread on the next frame or on the thread that owns
 * the context.
 */
public final class Gl33ObliqueBackend implements ObliqueRenderBackend {
    private static final int SHADOW_SIZE = 2048;
    private static final int FALLBACK_SHADOW_SIZE = 1024;
    private static final int MIN_TEXTURE_SIZE = 1024;
    private static final long DEFAULT_GPU_MESH_BUDGET_BYTES = 192L * 1024L * 1024L;
    private static final int MAX_GPU_UPLOADS_PER_FRAME = 128;
    private static final int NEAR_MESH_CHUNK_RADIUS = 16;
    private static final float HYBRID_HEIGHTFIELD_DEPTH_BIAS = 0.0004f;
    private static final int MIN_TERRAIN_Y = -64;
    private static final int MAX_TERRAIN_Y = 320;
    private static final float FOG_DENSITY = 0.35f;
    private static final float SHADOW_POLYGON_OFFSET_FACTOR = 1.1f;
    private static final float SHADOW_POLYGON_OFFSET_UNITS = 2.0f;

    private int program;
    private int shadowLoc = -1;
    private int heightfieldProgram;
    private int hfHeightTexLoc = -1;
    private int hfColorTexLoc = -1;
    private int frameUbo;
    private int shadowFrameUbo;
    private int drawUbo;
    private int heightfieldUbo;
    private int heightfieldVao;
    private int heightfieldVbo;
    private int heightfieldHeightTex;
    private int heightfieldColorTex;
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
    private int drawUboStride = ObliqueUniforms.DRAW_UBO_BYTES;
    private int drawUboCapacityBytes = 4096;

    private final Map<ChunkMeshKey, GpuMesh> meshes = new LinkedHashMap<>(64, 0.75f, true);
    private final ObliqueHeightfieldField heightfield = new ObliqueHeightfieldField();
    private long heightfieldInvalidationCursor = -1L;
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
    private final ByteBuffer heightfieldUniformBytes = BufferUtils
        .createByteBuffer(ObliqueHeightfieldField.UNIFORM_BYTES)
        .order(ByteOrder.LITTLE_ENDIAN);
    private ByteBuffer heightfieldUploadScratch;
    private ByteBuffer drawRingBytes = BufferUtils
        .createByteBuffer(4096)
        .order(ByteOrder.LITTLE_ENDIAN);
    private ByteBuffer uploadScratch = BufferUtils
        .createByteBuffer(64 * 1024)
        .order(ByteOrder.LITTLE_ENDIAN);
    private final float[] shadowDepthSpanScratch = new float[1];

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
            heightfield.clear();
            heightfieldInvalidationCursor = -1L;
        }
        final long sessionToken = request.session() != null ? request.session().token() : 0L;
        if (sessionToken != lastSessionToken) {
            lastSessionToken = sessionToken;
            clearGpuMeshesOnRenderThread();
            heightfield.clear();
            heightfieldInvalidationCursor = -1L;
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
        final int lod = ObliqueRenderBackend.selectGpuObliqueLod(
            freeOrbit.camera().blocksPerPixel(),
            config != null ? config.mapQuality : null
        );
        final int terrainMinY = meshFeed.terrainMinY(MIN_TERRAIN_Y);
        final int terrainMaxY = meshFeed.terrainMaxY(MAX_TERRAIN_Y);

        final ObliqueColumnSource columnSource = meshFeed.columnSource();
        final boolean hybridHeightfield = columnSource != null && heightfieldProgram != 0;
        final boolean useNearMeshes = !hybridHeightfield || lod == 0;
        if (hybridHeightfield) {
            heightfieldInvalidationCursor = meshFeed.syncHeightfieldInvalidations(
                heightfieldInvalidationCursor, heightfield
            );
            final boolean fadingTo2d = request.compositeOpacity() < 0.999f;
            heightfield.update(
                columnSource,
                freeOrbit,
                terrainMinY,
                terrainMaxY,
                fadingTo2d ? 4 : ObliqueHeightfieldField.DEFAULT_TILES_PER_FRAME,
                fadingTo2d
            );
        }

        // Collect near-field LOD0 meshes (or all visible meshes for pure-mesh test feeds).
        final List<ObliqueMeshFeed.MeshEntry> drawableEntries = new ArrayList<>();
        final DimensionId dimension = request.session() != null && request.session().dimension() != null
            ? request.session().dimension()
            : DimensionId.OVERWORLD;
        final MapLayer.Type layerType = request.baseLayer() != null && request.baseLayer().type() != null
            ? request.baseLayer().type()
            : MapLayer.Type.SURFACE;
        if (useNearMeshes) {
            meshFeed.collectVisible(
                dimension, layerType, freeOrbit, lod, terrainMinY, terrainMaxY, sessionToken,
                hybridHeightfield ? NEAR_MESH_CHUNK_RADIUS : 0,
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
        } else {
            // Mid/far field is rendered entirely by GPU Heightfield DDA; pause LOD 1-4 CPU meshing.
            meshFeed.pauseAsyncBuilds();
        }
        final boolean drawHeightfield = hybridHeightfield && heightfield.hasValidData();
        final boolean shadowPassActive =
            shadowsEnabled && sun.shadowStrength() > 0.001f && !drawableEntries.isEmpty();
        final int visibleSlots = drawableEntries.size() + (drawHeightfield ? 1 : 0);
        final FrameStats stats = new FrameStats(
            activePreset,
            displaySlot,
            tickAccelLocked,
            lod,
            visibleSlots,
            shadowsEnabled ? visibleSlots : 0
        );

        // Match physical framebuffer dimensions 1:1 on fullscreen viewports so composite sampling
        // has zero fractional-HiDPI resampling shimmer.
        final net.minecraft.client.util.Window window = MinecraftClient.getInstance().getWindow();
        int pxW;
        int pxH;
        if (window != null
            && viewportWidth == window.getScaledWidth()
            && viewportHeight == window.getScaledHeight()
            && window.getFramebufferWidth() > 0
            && window.getFramebufferHeight() > 0) {
            pxW = window.getFramebufferWidth();
            pxH = window.getFramebufferHeight();
        } else {
            final double scaleFactor = window != null ? Math.max(1.0, window.getScaleFactor()) : 1.0;
            pxW = (int) Math.max(1L, Math.min(Integer.MAX_VALUE, Math.round(viewportWidth * scaleFactor)));
            pxH = (int) Math.max(1L, Math.min(Integer.MAX_VALUE, Math.round(viewportHeight * scaleFactor)));
        }
        final int maxDim = Math.max(pxW, pxH);
        if (maxDim > maxTextureSize) {
            final double clamp = maxTextureSize / (double) maxDim;
            pxW = Math.max(1, (int) Math.floor(pxW * clamp));
            pxH = Math.max(1, (int) Math.floor(pxH * clamp));
        }

        // Pack the frame UBO with a yaw- and pan-invariant quantized shadow sphere and a
        // world-unit-scaled shadow bias (prevents shadow swimming and Peter-Panning).
        final FreeOrbitCamera camera = freeOrbit.camera();
        final float[] viewProj = camera.viewProjectionMatrix();
        shadowDepthSpanScratch[0] = 512.0f;
        final float[] lightViewProj = ObliqueShadowMath.computeStableSceneShadowMatrix(
            camera, terrainMinY, terrainMaxY,
            sun.dirX(), sun.dirY(), sun.dirZ(), shadowSize, shadowDepthSpanScratch
        );
        final float shadowBias = ObliqueShadowMath.shadowBiasForDepthSpan(shadowDepthSpanScratch[0]);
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
            shadowBias,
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
            shadowBias,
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
        if (drawHeightfield) {
            final int readyRing = useNearMeshes ? meshFeed.lastNearReadyChunkRadius() : -1;
            final float nearCenterX = readyRing >= 0
                ? (meshFeed.lastNearFocusChunkX() + 0.5f) * 16.0f : (float) camera.centerX();
            final float nearCenterZ = readyRing >= 0
                ? (meshFeed.lastNearFocusChunkZ() + 0.5f) * 16.0f : (float) camera.centerZ();
            final float nearHalfExtent = readyRing >= 0 ? (readyRing + 0.5f) * 16.0f : 0.0f;
            heightfield.packUniforms(
                heightfieldUniformBytes,
                camera,
                useNearMeshes ? HYBRID_HEIGHTFIELD_DEPTH_BIAS : 0.0f,
                nearCenterX,
                nearCenterZ,
                nearHalfExtent
            );
        }

        final int frameIndex = nextFrameIndex();
        boolean touchedVanillaState = false;
        glState.capture();
        try {
            final boolean targetRecreated;
            if (target != null && targetW == pxW && targetH == pxH) {
                targetRecreated = false;
            } else {
                touchedVanillaState = true;
                recreateTargetInsideSnapshot(pxW, pxH);
                targetRecreated = true;
            }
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
            final int[] uploadsRemaining = { MAX_GPU_UPLOADS_PER_FRAME };
            for (final ObliqueMeshFeed.MeshEntry entry : drawableEntries) {
                final GpuMesh mesh = obtainGpuMesh(entry, frameIndex, uploadsRemaining);
                if (mesh != null) {
                    drawList.add(mesh);
                }
            }
            evictGpuMeshes(frameIndex);

            if (drawHeightfield && heightfield.needsGpuUpload()) {
                uploadHeightfieldTexturesRaw();
                heightfield.markGpuUploaded();
            }

            drawFrame(
                drawList, camera, lightViewProj, shadowPassActive, drawHeightfield,
                request.backgroundColorArgb()
            );
        } finally {
            if (touchedVanillaState) {
                restoreVanillaManagedState(glState);
            } else {
                glState.restore();
            }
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
            try {
                final MinecraftClient client = MinecraftClient.getInstance();
                if (client != null) {
                    client.execute(this::closeDeferredOnRenderThread);
                }
            } catch (final Throwable ignored) {
            }
        }
    }

    private void closeDeferredOnRenderThread() {
        if (!RenderSystem.isOnRenderThread()) {
            return;
        }
        try {
            closeOnRenderThread();
        } catch (final Throwable ignored) {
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
            drainGlErrors();
            createProgram();
            createHeightfieldResources();
            createUbos();
            createShadowResources();
            sceneFbo = GL30.glGenFramebuffers();
            if (sceneFbo == 0) {
                throw new IllegalStateException("glGenFramebuffers failed for scene target");
            }
            checkGlError("initOnRenderThread");
        } finally {
            snapshot.restore();
        }
    }

    private static void drainGlErrors() {
        for (int i = 0; i < 16 && GL11.glGetError() != GL11.GL_NO_ERROR; i++) {
            // Drain any pre-existing vanilla/mod GL error before attributing our own calls.
        }
    }

    private static void checkGlError(final String stage) {
        final int err = GL11.glGetError();
        if (err != GL11.GL_NO_ERROR) {
            throw new IllegalStateException(
                "GL33 oblique backend GL error at " + stage + ": 0x" + Integer.toHexString(err)
            );
        }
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

    private void createHeightfieldResources() {
        final int vertex = compileShader(
            GL20.GL_VERTEX_SHADER, ObliqueShaderSources.GL_HEIGHTFIELD_VERTEX, "heightfield vertex"
        );
        final int fragment;
        try {
            fragment = compileShader(
                GL20.GL_FRAGMENT_SHADER,
                ObliqueShaderSources.GL_HEIGHTFIELD_FRAGMENT,
                "heightfield fragment"
            );
        } catch (final RuntimeException | Error error) {
            GL20.glDeleteShader(vertex);
            throw error;
        }
        int linked = 0;
        try {
            linked = GL20.glCreateProgram();
            if (linked == 0) {
                throw new IllegalStateException("glCreateProgram failed for heightfield DDA");
            }
            GL20.glAttachShader(linked, vertex);
            GL20.glAttachShader(linked, fragment);
            GL20.glBindAttribLocation(linked, 0, "Position");
            GL30.glBindFragDataLocation(linked, 0, "fragColor");
            GL20.glLinkProgram(linked);
            final int[] status = new int[1];
            GL20.glGetProgramiv(linked, GL20.GL_LINK_STATUS, status);
            if (status[0] == 0) {
                throw new IllegalStateException(
                    "GL33 heightfield program link failed: " + GL20.glGetProgramInfoLog(linked, 8192)
                );
            }
            GL20.glDetachShader(linked, vertex);
            GL20.glDetachShader(linked, fragment);
            heightfieldProgram = linked;
            linked = 0;
        } finally {
            if (linked != 0) {
                GL20.glDeleteProgram(linked);
            }
            GL20.glDeleteShader(vertex);
            GL20.glDeleteShader(fragment);
        }

        final int frameBlock = GL31.glGetUniformBlockIndex(heightfieldProgram, "ObliqueFrame");
        if (frameBlock == GL31.GL_INVALID_INDEX) {
            throw new IllegalStateException("GL33 heightfield shader is missing ObliqueFrame");
        }
        GL31.glUniformBlockBinding(heightfieldProgram, frameBlock, 0);
        final int hfBlock = GL31.glGetUniformBlockIndex(heightfieldProgram, "ObliqueHeightfield");
        if (hfBlock == GL31.GL_INVALID_INDEX) {
            throw new IllegalStateException("GL33 heightfield shader is missing ObliqueHeightfield");
        }
        GL31.glUniformBlockBinding(heightfieldProgram, hfBlock, 1);
        hfHeightTexLoc = GL20.glGetUniformLocation(heightfieldProgram, "HeightTex");
        hfColorTexLoc = GL20.glGetUniformLocation(heightfieldProgram, "ColorTex");

        heightfieldUbo = GL15.glGenBuffers();
        if (heightfieldUbo == 0) {
            throw new IllegalStateException("glGenBuffers failed for heightfield UBO");
        }
        GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, heightfieldUbo);
        GL15.glBufferData(
            GL31.GL_UNIFORM_BUFFER, ObliqueHeightfieldField.UNIFORM_BYTES, GL15.GL_DYNAMIC_DRAW
        );

        heightfieldVao = GL30.glGenVertexArrays();
        if (heightfieldVao == 0) {
            throw new IllegalStateException("glGenVertexArrays failed for heightfield triangle");
        }
        GL30.glBindVertexArray(heightfieldVao);
        heightfieldVbo = GL15.glGenBuffers();
        if (heightfieldVbo == 0) {
            throw new IllegalStateException("glGenBuffers failed for heightfield triangle");
        }
        final ByteBuffer tri = BufferUtils.createByteBuffer(9 * Float.BYTES)
            .order(ByteOrder.LITTLE_ENDIAN);
        tri.putFloat(-1.0f).putFloat(-1.0f).putFloat(0.0f);
        tri.putFloat(3.0f).putFloat(-1.0f).putFloat(0.0f);
        tri.putFloat(-1.0f).putFloat(3.0f).putFloat(0.0f);
        tri.flip();
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, heightfieldVbo);
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, tri, GL15.GL_STATIC_DRAW);
        GL20.glVertexAttribPointer(0, 3, GL11.GL_FLOAT, false, 3 * Float.BYTES, 0L);
        GL20.glEnableVertexAttribArray(0);

        heightfieldHeightTex = createRgba8NearestTexture(
            ObliqueHeightfieldField.GRID_SIZE, ObliqueHeightfieldField.HEIGHT_ATLAS_HEIGHT
        );
        heightfieldColorTex = createRgba8NearestTexture(
            ObliqueHeightfieldField.GRID_SIZE, ObliqueHeightfieldField.GRID_SIZE
        );
    }

    private static int createRgba8NearestTexture(final int width, final int height) {
        final int texture = GL11.glGenTextures();
        if (texture == 0) {
            throw new IllegalStateException("glGenTextures failed for heightfield atlas");
        }
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
        GL11.glTexImage2D(
            GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, width, height, 0,
            GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null
        );
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        return texture;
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
        final int rawAlign = Math.max(
            ObliqueUniforms.DRAW_UBO_BYTES,
            GL11.glGetInteger(GL31.GL_UNIFORM_BUFFER_OFFSET_ALIGNMENT)
        );
        drawUboStride = ((ObliqueUniforms.DRAW_UBO_BYTES + rawAlign - 1) / rawAlign) * rawAlign;
        drawUboCapacityBytes = Math.max(4096, 256 * drawUboStride);
        drawRingBytes = BufferUtils
            .createByteBuffer(drawUboCapacityBytes)
            .order(ByteOrder.LITTLE_ENDIAN);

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
            GL31.GL_UNIFORM_BUFFER, drawUboCapacityBytes, GL15.GL_STREAM_DRAW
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

    private void recreateTargetInsideSnapshot(final int pxW, final int pxH) {
        detachSceneFboRaw();
        if (target != null) {
            target.delete();
            target = null;
        }
        targetW = 0;
        targetH = 0;
        targetColorId = 0;
        try {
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
        }
    }

    /**
     * Resynchronises vanilla's {@code GlStateManager} cache on MC {@code < 1.21.5} and then
     * restores the complete raw GL snapshot. Called whenever {@link SimpleFramebuffer} construction
     * or {@code delete()} ran inside the snapshot so neither raw GL nor vanilla's cache leaks
     * FBO 0, viewport, depth-test, or texture bindings.
     */
    private static void restoreVanillaManagedState(final GlStateSnapshot state) {
        //#if MC<12105
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, state.framebufferBinding());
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
        state.restore();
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
        checkGlError("attachSceneFbo");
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

    private void uploadHeightfieldTexturesRaw() {
        final int needed = ObliqueHeightfieldField.GRID_SIZE
            * ObliqueHeightfieldField.HEIGHT_ATLAS_HEIGHT * 4;
        if (heightfieldUploadScratch == null || heightfieldUploadScratch.capacity() < needed) {
            heightfieldUploadScratch = BufferUtils.createByteBuffer(needed)
                .order(ByteOrder.LITTLE_ENDIAN);
        }
        final int prevAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
        final int prevRowLen = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
        final int prevSkipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
        final int prevSkipPixels = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);
        try {
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);

            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, heightfieldHeightTex);
            heightfield.writeHeightRgbaBytes(heightfieldUploadScratch);
            GL11.glTexSubImage2D(
                GL11.GL_TEXTURE_2D, 0, 0, 0,
                ObliqueHeightfieldField.GRID_SIZE, ObliqueHeightfieldField.HEIGHT_ATLAS_HEIGHT,
                GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, heightfieldUploadScratch
            );

            GL13.glActiveTexture(GL13.GL_TEXTURE2);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, heightfieldColorTex);
            heightfield.writeColorRgbaBytes(heightfieldUploadScratch);
            GL11.glTexSubImage2D(
                GL11.GL_TEXTURE_2D, 0, 0, 0,
                ObliqueHeightfieldField.GRID_SIZE, ObliqueHeightfieldField.GRID_SIZE,
                GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, heightfieldUploadScratch
            );
        } finally {
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign);
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, prevRowLen);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, prevSkipRows);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, prevSkipPixels);
        }
    }

    private void drawFrame(
        final List<GpuMesh> drawList,
        final FreeOrbitCamera camera,
        final float[] lightViewProj,
        final boolean shadowPassActive,
        final boolean drawHeightfield,
        final int backgroundColorArgb
    ) {
        uploadDrawUniformRing(drawList);
        GL20.glUseProgram(program);
        if (shadowLoc >= 0) {
            GL20.glUniform1i(shadowLoc, 0);
        }

        if (shadowPassActive) {
            GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, shadowFrameUbo);
            GL15.glBufferSubData(GL31.GL_UNIFORM_BUFFER, 0L, shadowFrameBytes);
            GL30.glBindBufferBase(GL31.GL_UNIFORM_BUFFER, 0, shadowFrameUbo);
            drawShadowPass(drawList, lightViewProj);
        }
        GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, frameUbo);
        GL15.glBufferSubData(GL31.GL_UNIFORM_BUFFER, 0L, frameBytes);
        GL30.glBindBufferBase(GL31.GL_UNIFORM_BUFFER, 0, frameUbo);
        if (drawHeightfield) {
            heightfieldUniformBytes.position(0).limit(ObliqueHeightfieldField.UNIFORM_BYTES);
            GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, heightfieldUbo);
            GL15.glBufferSubData(GL31.GL_UNIFORM_BUFFER, 0L, heightfieldUniformBytes);
            heightfieldUniformBytes.clear();
        }
        drawScenePass(drawList, camera, shadowPassActive, drawHeightfield, backgroundColorArgb);
        GL30.glBindBufferBase(GL31.GL_UNIFORM_BUFFER, 1, 0);
    }

    /**
     * Uploads every visible chunk's 16-byte {@code ObliqueDraw} origin block into a single aligned
     * streaming UBO once per frame so per-chunk draws bind offsets via {@code glBindBufferRange}
     * with zero {@code glBufferSubData} synchronization stalls.
     */
    private void uploadDrawUniformRing(final List<GpuMesh> drawList) {
        final int count = drawList.size();
        if (count == 0) {
            return;
        }
        final int requiredBytes = count * drawUboStride;
        if (requiredBytes > drawUboCapacityBytes) {
            int nextCap = drawUboCapacityBytes;
            while (nextCap < requiredBytes) {
                nextCap <<= 1;
            }
            drawUboCapacityBytes = nextCap;
            drawRingBytes = BufferUtils
                .createByteBuffer(drawUboCapacityBytes)
                .order(ByteOrder.LITTLE_ENDIAN);
        }
        drawRingBytes.clear();
        for (int i = 0; i < count; i++) {
            final GpuMesh mesh = drawList.get(i);
            final int offset = i * drawUboStride;
            mesh.drawUboOffset = offset;
            drawRingBytes.putFloat(offset, mesh.originX);
            drawRingBytes.putFloat(offset + 4, mesh.originY);
            drawRingBytes.putFloat(offset + 8, mesh.originZ);
            drawRingBytes.putFloat(offset + 12, 0.0f);
        }
        drawRingBytes.position(0).limit(requiredBytes);
        GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, drawUbo);
        GL15.glBufferData(GL31.GL_UNIFORM_BUFFER, drawUboCapacityBytes, GL15.GL_STREAM_DRAW);
        GL15.glBufferSubData(GL31.GL_UNIFORM_BUFFER, 0L, drawRingBytes);
        drawRingBytes.clear();
    }

    private void drawShadowPass(final List<GpuMesh> drawList, final float[] lightViewProj) {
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
            if (!ObliqueRenderBackend.intersectsClipFrustum(
                lightViewProj,
                mesh.originX, mesh.minY, mesh.originZ,
                mesh.originX + 16.0, mesh.maxY, mesh.originZ + 16.0
            )) {
                continue;
            }
            GL30.glBindVertexArray(mesh.vao);
            bindDrawUboOffset(mesh);
            GL11.glDrawElements(GL11.GL_TRIANGLES, mesh.opaqueCount, GL11.GL_UNSIGNED_INT, 0L);
        }
        GL11.glDisable(GL11.GL_POLYGON_OFFSET_FILL);
    }

    private void drawScenePass(
        final List<GpuMesh> drawList,
        final FreeOrbitCamera camera,
        final boolean shadowPassActive,
        final boolean drawHeightfield,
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

        final List<GpuMesh> translucentMeshes = new ArrayList<>();
        final double fx = camera.forward().x();
        final double fz = camera.forward().z();
        for (final GpuMesh mesh : drawList) {
            if (mesh.translucentCount > 0) {
                mesh.forwardDepth = (mesh.originX + 8.0) * fx + (mesh.originZ + 8.0) * fz;
                translucentMeshes.add(mesh);
            }
            if (mesh.opaqueCount <= 0) {
                continue;
            }
            GL30.glBindVertexArray(mesh.vao);
            bindDrawUboOffset(mesh);
            GL11.glDrawElements(GL11.GL_TRIANGLES, mesh.opaqueCount, GL11.GL_UNSIGNED_INT, 0L);
        }

        if (drawHeightfield) {
            drawHeightfieldPassRaw();
            if (!translucentMeshes.isEmpty()) {
                GL20.glUseProgram(program);
                GL11.glEnable(GL11.GL_CULL_FACE);
                GL13.glActiveTexture(GL13.GL_TEXTURE0);
                GL11.glBindTexture(
                    GL11.GL_TEXTURE_2D, shadowPassActive ? shadowDepthTex : dummyDepthTex
                );
            }
        }

        if (!translucentMeshes.isEmpty()) {
            // Sort translucent water back-to-front along camera forward so alpha blending is
            // 100% deterministic and never flips order when centerChunkX/Z crosses a border.
            translucentMeshes.sort(Gl33ObliqueBackend::compareTranslucentBackToFront);
            GL11.glEnable(GL11.GL_BLEND);
            GL14.glBlendFuncSeparate(
                GL11.GL_SRC_ALPHA,
                GL11.GL_ONE_MINUS_SRC_ALPHA,
                GL11.GL_ONE,
                GL11.GL_ONE_MINUS_SRC_ALPHA
            );
            GL20.glBlendEquationSeparate(GL14.GL_FUNC_ADD, GL14.GL_FUNC_ADD);
            GL11.glDepthMask(false);
            for (int i = 0; i < translucentMeshes.size(); i++) {
                final GpuMesh mesh = translucentMeshes.get(i);
                GL30.glBindVertexArray(mesh.vao);
                bindDrawUboOffset(mesh);
                GL11.glDrawElements(
                    GL11.GL_TRIANGLES,
                    mesh.translucentCount,
                    GL11.GL_UNSIGNED_INT,
                    (long) mesh.translucentOffset * MeshVertexFormat.INDEX_BYTES
                );
            }
            GL11.glDepthMask(true);
        }
    }

    private void drawHeightfieldPassRaw() {
        GL20.glUseProgram(heightfieldProgram);
        if (hfHeightTexLoc >= 0) {
            GL20.glUniform1i(hfHeightTexLoc, 1);
        }
        if (hfColorTexLoc >= 0) {
            GL20.glUniform1i(hfColorTexLoc, 2);
        }
        GL30.glBindBufferBase(GL31.GL_UNIFORM_BUFFER, 0, frameUbo);
        GL30.glBindBufferBase(GL31.GL_UNIFORM_BUFFER, 1, heightfieldUbo);
        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, heightfieldHeightTex);
        GL13.glActiveTexture(GL13.GL_TEXTURE2);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, heightfieldColorTex);
        GL11.glDisable(GL11.GL_CULL_FACE);
        GL11.glDisable(GL11.GL_BLEND);
        GL11.glDepthMask(true);
        GL11.glDepthFunc(GL11.GL_LEQUAL);
        GL30.glBindVertexArray(heightfieldVao);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
    }

    private static int compareTranslucentBackToFront(final GpuMesh a, final GpuMesh b) {
        final int cmp = Double.compare(b.forwardDepth, a.forwardDepth);
        if (cmp != 0) {
            return cmp;
        }
        final int cx = Float.compare(a.originX, b.originX);
        return cx != 0 ? cx : Float.compare(a.originZ, b.originZ);
    }

    private void bindDrawUboOffset(final GpuMesh mesh) {
        GL30.glBindBufferRange(
            GL31.GL_UNIFORM_BUFFER,
            1,
            drawUbo,
            mesh.drawUboOffset,
            ObliqueUniforms.DRAW_UBO_BYTES
        );
    }

    private void composite(final ObliqueRenderRequest request) {
        if (target == null) {
            return;
        }
        final float opacity = request.compositeOpacity();
        //#if MC>=12111
        //$$ ObliqueComposite.draw(
        //$$     request.matrices(), target.getColorAttachmentView(),
        //$$     (float) request.viewportWidth(), (float) request.viewportHeight(), opacity
        //$$ );
        //#elseif MC>=12108
        //$$ target.setFilter(FilterMode.LINEAR);
        //$$ ObliqueComposite.draw(
        //$$     request.matrices(), target.getColorAttachmentView(),
        //$$     (float) request.viewportWidth(), (float) request.viewportHeight(), opacity
        //$$ );
        //#elseif MC>=12105
        //$$ target.setFilter(FilterMode.LINEAR);
        //$$ ObliqueComposite.draw(
        //$$     request.matrices(), target.getColorAttachment(),
        //$$     (float) request.viewportWidth(), (float) request.viewportHeight(), opacity
        //$$ );
        //#else
        target.setTexFilter(GL11.GL_LINEAR);
        ObliqueComposite.draw(
            request.matrices(), targetColorId,
            (float) request.viewportWidth(), (float) request.viewportHeight(), opacity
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

    private GpuMesh obtainGpuMesh(
        final ObliqueMeshFeed.MeshEntry entry,
        final int frameIndex,
        final int[] uploadsRemaining
    ) {
        final ChunkMeshKey key = entry.key();
        final ChunkMeshData data = entry.data();
        GpuMesh existing = meshes.get(key);
        if (existing != null
            && (existing.revision != entry.revision()
                || existing.vertexCount != data.vertexCount()
                || existing.indexCount != data.indexCount())) {
            if (uploadsRemaining[0] <= 0) {
                // Keep drawing the already-resident GPU mesh until next frame's upload budget
                // rather than deleting it and flashing blank for 1 frame!
                existing.lastFrame = frameIndex;
                return existing;
            }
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
        if (uploadsRemaining[0] <= 0) {
            return null;
        }
        uploadsRemaining[0]--;
        final GpuMesh created = uploadGpuMesh(entry, frameIndex);
        meshes.put(key, created);
        gpuMeshBytes += created.gpuBytes;
        return created;
    }

    private GpuMesh uploadGpuMesh(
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
                stageUploadBytes(data.vertexBuffer(), vertexCount * MeshVertexFormat.VERTEX_BYTES),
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
                stageUploadBytes(data.indexBuffer(), indexCount * MeshVertexFormat.INDEX_BYTES),
                GL15.GL_STATIC_DRAW
            );
            final long gpuBytes = (long) vertexCount * MeshVertexFormat.VERTEX_BYTES
                + (long) indexCount * MeshVertexFormat.INDEX_BYTES;
            return new GpuMesh(
                vao, vbo, ibo, entry.revision(),
                vertexCount, indexCount, opaqueCount, translucentOffset, translucentCount,
                entry.originX(), entry.originY(), entry.originZ(),
                data.minY(), data.maxY(),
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

    private ByteBuffer stageUploadBytes(final ByteBuffer source, final int length) {
        final int safeLen = Math.min(length, source.capacity());
        if (uploadScratch.capacity() < safeLen) {
            int nextCap = Math.max(64 * 1024, uploadScratch.capacity());
            while (nextCap < safeLen) {
                nextCap <<= 1;
            }
            uploadScratch = BufferUtils.createByteBuffer(nextCap).order(ByteOrder.LITTLE_ENDIAN);
        }
        final ByteBuffer src = source.duplicate();
        src.position(0);
        src.limit(safeLen);
        uploadScratch.clear();
        uploadScratch.put(src);
        uploadScratch.flip();
        return uploadScratch;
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
            if (heightfieldProgram != 0) {
                GL20.glDeleteProgram(heightfieldProgram);
                heightfieldProgram = 0;
            }
            if (heightfieldVao != 0) {
                GL30.glDeleteVertexArrays(heightfieldVao);
                heightfieldVao = 0;
            }
            if (heightfieldVbo != 0) {
                GL15.glDeleteBuffers(heightfieldVbo);
                heightfieldVbo = 0;
            }
            if (heightfieldHeightTex != 0) {
                GL11.glDeleteTextures(heightfieldHeightTex);
                heightfieldHeightTex = 0;
            }
            if (heightfieldColorTex != 0) {
                GL11.glDeleteTextures(heightfieldColorTex);
                heightfieldColorTex = 0;
            }
            if (heightfieldUbo != 0) {
                GL15.glDeleteBuffers(heightfieldUbo);
                heightfieldUbo = 0;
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
            hfHeightTexLoc = -1;
            hfColorTexLoc = -1;
            heightfield.clear();
            heightfieldInvalidationCursor = -1L;
            heightfieldUploadScratch = null;
            if (target != null) {
                try {
                    target.delete();
                } catch (final RuntimeException | Error ignored) {
                }
                target = null;
            }
        } finally {
            restoreVanillaManagedState(snapshot);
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
        final int vertexCount;
        final int indexCount;
        final int opaqueCount;
        final int translucentOffset;
        final int translucentCount;
        final int minY;
        final int maxY;
        final long gpuBytes;
        float originX;
        float originY;
        float originZ;
        int lastFrame;
        long drawUboOffset;
        double forwardDepth;

        GpuMesh(
            final int vao,
            final int vbo,
            final int ibo,
            final long revision,
            final int vertexCount,
            final int indexCount,
            final int opaqueCount,
            final int translucentOffset,
            final int translucentCount,
            final float originX,
            final float originY,
            final float originZ,
            final int minY,
            final int maxY,
            final long gpuBytes,
            final int lastFrame
        ) {
            this.vao = vao;
            this.vbo = vbo;
            this.ibo = ibo;
            this.revision = revision;
            this.vertexCount = vertexCount;
            this.indexCount = indexCount;
            this.opaqueCount = opaqueCount;
            this.translucentOffset = translucentOffset;
            this.translucentCount = translucentCount;
            this.originX = originX;
            this.originY = originY;
            this.originZ = originZ;
            this.minY = minY;
            this.maxY = maxY;
            this.gpuBytes = gpuBytes;
            this.lastFrame = lastFrame;
        }
    }
}
//#endif
