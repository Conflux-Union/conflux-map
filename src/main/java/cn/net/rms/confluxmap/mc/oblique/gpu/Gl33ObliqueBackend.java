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
import java.util.Arrays;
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
import org.lwjgl.opengl.GL21;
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
 * <p>Renders visible M2 chunk meshes and/or the GPU Heightfield DDA into an offscreen RGBA16F HDR
 * pipeline (with automatic RGBA8 fallback), then resolves via AgX filmic tonemapping into the
 * vanilla {@link SimpleFramebuffer} color texture:
 * <ol>
 *   <li>Pass 0: cached shadow depth pass using dedicated minimal opaque/cutout shadow shaders
 *       into a {@code 2048x2048} (or {@code 1024x1024}) depth texture when shadows are enabled;</li>
 *   <li>Pass 1: procedural Rayleigh/Mie atmospheric sky, raymarched 3D volumetric cumulus clouds,
 *       and pinpoint night starfield backdrop;</li>
 *   <li>Pass 2: Early-Z opaque terrain, cutout foliage, and/or GPU Heightfield DDA raymarching
 *       (writing exact {@code gl_FragDepth}) into the HDR scene framebuffer;</li>
 *   <li>Pass 3: conditional opaque color+depth blit and physical water pass (exact optical depth
 *       refraction, Voronoi caustics, Beer-Lambert absorption, 14-step SSR, GGX sparkles, shoreline
 *       foam);</li>
 *   <li>Pass 4: depth-space SSAO + shadow-map raymarched volumetric god-rays &amp; height-based
 *       valley mist + aerial perspective;</li>
 *   <li>Pass 5-6: 4-level Karis-averaged Dual-Kawase HDR Bloom and Troy Sobotka AgX filmic
 *       tonemapping + IGN dithering into the vanilla RGBA8 target.</li>
 * </ol>
 * Every raw GL call is bracketed by {@link GlStateSnapshot} capture/restore so vanilla
 * {@code GlStateManager}, Sodium, and Iris observe the exact state they had on entry. After the
 * raw passes the color texture is composited in the GUI stage through
 * {@link ObliqueComposite} / {@code TextureBinds}.
 */
public final class Gl33ObliqueBackend implements ObliqueRenderBackend {
    private static final int SHADOW_SIZE = 2048;
    private static final int FALLBACK_SHADOW_SIZE = 1024;
    private static final int MIN_TEXTURE_SIZE = 1024;
    private static final int MAX_DDA_TARGET_EDGE_PX = 1920;
    private static final long DEFAULT_GPU_MESH_BUDGET_BYTES = 192L * 1024L * 1024L;
    private static final int MAX_GPU_UPLOADS_PER_FRAME = 128;
    private static final int MIN_TERRAIN_Y = -64;
    private static final int MAX_TERRAIN_Y = 320;
    private static final float FOG_DENSITY = 0.38f;
    private static final float SHADOW_POLYGON_OFFSET_FACTOR = 1.1f;
    private static final float SHADOW_POLYGON_OFFSET_UNITS = 2.0f;
    private static final int BLOOM_LEVELS = 4;

    private int opaqueProgram;
    private int opaqueShadowLoc = -1;
    private int program;
    private int shadowLoc = -1;
    private int opaqueColorLoc = -1;
    private int opaqueDepthLoc = -1;
    private int shadowOpaqueProgram;
    private int shadowCutoutProgram;
    private int heightfieldProgram;
    private int hfHeightTexLoc = -1;
    private int hfColorTexLoc = -1;
    private int skyProgram;
    private int postAtmosProgram;
    private int postHdrTexLoc = -1;
    private int postDepthTexLoc = -1;
    private int postShadowTexLoc = -1;
    private int bloomDownProgram;
    private int bloomDownSrcLoc = -1;
    private int bloomDownParamsLoc = -1;
    private int bloomUpProgram;
    private int bloomUpSrcLoc = -1;
    private int bloomUpParamsLoc = -1;
    private int tonemapProgram;
    private int tonemapHdrLoc = -1;
    private int tonemapBloomLoc = -1;
    private int frameUbo;
    private int drawUbo;
    private int heightfieldUbo;
    private int postUbo;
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
    private int hdrFbo;
    private int hdrColorTex;
    private int hdrDepthTex;
    private int opaqueCopyFbo;
    private int opaqueCopyColorTex;
    private int opaqueCopyDepthTex;
    private int postHdrFbo;
    private int postHdrColorTex;
    private final int[] bloomFbos = new int[BLOOM_LEVELS];
    private final int[] bloomTexs = new int[BLOOM_LEVELS];
    private final int[] bloomWidths = new int[BLOOM_LEVELS];
    private final int[] bloomHeights = new int[BLOOM_LEVELS];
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
    private final long startNanos = System.nanoTime();
    private boolean asyncBuildsPaused;
    private boolean shadowMapValid;
    private long cachedShadowFingerprint;
    private final float[] cachedLightViewProj = new float[16];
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
    private final ByteBuffer heightfieldUniformBytes = BufferUtils
        .createByteBuffer(ObliqueHeightfieldField.UNIFORM_BYTES)
        .order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer postUniformBytes = BufferUtils
        .createByteBuffer(ObliqueShaderSources.POST_UBO_BYTES)
        .order(ByteOrder.LITTLE_ENDIAN);
    private ByteBuffer heightfieldUploadScratch;
    private ByteBuffer drawRingBytes = BufferUtils
        .createByteBuffer(4096)
        .order(ByteOrder.LITTLE_ENDIAN);
    private ByteBuffer uploadScratch = BufferUtils
        .createByteBuffer(64 * 1024)
        .order(ByteOrder.LITTLE_ENDIAN);
    private final float[] shadowDepthSpanScratch = new float[1];
    private final List<ObliqueMeshFeed.MeshEntry> drawableEntriesScratch = new ArrayList<>(256);
    private final List<GpuMesh> drawListScratch = new ArrayList<>(256);
    private final List<GpuMesh> cutoutMeshesScratch = new ArrayList<>(128);
    private final List<GpuMesh> translucentMeshesScratch = new ArrayList<>(128);

    private Gl33ObliqueBackend() {
    }

    /**
     * Probes OpenGL 3.2+, compiles the GLSL 150 shaders, and allocates the UBOs, shadow map, dummy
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
            && opaqueProgram != 0 && program != 0
            && shadowOpaqueProgram != 0 && shadowCutoutProgram != 0
            && heightfieldProgram != 0 && heightfieldUbo != 0
            && skyProgram != 0 && postAtmosProgram != 0
            && bloomDownProgram != 0 && bloomUpProgram != 0 && tonemapProgram != 0
            && heightfieldHeightTex != 0 && heightfieldColorTex != 0
            && frameUbo != 0 && drawUbo != 0 && postUbo != 0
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
            shadowMapValid = false;
        }
        final long sessionToken = request.session() != null ? request.session().token() : 0L;
        if (sessionToken != lastSessionToken) {
            lastSessionToken = sessionToken;
            clearGpuMeshesOnRenderThread();
            heightfield.clear();
            heightfieldInvalidationCursor = -1L;
            shadowMapValid = false;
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
        final long nowNanos = System.nanoTime();
        final long nowMs = nowNanos / 1_000_000L;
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
        final FreeOrbitCamera camera = freeOrbit.camera();
        final int lod = ObliqueRenderBackend.selectGpuObliqueLod(
            camera.blocksPerPixel(),
            config != null ? config.mapQuality : null
        );
        final int terrainMinY = meshFeed.terrainMinY(MIN_TERRAIN_Y);
        final int terrainMaxY = meshFeed.terrainMaxY(MAX_TERRAIN_Y);

        final ObliqueColumnSource columnSource = meshFeed.columnSource();
        final boolean useHeightfieldDda = columnSource != null && heightfieldProgram != 0 && lod > 0;
        final boolean useNearMeshes = !useHeightfieldDda;
        if (useHeightfieldDda) {
            heightfieldInvalidationCursor = meshFeed.syncHeightfieldInvalidations(
                heightfieldInvalidationCursor, heightfield
            );
            final boolean fadingTo2d = request.compositeOpacity() < 0.999f;
            final int tileBudget = fadingTo2d
                ? 4
                : (!heightfield.hasValidData() ? 256 : ObliqueHeightfieldField.DEFAULT_TILES_PER_FRAME);
            heightfield.update(
                columnSource,
                freeOrbit,
                terrainMinY,
                terrainMaxY,
                tileBudget,
                fadingTo2d
            );
        }

        // Near zoom (lod == 0): full-screen LOD0 ChunkShell meshes;
        // Mid/far zoom (lod > 0): full-screen GPU Heightfield DDA (edge-trigger pauseAsyncBuilds).
        drawableEntriesScratch.clear();
        final DimensionId dimension = request.session() != null && request.session().dimension() != null
            ? request.session().dimension()
            : DimensionId.OVERWORLD;
        final MapLayer.Type layerType = request.baseLayer() != null && request.baseLayer().type() != null
            ? request.baseLayer().type()
            : MapLayer.Type.SURFACE;
        if (useNearMeshes) {
            asyncBuildsPaused = false;
            meshFeed.collectVisible(
                dimension, layerType, freeOrbit, lod, terrainMinY, terrainMaxY, sessionToken,
                0,
                entry -> {
                    if (entry == null || entry.key() == null || entry.data() == null) {
                        return;
                    }
                    final ChunkMeshData data = entry.data();
                    if (data.vertexCount() == 0
                        || data.opaqueIndexCount() + data.translucentIndexCount() == 0) {
                        return;
                    }
                    drawableEntriesScratch.add(entry);
                }
            );
        } else if (!asyncBuildsPaused) {
            meshFeed.pauseAsyncBuilds();
            asyncBuildsPaused = true;
        }
        final boolean drawHeightfield = useHeightfieldDda && heightfield.hasValidData();
        final boolean shadowPassActive =
            shadowsEnabled && sun.shadowStrength() > 0.001f && !drawableEntriesScratch.isEmpty();
        final int visibleSlots = drawableEntriesScratch.size() + (drawHeightfield ? 1 : 0);
        final FrameStats stats = new FrameStats(
            activePreset,
            displaySlot,
            tickAccelLocked,
            lod,
            visibleSlots,
            shadowsEnabled ? visibleSlots : 0
        );

        // Match physical framebuffer dimensions 1:1 in LOD0 mesh mode for razor-sharp voxel edges;
        // in pure DDA mode cap the long edge at 1920px on 4K/HiDPI displays to slash fragment load.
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
        final int effectiveCap = drawHeightfield && drawableEntriesScratch.isEmpty()
            ? Math.min(maxTextureSize, MAX_DDA_TARGET_EDGE_PX)
            : maxTextureSize;
        final int maxDim = Math.max(pxW, pxH);
        if (maxDim > effectiveCap) {
            final double clamp = effectiveCap / (double) maxDim;
            pxW = Math.max(1, (int) Math.floor(pxW * clamp));
            pxH = Math.max(1, (int) Math.floor(pxH * clamp));
        }

        // Pack the frame UBO with a yaw- and pan-invariant quantized shadow sphere and a
        // world-unit-scaled shadow bias (prevents shadow swimming and Peter-Panning).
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
        final float timeSeconds = (float) (((nowNanos - startNanos) * 1e-9) % 3600.0);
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
            shadowsEnabled,
            timeSeconds,
            63.0f,
            (float) camera.blocksPerPixel()
        );
        if (drawHeightfield) {
            heightfield.packUniforms(
                heightfieldUniformBytes,
                camera,
                0.0f,
                (float) camera.centerX(),
                (float) camera.centerZ(),
                0.0f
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

            drawListScratch.clear();
            final int[] uploadsRemaining = { MAX_GPU_UPLOADS_PER_FRAME };
            for (int i = 0; i < drawableEntriesScratch.size(); i++) {
                final GpuMesh mesh = obtainGpuMesh(drawableEntriesScratch.get(i), frameIndex, uploadsRemaining);
                if (mesh != null) {
                    drawListScratch.add(mesh);
                }
            }
            evictGpuMeshes(frameIndex);

            if (drawHeightfield && heightfield.needsGpuUpload()) {
                uploadHeightfieldTexturesRaw();
                heightfield.markGpuUploaded();
            }

            drawFrame(
                drawListScratch, camera, sun, lightViewProj, shadowPassActive, drawHeightfield,
                request.backgroundColorArgb()
            );
        } finally {
            drawableEntriesScratch.clear();
            drawListScratch.clear();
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
        opaqueProgram = linkTerrainProgram(
            ObliqueShaderSources.GL_VERTEX,
            ObliqueShaderSources.GL_FRAGMENT_OPAQUE,
            "opaque",
            true
        );
        opaqueShadowLoc = GL20.glGetUniformLocation(opaqueProgram, "ShadowMap");
        program = linkTerrainProgram(
            ObliqueShaderSources.GL_VERTEX,
            ObliqueShaderSources.GL_FRAGMENT,
            "cutout/translucent",
            true
        );
        shadowLoc = GL20.glGetUniformLocation(program, "ShadowMap");
        opaqueColorLoc = GL20.glGetUniformLocation(program, "OpaqueColorTex");
        opaqueDepthLoc = GL20.glGetUniformLocation(program, "OpaqueDepthTex");
        shadowOpaqueProgram = linkTerrainProgram(
            ObliqueShaderSources.GL_SHADOW_OPAQUE_VERTEX,
            ObliqueShaderSources.GL_SHADOW_OPAQUE_FRAGMENT,
            "shadow opaque",
            false
        );
        shadowCutoutProgram = linkTerrainProgram(
            ObliqueShaderSources.GL_SHADOW_CUTOUT_VERTEX,
            ObliqueShaderSources.GL_SHADOW_CUTOUT_FRAGMENT,
            "shadow cutout",
            false
        );
        skyProgram = linkFullscreenProgram(
            ObliqueShaderSources.GL_POST_VERTEX,
            ObliqueShaderSources.GL_SKY_FRAGMENT,
            "sky/clouds",
            "ObliqueFrame",
            "ObliquePost"
        );
        postAtmosProgram = linkFullscreenProgram(
            ObliqueShaderSources.GL_POST_VERTEX,
            ObliqueShaderSources.GL_POST_ATMOS_FRAGMENT,
            "post atmos",
            "ObliqueFrame",
            "ObliquePost"
        );
        postHdrTexLoc = GL20.glGetUniformLocation(postAtmosProgram, "HdrColorTex");
        postDepthTexLoc = GL20.glGetUniformLocation(postAtmosProgram, "SceneDepthTex");
        postShadowTexLoc = GL20.glGetUniformLocation(postAtmosProgram, "ShadowMap");
        bloomDownProgram = linkFullscreenProgram(
            ObliqueShaderSources.GL_POST_VERTEX,
            ObliqueShaderSources.GL_BLOOM_DOWN_FRAGMENT,
            "bloom down",
            null,
            null
        );
        bloomDownSrcLoc = GL20.glGetUniformLocation(bloomDownProgram, "SrcTex");
        bloomDownParamsLoc = GL20.glGetUniformLocation(bloomDownProgram, "uBloomParams");
        bloomUpProgram = linkFullscreenProgram(
            ObliqueShaderSources.GL_POST_VERTEX,
            ObliqueShaderSources.GL_BLOOM_UP_FRAGMENT,
            "bloom up",
            null,
            null
        );
        bloomUpSrcLoc = GL20.glGetUniformLocation(bloomUpProgram, "SrcTex");
        bloomUpParamsLoc = GL20.glGetUniformLocation(bloomUpProgram, "uBloomParams");
        tonemapProgram = linkFullscreenProgram(
            ObliqueShaderSources.GL_POST_VERTEX,
            ObliqueShaderSources.GL_TONEMAP_FRAGMENT,
            "tonemap",
            "ObliqueFrame",
            null
        );
        tonemapHdrLoc = GL20.glGetUniformLocation(tonemapProgram, "HdrColorTex");
        tonemapBloomLoc = GL20.glGetUniformLocation(tonemapProgram, "BloomTex");
    }

    private static int linkFullscreenProgram(
        final String vertexSource,
        final String fragmentSource,
        final String label,
        final String block0,
        final String block1
    ) {
        final int vertex = compileShader(GL20.GL_VERTEX_SHADER, vertexSource, label + " vertex");
        final int fragment;
        try {
            fragment = compileShader(GL20.GL_FRAGMENT_SHADER, fragmentSource, label + " fragment");
        } catch (final RuntimeException | Error error) {
            GL20.glDeleteShader(vertex);
            throw error;
        }
        int linked = 0;
        try {
            linked = GL20.glCreateProgram();
            if (linked == 0) {
                throw new IllegalStateException("glCreateProgram failed for " + label);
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
                    "GL33 " + label + " program link failed: " + GL20.glGetProgramInfoLog(linked, 8192)
                );
            }
            GL20.glDetachShader(linked, vertex);
            GL20.glDetachShader(linked, fragment);
            if (block0 != null) {
                final int idx0 = GL31.glGetUniformBlockIndex(linked, block0);
                if (idx0 == GL31.GL_INVALID_INDEX) {
                    throw new IllegalStateException("GL33 " + label + " shader missing " + block0);
                }
                GL31.glUniformBlockBinding(linked, idx0, 0);
            }
            if (block1 != null) {
                final int idx1 = GL31.glGetUniformBlockIndex(linked, block1);
                if (idx1 == GL31.GL_INVALID_INDEX) {
                    throw new IllegalStateException("GL33 " + label + " shader missing " + block1);
                }
                GL31.glUniformBlockBinding(linked, idx1, 1);
            }
            final int result = linked;
            linked = 0;
            return result;
        } finally {
            if (linked != 0) {
                GL20.glDeleteProgram(linked);
            }
            GL20.glDeleteShader(vertex);
            GL20.glDeleteShader(fragment);
        }
    }

    private static int linkTerrainProgram(
        final String vertexSource,
        final String fragmentSource,
        final String label,
        final boolean bindFragData
    ) {
        final int vertex = compileShader(GL20.GL_VERTEX_SHADER, vertexSource, label + " vertex");
        final int fragment;
        try {
            fragment = compileShader(GL20.GL_FRAGMENT_SHADER, fragmentSource, label + " fragment");
        } catch (final RuntimeException | Error error) {
            GL20.glDeleteShader(vertex);
            throw error;
        }
        int linked = 0;
        try {
            linked = GL20.glCreateProgram();
            if (linked == 0) {
                throw new IllegalStateException("glCreateProgram failed for " + label);
            }
            GL20.glAttachShader(linked, vertex);
            GL20.glAttachShader(linked, fragment);
            // Bind attribute and fragment-output locations explicitly so GLSL 150 core works on
            // strict OpenGL 3.2 Core contexts (Intel Windows, macOS, Mesa) without GL 3.3 layout().
            GL20.glBindAttribLocation(linked, 0, "Position");
            GL20.glBindAttribLocation(linked, 1, "Packed");
            GL20.glBindAttribLocation(linked, 2, "Color");
            if (bindFragData) {
                GL30.glBindFragDataLocation(linked, 0, "fragColor");
            }
            GL20.glLinkProgram(linked);
            final int[] status = new int[1];
            GL20.glGetProgramiv(linked, GL20.GL_LINK_STATUS, status);
            if (status[0] == 0) {
                throw new IllegalStateException(
                    "GL33 " + label + " program link failed: " + GL20.glGetProgramInfoLog(linked, 8192)
                );
            }
            GL20.glDetachShader(linked, vertex);
            GL20.glDetachShader(linked, fragment);
            final int frameBlock = GL31.glGetUniformBlockIndex(linked, "ObliqueFrame");
            if (frameBlock == GL31.GL_INVALID_INDEX) {
                throw new IllegalStateException("GL33 " + label + " shader missing ObliqueFrame");
            }
            GL31.glUniformBlockBinding(linked, frameBlock, 0);
            final int drawBlock = GL31.glGetUniformBlockIndex(linked, "ObliqueDraw");
            if (drawBlock == GL31.GL_INVALID_INDEX) {
                throw new IllegalStateException("GL33 " + label + " shader missing ObliqueDraw");
            }
            GL31.glUniformBlockBinding(linked, drawBlock, 1);
            final int result = linked;
            linked = 0;
            return result;
        } finally {
            if (linked != 0) {
                GL20.glDeleteProgram(linked);
            }
            GL20.glDeleteShader(vertex);
            GL20.glDeleteShader(fragment);
        }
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
        drawUbo = GL15.glGenBuffers();
        if (drawUbo == 0) {
            throw new IllegalStateException("glGenBuffers failed for draw UBO");
        }
        GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, drawUbo);
        GL15.glBufferData(
            GL31.GL_UNIFORM_BUFFER, drawUboCapacityBytes, GL15.GL_STREAM_DRAW
        );
        postUbo = GL15.glGenBuffers();
        if (postUbo == 0) {
            throw new IllegalStateException("glGenBuffers failed for post UBO");
        }
        GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, postUbo);
        GL15.glBufferData(
            GL31.GL_UNIFORM_BUFFER, ObliqueShaderSources.POST_UBO_BYTES, GL15.GL_DYNAMIC_DRAW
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

    private static int createColorTexture(final int width, final int height, final boolean hdr) {
        final int texture = GL11.glGenTextures();
        if (texture == 0) {
            throw new IllegalStateException("glGenTextures failed for offscreen color target");
        }
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
        GL11.glTexImage2D(
            GL11.GL_TEXTURE_2D, 0,
            hdr ? GL30.GL_RGBA16F : GL11.GL_RGBA8,
            width, height, 0,
            GL11.GL_RGBA,
            hdr ? GL30.GL_HALF_FLOAT : GL11.GL_UNSIGNED_BYTE,
            (ByteBuffer) null
        );
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        return texture;
    }

    private static int createFboForColor(final int colorTex, final int depthTex, final String label) {
        final int fbo = GL30.glGenFramebuffers();
        if (fbo == 0) {
            throw new IllegalStateException("glGenFramebuffers failed for " + label);
        }
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
        GL30.glFramebufferTexture2D(
            GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, colorTex, 0
        );
        if (depthTex != 0) {
            GL30.glFramebufferTexture2D(
                GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, depthTex, 0
            );
        }
        GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);
        GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
        final int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
        if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
            GL30.glDeleteFramebuffers(fbo);
            throw new IllegalStateException(
                "GL33 " + label + " framebuffer incomplete: 0x" + Integer.toHexString(status)
            );
        }
        return fbo;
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
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, sceneFbo);
        GL30.glFramebufferTexture2D(
            GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
            GL11.GL_TEXTURE_2D, targetColorId, 0
        );
        GL30.glFramebufferRenderbuffer(
            GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT,
            GL30.GL_RENDERBUFFER, 0
        );
        GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);
        GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
        final int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
        if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
            throw new IllegalStateException(
                "GL33 scene framebuffer incomplete: 0x" + Integer.toHexString(status)
            );
        }

        // Allocate HDR RGBA16F (with automatic RGBA8 fallback) scene, opaque-copy, post, and bloom targets.
        boolean useHdr = true;
        hdrDepthTex = createDepthTexture(pxW, pxH);
        hdrColorTex = createColorTexture(pxW, pxH, true);
        try {
            hdrFbo = createFboForColor(hdrColorTex, hdrDepthTex, "hdr scene");
        } catch (final RuntimeException fallback) {
            GL11.glDeleteTextures(hdrColorTex);
            hdrColorTex = createColorTexture(pxW, pxH, false);
            useHdr = false;
            hdrFbo = createFboForColor(hdrColorTex, hdrDepthTex, "ldr scene");
        }

        opaqueCopyColorTex = createColorTexture(pxW, pxH, useHdr);
        opaqueCopyDepthTex = createDepthTexture(pxW, pxH);
        opaqueCopyFbo = createFboForColor(opaqueCopyColorTex, opaqueCopyDepthTex, "opaque copy");

        postHdrColorTex = createColorTexture(pxW, pxH, useHdr);
        postHdrFbo = createFboForColor(postHdrColorTex, 0, "post atmos");

        int bw = Math.max(2, pxW / 2);
        int bh = Math.max(2, pxH / 2);
        for (int i = 0; i < BLOOM_LEVELS; i++) {
            bloomWidths[i] = bw;
            bloomHeights[i] = bh;
            bloomTexs[i] = createColorTexture(bw, bh, useHdr);
            bloomFbos[i] = createFboForColor(bloomTexs[i], 0, "bloom " + i);
            bw = Math.max(2, bw / 2);
            bh = Math.max(2, bh / 2);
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
        deletePostTargetsRaw();
    }

    private void deletePostTargetsRaw() {
        if (hdrFbo != 0) {
            GL30.glDeleteFramebuffers(hdrFbo);
            hdrFbo = 0;
        }
        if (hdrColorTex != 0) {
            GL11.glDeleteTextures(hdrColorTex);
            hdrColorTex = 0;
        }
        if (hdrDepthTex != 0) {
            GL11.glDeleteTextures(hdrDepthTex);
            hdrDepthTex = 0;
        }
        if (opaqueCopyFbo != 0) {
            GL30.glDeleteFramebuffers(opaqueCopyFbo);
            opaqueCopyFbo = 0;
        }
        if (opaqueCopyColorTex != 0) {
            GL11.glDeleteTextures(opaqueCopyColorTex);
            opaqueCopyColorTex = 0;
        }
        if (opaqueCopyDepthTex != 0) {
            GL11.glDeleteTextures(opaqueCopyDepthTex);
            opaqueCopyDepthTex = 0;
        }
        if (postHdrFbo != 0) {
            GL30.glDeleteFramebuffers(postHdrFbo);
            postHdrFbo = 0;
        }
        if (postHdrColorTex != 0) {
            GL11.glDeleteTextures(postHdrColorTex);
            postHdrColorTex = 0;
        }
        for (int i = 0; i < BLOOM_LEVELS; i++) {
            if (bloomFbos[i] != 0) {
                GL30.glDeleteFramebuffers(bloomFbos[i]);
                bloomFbos[i] = 0;
            }
            if (bloomTexs[i] != 0) {
                GL11.glDeleteTextures(bloomTexs[i]);
                bloomTexs[i] = 0;
            }
            bloomWidths[i] = 0;
            bloomHeights[i] = 0;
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
        final int prevPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        final int prevAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
        final int prevRowLen = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
        final int prevSkipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
        final int prevSkipPixels = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);
        try {
            if (prevPbo != 0) {
                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
            }
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);

            final int[] heightArgb = heightfield.heightAtlasArgb();
            final int[] colorArgb = heightfield.colorAtlasArgb();
            final boolean fullUpload = heightfield.requiresFullGpuUpload();

            if (fullUpload) {
                GL13.glActiveTexture(GL13.GL_TEXTURE1);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, heightfieldHeightTex);
                ObliqueHeightfieldField.writeAtlasSubrectBgraInts(
                    heightArgb, 0, 0,
                    ObliqueHeightfieldField.GRID_SIZE, ObliqueHeightfieldField.HEIGHT_ATLAS_HEIGHT,
                    heightfieldUploadScratch
                );
                GL11.glTexSubImage2D(
                    GL11.GL_TEXTURE_2D, 0, 0, 0,
                    ObliqueHeightfieldField.GRID_SIZE, ObliqueHeightfieldField.HEIGHT_ATLAS_HEIGHT,
                    GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, heightfieldUploadScratch
                );

                GL13.glActiveTexture(GL13.GL_TEXTURE2);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, heightfieldColorTex);
                ObliqueHeightfieldField.writeAtlasSubrectBgraInts(
                    colorArgb, 0, 0,
                    ObliqueHeightfieldField.GRID_SIZE, ObliqueHeightfieldField.GRID_SIZE,
                    heightfieldUploadScratch
                );
                GL11.glTexSubImage2D(
                    GL11.GL_TEXTURE_2D, 0, 0, 0,
                    ObliqueHeightfieldField.GRID_SIZE, ObliqueHeightfieldField.GRID_SIZE,
                    GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, heightfieldUploadScratch
                );
            } else {
                final int tx0 = heightfield.dirtyMinTileX();
                final int tz0 = heightfield.dirtyMinTileZ();
                final int tx1 = heightfield.dirtyMaxTileX();
                final int tz1 = heightfield.dirtyMaxTileZ();
                if (tx0 <= tx1 && tz0 <= tz1) {
                    final int x = tx0 * ObliqueHeightfieldField.TILE_SIZE;
                    final int y = tz0 * ObliqueHeightfieldField.TILE_SIZE;
                    final int w = (tx1 - tx0 + 1) * ObliqueHeightfieldField.TILE_SIZE;
                    final int h = (tz1 - tz0 + 1) * ObliqueHeightfieldField.TILE_SIZE;

                    GL13.glActiveTexture(GL13.GL_TEXTURE1);
                    GL11.glBindTexture(GL11.GL_TEXTURE_2D, heightfieldHeightTex);
                    ObliqueHeightfieldField.writeAtlasSubrectBgraInts(
                        heightArgb, x, y, w, h, heightfieldUploadScratch
                    );
                    GL11.glTexSubImage2D(
                        GL11.GL_TEXTURE_2D, 0, x, y, w, h,
                        GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, heightfieldUploadScratch
                    );
                    // Upload updated pyramid strip (512 x 256 at y=512).
                    final int pyrH = ObliqueHeightfieldField.HEIGHT_ATLAS_HEIGHT
                        - ObliqueHeightfieldField.GRID_SIZE;
                    ObliqueHeightfieldField.writeAtlasSubrectBgraInts(
                        heightArgb, 0, ObliqueHeightfieldField.GRID_SIZE,
                        ObliqueHeightfieldField.GRID_SIZE, pyrH, heightfieldUploadScratch
                    );
                    GL11.glTexSubImage2D(
                        GL11.GL_TEXTURE_2D, 0, 0, ObliqueHeightfieldField.GRID_SIZE,
                        ObliqueHeightfieldField.GRID_SIZE, pyrH,
                        GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, heightfieldUploadScratch
                    );

                    GL13.glActiveTexture(GL13.GL_TEXTURE2);
                    GL11.glBindTexture(GL11.GL_TEXTURE_2D, heightfieldColorTex);
                    ObliqueHeightfieldField.writeAtlasSubrectBgraInts(
                        colorArgb, x, y, w, h, heightfieldUploadScratch
                    );
                    GL11.glTexSubImage2D(
                        GL11.GL_TEXTURE_2D, 0, x, y, w, h,
                        GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, heightfieldUploadScratch
                    );
                }
            }
        } finally {
            if (prevPbo != 0) {
                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevPbo);
            }
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign);
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, prevRowLen);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, prevSkipRows);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, prevSkipPixels);
        }
    }

    private void drawFrame(
        final List<GpuMesh> drawList,
        final FreeOrbitCamera camera,
        final ContinuousSun.State sun,
        final float[] lightViewProj,
        final boolean shadowPassActive,
        final boolean drawHeightfield,
        final int backgroundColorArgb
    ) {
        uploadDrawUniformRing(drawList);
        // Upload ObliqueFrame once per frame; sky, shadow, terrain, DDA, and post all share binding 0.
        GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, frameUbo);
        GL15.glBufferSubData(GL31.GL_UNIFORM_BUFFER, 0L, frameBytes);
        GL30.glBindBufferBase(GL31.GL_UNIFORM_BUFFER, 0, frameUbo);

        if (shadowPassActive) {
            final long shadowFingerprint = computeShadowFingerprint(drawList, lightViewProj);
            if (!shadowMapValid
                || shadowFingerprint != cachedShadowFingerprint
                || !Arrays.equals(cachedLightViewProj, lightViewProj)) {
                drawShadowPass(drawList, lightViewProj);
                System.arraycopy(lightViewProj, 0, cachedLightViewProj, 0, 16);
                cachedShadowFingerprint = shadowFingerprint;
                shadowMapValid = true;
            }
        } else {
            shadowMapValid = false;
        }
        if (drawHeightfield) {
            heightfieldUniformBytes.position(0).limit(ObliqueHeightfieldField.UNIFORM_BYTES);
            GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, heightfieldUbo);
            GL15.glBufferSubData(GL31.GL_UNIFORM_BUFFER, 0L, heightfieldUniformBytes);
            heightfieldUniformBytes.clear();
        }
        uploadPostUniforms(camera, shadowPassActive, backgroundColorArgb);
        drawScenePass(drawList, camera, shadowPassActive, drawHeightfield);
        drawPostPipelineRaw(shadowPassActive);
        GL30.glBindBufferBase(GL31.GL_UNIFORM_BUFFER, 1, 0);
    }

    private void uploadPostUniforms(
        final FreeOrbitCamera camera,
        final boolean shadowPassActive,
        final int backgroundColorArgb
    ) {
        final float[] invViewProj = camera.inverseViewProjectionMatrix();
        final float baseR = ((backgroundColorArgb >> 16) & 0xFF) / 255.0f;
        final float baseG = ((backgroundColorArgb >> 8) & 0xFF) / 255.0f;
        final float baseB = (backgroundColorArgb & 0xFF) / 255.0f;
        postUniformBytes.clear();
        for (int i = 0; i < 16; i++) {
            postUniformBytes.putFloat(invViewProj[i]);
        }
        postUniformBytes.putFloat(1.0f / Math.max(1, targetW));
        postUniformBytes.putFloat(1.0f / Math.max(1, targetH));
        postUniformBytes.putFloat((float) camera.pitchDeg());
        postUniformBytes.putFloat(shadowPassActive ? 1.0f : 0.0f);
        postUniformBytes.putFloat(baseR);
        postUniformBytes.putFloat(baseG);
        postUniformBytes.putFloat(baseB);
        postUniformBytes.putFloat(1.0f);
        postUniformBytes.flip();
        GL15.glBindBuffer(GL31.GL_UNIFORM_BUFFER, postUbo);
        GL15.glBufferSubData(GL31.GL_UNIFORM_BUFFER, 0L, postUniformBytes);
        postUniformBytes.clear();
    }

    private long computeShadowFingerprint(final List<GpuMesh> drawList, final float[] lightViewProj) {
        long h = 0x9E3779B97F4A7C15L ^ shadowSize;
        for (int i = 0; i < drawList.size(); i++) {
            final GpuMesh mesh = drawList.get(i);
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
            long entryHash = mesh.revision * 0xBF58476D1CE4E5B9L;
            entryHash ^= ((long) mesh.vao << 32) ^ (mesh.opaqueCount & 0xFFFFFFFFL);
            entryHash ^= Float.floatToRawIntBits(mesh.originX) * 0x94D049BB133111EBL;
            entryHash ^= Float.floatToRawIntBits(mesh.originZ) * 0x517CC1B727220A95L;
            // Order-independent XOR/add mix so front-to-back sorting doesn't invalidate the cache.
            h += entryHash ^ (entryHash >>> 31);
        }
        return h;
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
        GL11.glEnable(GL11.GL_POLYGON_OFFSET_FILL);
        GL11.glPolygonOffset(SHADOW_POLYGON_OFFSET_FACTOR, SHADOW_POLYGON_OFFSET_UNITS);
        GL11.glClearDepth(1.0);
        GL11.glClear(GL11.GL_DEPTH_BUFFER_BIT);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        // Avoid sampling the shadow depth texture while writing to it.
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, dummyDepthTex);

        // Pass 1: pure solid opaque shadow casters (minimal depth-only shader + front-face culling).
        cutoutMeshesScratch.clear();
        GL20.glUseProgram(shadowOpaqueProgram);
        GL11.glEnable(GL11.GL_CULL_FACE);
        GL11.glCullFace(GL11.GL_FRONT);
        GL11.glFrontFace(GL11.GL_CCW);
        for (int i = 0; i < drawList.size(); i++) {
            final GpuMesh mesh = drawList.get(i);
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
            if (mesh.cutoutCount > 0) {
                cutoutMeshesScratch.add(mesh);
            }
            if (mesh.solidOpaqueCount <= 0) {
                continue;
            }
            GL30.glBindVertexArray(mesh.vao);
            bindDrawUboOffset(mesh);
            GL11.glDrawElements(GL11.GL_TRIANGLES, mesh.solidOpaqueCount, mesh.indexGlType, 0L);
        }

        // Pass 2: cutout foliage shadow casters (double-sided, alpha-tested silhouette only).
        if (!cutoutMeshesScratch.isEmpty()) {
            GL20.glUseProgram(shadowCutoutProgram);
            GL11.glDisable(GL11.GL_CULL_FACE);
            for (int i = 0; i < cutoutMeshesScratch.size(); i++) {
                final GpuMesh mesh = cutoutMeshesScratch.get(i);
                GL30.glBindVertexArray(mesh.vao);
                bindDrawUboOffset(mesh);
                GL11.glDrawElements(
                    GL11.GL_TRIANGLES,
                    mesh.cutoutCount,
                    mesh.indexGlType,
                    (long) mesh.solidOpaqueCount * mesh.indexBytesPerElement
                );
            }
            cutoutMeshesScratch.clear();
        }
        GL11.glCullFace(GL11.GL_BACK);
        GL11.glDisable(GL11.GL_POLYGON_OFFSET_FILL);
    }

    private void drawScenePass(
        final List<GpuMesh> drawList,
        final FreeOrbitCamera camera,
        final boolean shadowPassActive,
        final boolean drawHeightfield
    ) {
        // Pass 1: Clear HDR depth and render procedural Rayleigh/Mie sky + volumetric cumulus clouds.
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, hdrFbo);
        GL11.glViewport(0, 0, targetW, targetH);
        GL11.glDisable(GL11.GL_SCISSOR_TEST);
        GL11.glDisable(GL11.GL_POLYGON_OFFSET_FILL);
        GL11.glColorMask(true, true, true, true);
        GL11.glDepthMask(true);
        GL11.glClearDepth(1.0);
        GL11.glClear(GL11.GL_DEPTH_BUFFER_BIT);
        GL11.glDisable(GL11.GL_DEPTH_TEST);
        GL11.glDepthMask(false);
        GL11.glDisable(GL11.GL_CULL_FACE);
        GL11.glDisable(GL11.GL_BLEND);

        GL20.glUseProgram(skyProgram);
        GL30.glBindBufferBase(GL31.GL_UNIFORM_BUFFER, 0, frameUbo);
        GL30.glBindBufferBase(GL31.GL_UNIFORM_BUFFER, 1, postUbo);
        GL30.glBindVertexArray(heightfieldVao);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

        // Pass 2: Solid opaque terrain & cutout foliage into HDR FBO.
        GL11.glDepthMask(true);
        GL11.glEnable(GL11.GL_DEPTH_TEST);
        GL11.glDepthFunc(GL11.GL_LEQUAL);
        GL11.glEnable(GL11.GL_CULL_FACE);
        GL11.glCullFace(GL11.GL_BACK);
        GL11.glFrontFace(GL11.GL_CCW);
        GL11.glDisable(GL11.GL_BLEND);

        cutoutMeshesScratch.clear();
        translucentMeshesScratch.clear();

        if (!drawList.isEmpty()) {
            final double fx = camera.forward().x();
            final double fz = camera.forward().z();
            for (int i = 0; i < drawList.size(); i++) {
                final GpuMesh mesh = drawList.get(i);
                mesh.forwardDepth = (mesh.originX + 8.0) * fx + (mesh.originZ + 8.0) * fz;
            }
            // Front-to-back sort maximizes Early-Z hardware rejection for solid opaque terrain.
            drawList.sort(Gl33ObliqueBackend::compareFrontToBack);

            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(
                GL11.GL_TEXTURE_2D, shadowPassActive ? shadowDepthTex : dummyDepthTex
            );

            // Sub-pass 1: Pure solid opaque terrain (Early-Z safe shader with zero discard).
            GL20.glUseProgram(opaqueProgram);
            if (opaqueShadowLoc >= 0) {
                GL20.glUniform1i(opaqueShadowLoc, 0);
            }
            for (int i = 0; i < drawList.size(); i++) {
                final GpuMesh mesh = drawList.get(i);
                if (mesh.cutoutCount > 0) {
                    cutoutMeshesScratch.add(mesh);
                }
                if (mesh.translucentCount > 0) {
                    translucentMeshesScratch.add(mesh);
                }
                if (mesh.solidOpaqueCount <= 0) {
                    continue;
                }
                GL30.glBindVertexArray(mesh.vao);
                bindDrawUboOffset(mesh);
                GL11.glDrawElements(GL11.GL_TRIANGLES, mesh.solidOpaqueCount, mesh.indexGlType, 0L);
            }

            // Sub-pass 2: Cutout foliage (alpha-tested silhouette shader).
            if (!cutoutMeshesScratch.isEmpty()) {
                GL20.glUseProgram(program);
                if (shadowLoc >= 0) {
                    GL20.glUniform1i(shadowLoc, 0);
                }
                if (opaqueColorLoc >= 0) {
                    GL20.glUniform1i(opaqueColorLoc, 1);
                }
                if (opaqueDepthLoc >= 0) {
                    GL20.glUniform1i(opaqueDepthLoc, 2);
                }
                GL13.glActiveTexture(GL13.GL_TEXTURE1);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, dummyDepthTex);
                GL13.glActiveTexture(GL13.GL_TEXTURE2);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, dummyDepthTex);
                for (int i = 0; i < cutoutMeshesScratch.size(); i++) {
                    final GpuMesh mesh = cutoutMeshesScratch.get(i);
                    GL30.glBindVertexArray(mesh.vao);
                    bindDrawUboOffset(mesh);
                    GL11.glDrawElements(
                        GL11.GL_TRIANGLES,
                        mesh.cutoutCount,
                        mesh.indexGlType,
                        (long) mesh.solidOpaqueCount * mesh.indexBytesPerElement
                    );
                }
                cutoutMeshesScratch.clear();
            }
        }

        if (drawHeightfield) {
            drawHeightfieldPassRaw(drawList.isEmpty());
        }

        // Pass 3: Conditional opaque color+depth snapshot blit + physical SSR/refraction water.
        if (!translucentMeshesScratch.isEmpty()) {
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, hdrFbo);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, opaqueCopyFbo);
            GL30.glBlitFramebuffer(
                0, 0, targetW, targetH,
                0, 0, targetW, targetH,
                GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT,
                GL11.GL_NEAREST
            );
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, hdrFbo);

            // Sort translucent water back-to-front along camera forward so alpha blending is
            // 100% deterministic and never flips order when centerChunkX/Z crosses a border.
            translucentMeshesScratch.sort(Gl33ObliqueBackend::compareTranslucentBackToFront);
            GL20.glUseProgram(program);
            if (shadowLoc >= 0) {
                GL20.glUniform1i(shadowLoc, 0);
            }
            if (opaqueColorLoc >= 0) {
                GL20.glUniform1i(opaqueColorLoc, 1);
            }
            if (opaqueDepthLoc >= 0) {
                GL20.glUniform1i(opaqueDepthLoc, 2);
            }
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(
                GL11.GL_TEXTURE_2D, shadowPassActive ? shadowDepthTex : dummyDepthTex
            );
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, opaqueCopyColorTex);
            GL13.glActiveTexture(GL13.GL_TEXTURE2);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, opaqueCopyDepthTex);
            GL11.glEnable(GL11.GL_CULL_FACE);
            GL11.glEnable(GL11.GL_DEPTH_TEST);
            GL11.glDepthFunc(GL11.GL_LEQUAL);
            GL11.glEnable(GL11.GL_BLEND);
            GL14.glBlendFuncSeparate(
                GL11.GL_SRC_ALPHA,
                GL11.GL_ONE_MINUS_SRC_ALPHA,
                GL11.GL_ONE,
                GL11.GL_ONE_MINUS_SRC_ALPHA
            );
            GL20.glBlendEquationSeparate(GL14.GL_FUNC_ADD, GL14.GL_FUNC_ADD);
            // Write water surface depth so Pass 4 SSAO & volumetric fog resolve on the water plane.
            GL11.glDepthMask(true);
            for (int i = 0; i < translucentMeshesScratch.size(); i++) {
                final GpuMesh mesh = translucentMeshesScratch.get(i);
                GL30.glBindVertexArray(mesh.vao);
                bindDrawUboOffset(mesh);
                GL11.glDrawElements(
                    GL11.GL_TRIANGLES,
                    mesh.translucentCount,
                    mesh.indexGlType,
                    (long) mesh.translucentOffset * mesh.indexBytesPerElement
                );
            }
            GL11.glDisable(GL11.GL_BLEND);
            translucentMeshesScratch.clear();
        }
    }

    private void drawPostPipelineRaw(final boolean shadowPassActive) {
        GL11.glDisable(GL11.GL_SCISSOR_TEST);
        GL11.glDisable(GL11.GL_POLYGON_OFFSET_FILL);
        GL11.glColorMask(true, true, true, true);
        GL11.glDisable(GL11.GL_DEPTH_TEST);
        GL11.glDepthMask(false);
        GL11.glDisable(GL11.GL_CULL_FACE);
        GL11.glDisable(GL11.GL_BLEND);
        GL30.glBindVertexArray(heightfieldVao);

        // Pass 4: Depth-Space SSAO + Shadow-Map Raymarched Volumetric God-Rays & Valley Mist.
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, postHdrFbo);
        GL11.glViewport(0, 0, targetW, targetH);
        GL20.glUseProgram(postAtmosProgram);
        GL30.glBindBufferBase(GL31.GL_UNIFORM_BUFFER, 0, frameUbo);
        GL30.glBindBufferBase(GL31.GL_UNIFORM_BUFFER, 1, postUbo);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, hdrColorTex);
        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, hdrDepthTex);
        GL13.glActiveTexture(GL13.GL_TEXTURE2);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, shadowPassActive ? shadowDepthTex : dummyDepthTex);
        if (postHdrTexLoc >= 0) {
            GL20.glUniform1i(postHdrTexLoc, 0);
        }
        if (postDepthTexLoc >= 0) {
            GL20.glUniform1i(postDepthTexLoc, 1);
        }
        if (postShadowTexLoc >= 0) {
            GL20.glUniform1i(postShadowTexLoc, 2);
        }
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

        // Pass 5a: 4-level Karis-averaged Dual-Kawase Bloom Downsample.
        GL20.glUseProgram(bloomDownProgram);
        if (bloomDownSrcLoc >= 0) {
            GL20.glUniform1i(bloomDownSrcLoc, 0);
        }
        int srcTex = postHdrColorTex;
        int srcW = targetW;
        int srcH = targetH;
        for (int i = 0; i < BLOOM_LEVELS; i++) {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, bloomFbos[i]);
            GL11.glViewport(0, 0, bloomWidths[i], bloomHeights[i]);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, srcTex);
            if (bloomDownParamsLoc >= 0) {
                GL20.glUniform4f(
                    bloomDownParamsLoc,
                    1.0f / Math.max(1, srcW),
                    1.0f / Math.max(1, srcH),
                    i == 0 ? 1.0f : 0.0f,
                    1.02f
                );
            }
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            srcTex = bloomTexs[i];
            srcW = bloomWidths[i];
            srcH = bloomHeights[i];
        }

        // Pass 5b: Dual-Kawase 9-tap Additive Tent Upsample.
        GL20.glUseProgram(bloomUpProgram);
        if (bloomUpSrcLoc >= 0) {
            GL20.glUniform1i(bloomUpSrcLoc, 0);
        }
        GL11.glEnable(GL11.GL_BLEND);
        GL14.glBlendFuncSeparate(GL11.GL_ONE, GL11.GL_ONE, GL11.GL_ONE, GL11.GL_ONE);
        GL20.glBlendEquationSeparate(GL14.GL_FUNC_ADD, GL14.GL_FUNC_ADD);
        for (int i = BLOOM_LEVELS - 1; i > 0; i--) {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, bloomFbos[i - 1]);
            GL11.glViewport(0, 0, bloomWidths[i - 1], bloomHeights[i - 1]);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, bloomTexs[i]);
            if (bloomUpParamsLoc >= 0) {
                GL20.glUniform4f(
                    bloomUpParamsLoc,
                    1.0f / Math.max(1, bloomWidths[i]),
                    1.0f / Math.max(1, bloomHeights[i]),
                    1.15f,
                    0.0f
                );
            }
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        }
        GL11.glDisable(GL11.GL_BLEND);

        // Pass 6: Final HDR + Bloom composite -> Troy Sobotka AgX tonemapping into RGBA8 target.
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, sceneFbo);
        GL11.glViewport(0, 0, targetW, targetH);
        GL20.glUseProgram(tonemapProgram);
        GL30.glBindBufferBase(GL31.GL_UNIFORM_BUFFER, 0, frameUbo);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, postHdrColorTex);
        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, bloomTexs[0]);
        if (tonemapHdrLoc >= 0) {
            GL20.glUniform1i(tonemapHdrLoc, 0);
        }
        if (tonemapBloomLoc >= 0) {
            GL20.glUniform1i(tonemapBloomLoc, 1);
        }
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        GL11.glDepthMask(true);
    }

    private void drawHeightfieldPassRaw(final boolean fullScreenOnly) {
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
        // Enable depth test + depth writes so GL_HEIGHTFIELD_FRAGMENT populates hdrDepthTex via
        // gl_FragDepth for Pass 4 SSAO & volumetric valley mist/god-rays.
        GL11.glEnable(GL11.GL_DEPTH_TEST);
        GL11.glDepthMask(true);
        GL11.glDepthFunc(fullScreenOnly ? GL11.GL_ALWAYS : GL11.GL_LEQUAL);
        GL30.glBindVertexArray(heightfieldVao);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
    }

    private static int compareFrontToBack(final GpuMesh a, final GpuMesh b) {
        final int cmp = Double.compare(a.forwardDepth, b.forwardDepth);
        if (cmp != 0) {
            return cmp;
        }
        final int cx = Float.compare(a.originX, b.originX);
        return cx != 0 ? cx : Float.compare(a.originZ, b.originZ);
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
        final int solidOpaqueCount = data.solidOpaqueIndexCount();
        final int cutoutCount = data.cutoutIndexCount();
        final int opaqueCount = data.opaqueIndexCount();
        final int translucentCount = data.translucentIndexCount();
        final int translucentOffset = opaqueCount;
        final int indexBytesPerElement = data.indexBytesPerElement();
        final int indexGlType = data.shortIndices() ? GL11.GL_UNSIGNED_SHORT : GL11.GL_UNSIGNED_INT;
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
                stageUploadBytes(data.indexBuffer(), indexCount * indexBytesPerElement),
                GL15.GL_STATIC_DRAW
            );
            final long gpuBytes = (long) vertexCount * MeshVertexFormat.VERTEX_BYTES
                + (long) indexCount * indexBytesPerElement;
            return new GpuMesh(
                vao, vbo, ibo, entry.revision(),
                vertexCount, indexCount, solidOpaqueCount, cutoutCount, opaqueCount,
                translucentOffset, translucentCount, indexGlType, indexBytesPerElement,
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
            shadowMapValid = false;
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
        shadowMapValid = false;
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
            deletePostTargetsRaw();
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
            if (opaqueProgram != 0) {
                GL20.glDeleteProgram(opaqueProgram);
                opaqueProgram = 0;
            }
            if (program != 0) {
                GL20.glDeleteProgram(program);
                program = 0;
            }
            if (shadowOpaqueProgram != 0) {
                GL20.glDeleteProgram(shadowOpaqueProgram);
                shadowOpaqueProgram = 0;
            }
            if (shadowCutoutProgram != 0) {
                GL20.glDeleteProgram(shadowCutoutProgram);
                shadowCutoutProgram = 0;
            }
            if (heightfieldProgram != 0) {
                GL20.glDeleteProgram(heightfieldProgram);
                heightfieldProgram = 0;
            }
            if (skyProgram != 0) {
                GL20.glDeleteProgram(skyProgram);
                skyProgram = 0;
            }
            if (postAtmosProgram != 0) {
                GL20.glDeleteProgram(postAtmosProgram);
                postAtmosProgram = 0;
            }
            if (bloomDownProgram != 0) {
                GL20.glDeleteProgram(bloomDownProgram);
                bloomDownProgram = 0;
            }
            if (bloomUpProgram != 0) {
                GL20.glDeleteProgram(bloomUpProgram);
                bloomUpProgram = 0;
            }
            if (tonemapProgram != 0) {
                GL20.glDeleteProgram(tonemapProgram);
                tonemapProgram = 0;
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
            if (drawUbo != 0) {
                GL15.glDeleteBuffers(drawUbo);
                drawUbo = 0;
            }
            if (postUbo != 0) {
                GL15.glDeleteBuffers(postUbo);
                postUbo = 0;
            }
            opaqueShadowLoc = -1;
            shadowLoc = -1;
            opaqueColorLoc = -1;
            opaqueDepthLoc = -1;
            hfHeightTexLoc = -1;
            hfColorTexLoc = -1;
            postHdrTexLoc = -1;
            postDepthTexLoc = -1;
            postShadowTexLoc = -1;
            bloomDownSrcLoc = -1;
            bloomDownParamsLoc = -1;
            bloomUpSrcLoc = -1;
            bloomUpParamsLoc = -1;
            tonemapHdrLoc = -1;
            tonemapBloomLoc = -1;
            shadowMapValid = false;
            asyncBuildsPaused = false;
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
        final int solidOpaqueCount;
        final int cutoutCount;
        final int opaqueCount;
        final int translucentOffset;
        final int translucentCount;
        final int indexGlType;
        final int indexBytesPerElement;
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
            final int solidOpaqueCount,
            final int cutoutCount,
            final int opaqueCount,
            final int translucentOffset,
            final int translucentCount,
            final int indexGlType,
            final int indexBytesPerElement,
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
            this.solidOpaqueCount = solidOpaqueCount;
            this.cutoutCount = cutoutCount;
            this.opaqueCount = opaqueCount;
            this.translucentOffset = translucentOffset;
            this.translucentCount = translucentCount;
            this.indexGlType = indexGlType;
            this.indexBytesPerElement = indexBytesPerElement;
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
