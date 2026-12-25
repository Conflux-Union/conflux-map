package cn.net.rms.confluxmap.mc.oblique.gpu;

//#if MC>=260200
//$$ import cn.net.rms.confluxmap.compat.Ids;
//$$ import cn.net.rms.confluxmap.core.config.ConfluxConfig;
//$$ import cn.net.rms.confluxmap.core.model.MapLayer;
//$$ import cn.net.rms.confluxmap.core.oblique.ContinuousSun;
//$$ import cn.net.rms.confluxmap.core.oblique.DaylightAtmosphere;
//$$ import cn.net.rms.confluxmap.core.oblique.FreeOrbitCamera;
//$$ import cn.net.rms.confluxmap.core.oblique.FreeOrbitProjection;
//$$ import cn.net.rms.confluxmap.core.oblique.ObliqueMeshFeed;
//$$ import cn.net.rms.confluxmap.core.oblique.ObliqueShadowMath;
//$$ import cn.net.rms.confluxmap.core.oblique.ObliqueTileService;
//$$ import cn.net.rms.confluxmap.core.oblique.ObliqueUniforms;
//$$ import cn.net.rms.confluxmap.core.oblique.TickAccelerationLock;
//$$ import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshData;
//$$ import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshKey;
//$$ import cn.net.rms.confluxmap.core.oblique.mesh.ChunkShellMesher;
//$$ import cn.net.rms.confluxmap.core.oblique.mesh.MeshVertexFormat;
//$$ import cn.net.rms.confluxmap.mc.oblique.CpuObliqueBackend;
//$$ import cn.net.rms.confluxmap.mc.oblique.ObliqueRenderBackend;
//$$ import cn.net.rms.confluxmap.mc.oblique.ObliqueRenderRequest;
//$$ import cn.net.rms.confluxmap.mc.snapshot.McChunkShellExtractor;
//$$ import com.mojang.blaze3d.systems.RenderSystem;
//$$ import java.nio.ByteBuffer;
//$$ import java.nio.ByteOrder;
//$$ import java.util.ArrayList;
//$$ import java.util.Iterator;
//$$ import java.util.LinkedHashMap;
//$$ import java.util.List;
//$$ import java.util.Map;
//$$ import java.util.Optional;
//$$ import java.util.OptionalDouble;
//$$ import net.minecraft.client.Minecraft;
//$$ import net.minecraft.client.multiplayer.ClientLevel;
//$$ import org.joml.Vector4f;
//#if MC>=260300
//$$ import com.mojang.renderpearl.api.GpuFormat;
//$$ import com.mojang.renderpearl.api.buffers.GpuBuffer;
//$$ import com.mojang.renderpearl.api.commands.CommandEncoder;
//$$ import com.mojang.renderpearl.api.commands.RenderPass;
//$$ import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
//$$ import com.mojang.renderpearl.api.device.GpuDevice;
//$$ import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
//$$ import com.mojang.renderpearl.api.pipeline.BlendFunction;
//$$ import com.mojang.renderpearl.api.pipeline.ColorTargetState;
//$$ import com.mojang.renderpearl.api.pipeline.CompareOp;
//$$ import com.mojang.renderpearl.api.pipeline.DepthStencilState;
//$$ import com.mojang.renderpearl.api.pipeline.IndexType;
//$$ import com.mojang.renderpearl.api.pipeline.PolygonMode;
//$$ import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
//$$ import com.mojang.renderpearl.api.pipeline.UniformType;
//$$ import com.mojang.renderpearl.api.textures.AddressMode;
//$$ import com.mojang.renderpearl.api.textures.FilterMode;
//$$ import com.mojang.renderpearl.api.textures.GpuSampler;
//$$ import com.mojang.renderpearl.api.textures.GpuTexture;
//$$ import com.mojang.renderpearl.api.textures.GpuTextureView;
//#if MC>=260400
//$$ import com.mojang.blaze3d.pipeline.RenderPipeline;
//$$ import com.mojang.blaze3d.vertex.VertexFormat;
//$$ import net.minecraft.client.renderer.RenderPassLayouts;
//#else
//$$ import com.mojang.renderpearl.api.pipeline.RenderPipeline;
//$$ import com.mojang.renderpearl.api.vertex.VertexFormat;
//#endif
//#else
//$$ import com.mojang.blaze3d.GpuFormat;
//$$ import com.mojang.blaze3d.IndexType;
//$$ import com.mojang.blaze3d.PrimitiveTopology;
//$$ import com.mojang.blaze3d.buffers.GpuBuffer;
//$$ import com.mojang.blaze3d.pipeline.BindGroupLayout;
//$$ import com.mojang.blaze3d.pipeline.BlendFunction;
//$$ import com.mojang.blaze3d.pipeline.ColorTargetState;
//$$ import com.mojang.blaze3d.pipeline.DepthStencilState;
//$$ import com.mojang.blaze3d.pipeline.RenderPipeline;
//$$ import com.mojang.blaze3d.platform.CompareOp;
//$$ import com.mojang.blaze3d.platform.PolygonMode;
//$$ import com.mojang.blaze3d.shaders.UniformType;
//$$ import com.mojang.blaze3d.systems.CommandEncoder;
//$$ import com.mojang.blaze3d.systems.GpuDevice;
//$$ import com.mojang.blaze3d.systems.RenderPass;
//$$ import com.mojang.blaze3d.systems.RenderPassDescriptor;
//$$ import com.mojang.blaze3d.textures.AddressMode;
//$$ import com.mojang.blaze3d.textures.FilterMode;
//$$ import com.mojang.blaze3d.textures.GpuSampler;
//$$ import com.mojang.blaze3d.textures.GpuTexture;
//$$ import com.mojang.blaze3d.textures.GpuTextureView;
//$$ import com.mojang.blaze3d.vertex.VertexFormat;
//#endif
//$$
//$$ /**
//$$  * Native RenderPearl Full-3D oblique terrain backend for Minecraft 26.2-26.4.
//$$  *
//$$  * <p>Owns the RenderPearl pipelines, uniform buffers, shadow target and offscreen scene
//$$  * target; renders the shadow pass and opaque+translucent scene passes through
//$$  * {@code CommandEncoder}/{@code RenderPass}, then composites the offscreen color view onto
//$$  * the GUI through {@link ObliqueComposite}. All GPU resources are render-thread owned;
//$$  * planner resets and closes requested from other threads are deferred safely.
//$$  */
//$$ public final class NativeGpuObliqueBackend implements ObliqueRenderBackend {
//$$     private static final String BACKEND_ID = "native-gpu";
//$$     private static final int SHADOW_SIZE = 2048;
//$$     private static final float FOG_DENSITY = 0.35f;
//$$     private static final int MIN_WORLD_Y = -64;
//$$     private static final int MAX_WORLD_Y = 320;
//$$     private static final long MESH_CACHE_CAP_BYTES = 192L * 1024L * 1024L;
//$$     private static final int MAX_UPLOADS_PER_FRAME = 128;
//$$     private static final String SHADER_ID = "core/oblique_terrain";
//$$
//$$     private final float[] shadowDepthSpanScratch = new float[1];
//$$
//$$     private final ByteBuffer frameBytes = ByteBuffer
//$$         .allocateDirect(ObliqueUniforms.FRAME_UBO_BYTES)
//$$         .order(ByteOrder.LITTLE_ENDIAN);
//$$     private final ByteBuffer shadowFrameBytes = ByteBuffer
//$$         .allocateDirect(ObliqueUniforms.FRAME_UBO_BYTES)
//$$         .order(ByteOrder.LITTLE_ENDIAN);
//$$     private final Map<ChunkMeshKey, GpuMesh> meshes =
//$$         new LinkedHashMap<>(64, 0.75f, true);
//$$
//$$     private GpuDevice device;
//$$     private RenderPipeline opaquePipeline;
//$$     private RenderPipeline translucentPipeline;
//$$     private RenderPipeline shadowPipeline;
//$$     private GpuSampler shadowSampler;
//$$     private GpuBuffer frameBuffer;
//$$     private GpuBuffer shadowFrameBuffer;
//$$     private GpuTexture shadowTexture;
//$$     private GpuTextureView shadowView;
//$$     private GpuTexture dummyDepth;
//$$     private GpuTextureView dummyView;
//$$     private GpuTexture colorTexture;
//$$     private GpuTextureView colorView;
//$$     private GpuTexture depthTexture;
//$$     private GpuTextureView depthView;
//$$     private int targetWidthPx;
//$$     private int targetHeightPx;
//$$     private int shadowSize = SHADOW_SIZE;
//$$     private boolean zZeroToOne;
//$$     private long meshCacheBytes;
//$$     private int frameSerial;
//$$     private long lastSessionToken = Long.MIN_VALUE;
//$$     private volatile boolean pendingMeshClear;
//$$     private volatile boolean pendingClose;
//$$     private volatile boolean operational;
//$$     private volatile boolean closed;
//$$     private boolean released;
//$$     private FrameStats lastStats = new FrameStats(
//$$         DaylightAtmosphere.presetForHour(14),
//$$         DaylightAtmosphere.LOCKED_SHADOW_SLOT,
//$$         false,
//$$         0,
//$$         0,
//$$         0
//$$     );
//$$
//$$     private NativeGpuObliqueBackend() {
//$$     }
//$$
//$$     /**
//$$      * Acquires the RenderPearl device, builds and validates the pipelines and allocates the
//$$      * shared shadow/frame resources. Must run on the render thread; any failure releases
//$$      * partial resources and throws so the router falls back to the CPU path.
//$$      */
//$$     public static ObliqueRenderBackend create() {
//$$         final NativeGpuObliqueBackend backend = new NativeGpuObliqueBackend();
//$$         try {
//$$             backend.init();
//$$             return backend;
//$$         } catch (final Throwable error) {
//$$             backend.releaseAllQuietly();
//$$             throw new IllegalStateException(
//$$                 "ConfluxMap native GPU oblique backend unavailable", error
//$$             );
//$$         }
//$$     }
//$$
//$$     private void init() {
//$$         if (!RenderSystem.isOnRenderThread()) {
//$$             throw new IllegalStateException(
//$$                 "NativeGpuObliqueBackend must initialize on the render thread"
//$$             );
//$$         }
//$$         final GpuDevice gpuDevice = RenderSystem.tryGetDevice();
//$$         if (gpuDevice == null) {
//$$             throw new IllegalStateException(
//$$                 "No GPU device available for NativeGpuObliqueBackend"
//$$             );
//$$         }
//$$         this.device = gpuDevice;
//$$         final int maxTextureSize = Math.max(
//$$             1, gpuDevice.getDeviceInfo().limits().maxTextureSize()
//$$         );
//$$         this.shadowSize = Math.max(
//$$             ObliqueShadowMath.MIN_SHADOW_MAP_SIZE,
//$$             Math.min(SHADOW_SIZE, maxTextureSize)
//$$         );
//$$         this.zZeroToOne = gpuDevice.getDeviceInfo().isZZeroToOne();
//$$
//$$         this.opaquePipeline = buildPipeline(false, false);
//$$         this.translucentPipeline = buildPipeline(true, false);
//$$         this.shadowPipeline = buildPipeline(false, true);
//$$         precompilePipelines(gpuDevice, opaquePipeline, translucentPipeline, shadowPipeline);
//$$
//$$         this.shadowSampler = createShadowSampler(gpuDevice);
//$$         this.frameBuffer = gpuDevice.createBuffer(
//$$             () -> "Conflux oblique frame",
//$$             GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST,
//$$             ObliqueUniforms.FRAME_UBO_BYTES
//$$         );
//$$         this.shadowFrameBuffer = gpuDevice.createBuffer(
//$$             () -> "Conflux oblique shadow frame",
//$$             GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST,
//$$             ObliqueUniforms.FRAME_UBO_BYTES
//$$         );
//$$
//$$         this.shadowTexture = gpuDevice.createTexture(
//$$             () -> "Conflux oblique shadow",
//$$             GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING,
//$$             GpuFormat.D32_FLOAT,
//$$             shadowSize,
//$$             shadowSize,
//$$             1,
//$$             1
//$$         );
//$$         this.shadowView = gpuDevice.createTextureView(shadowTexture);
//$$         this.dummyDepth = gpuDevice.createTexture(
//$$             () -> "Conflux oblique dummy depth",
//$$             GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING,
//$$             GpuFormat.D32_FLOAT,
//$$             1,
//$$             1,
//$$             1,
//$$             1
//$$         );
//$$         this.dummyView = gpuDevice.createTextureView(dummyDepth);
//$$
//$$         final CommandEncoder encoder = gpuDevice.createCommandEncoder();
//$$         encoder.clearDepthTexture(shadowTexture, 1.0);
//$$         encoder.clearDepthTexture(dummyDepth, 1.0);
//$$         this.operational = true;
//$$     }
//$$
//$$     private static void precompilePipelines(
//$$         final GpuDevice device,
//$$         final RenderPipeline opaque,
//$$         final RenderPipeline translucent,
//$$         final RenderPipeline shadow
//$$     ) {
//#if MC>=260400
//$$         RenderSystem.getCompiledPipeline(opaque, RenderPassLayouts.COLOR_DEPTH.subpass(0));
//$$         RenderSystem.getCompiledPipeline(translucent, RenderPassLayouts.COLOR_DEPTH.subpass(0));
//$$         RenderSystem.getCompiledPipeline(shadow, RenderPassLayouts.DEPTH_ONLY.subpass(0));
//#elseif MC>=260300
//$$         RenderSystem.fallbackPipelineCache.get(opaque);
//$$         RenderSystem.fallbackPipelineCache.get(translucent);
//$$         RenderSystem.fallbackPipelineCache.get(shadow);
//#else
//$$         device.precompilePipeline(opaque);
//$$         device.precompilePipeline(translucent);
//$$         device.precompilePipeline(shadow);
//#endif
//$$     }
//$$
//$$     private static GpuSampler createShadowSampler(final GpuDevice device) {
//$$         try {
//$$             return device.createSampler(
//$$                 AddressMode.CLAMP_TO_EDGE,
//$$                 AddressMode.CLAMP_TO_EDGE,
//$$                 FilterMode.NEAREST,
//$$                 FilterMode.NEAREST,
//$$                 0,
//$$                 OptionalDouble.empty()
//$$             );
//$$         } catch (final RuntimeException firstError) {
//$$             try {
//$$                 return RenderSystem.getSamplerCache().getSampler(
//$$                     AddressMode.CLAMP_TO_EDGE,
//$$                     AddressMode.CLAMP_TO_EDGE,
//$$                     FilterMode.NEAREST,
//$$                     FilterMode.NEAREST,
//$$                     false
//$$                 );
//$$             } catch (final RuntimeException secondError) {
//$$                 firstError.addSuppressed(secondError);
//$$                 throw firstError;
//$$             }
//$$         }
//$$     }
//$$
//$$     private static RenderPipeline buildPipeline(
//$$         final boolean translucent,
//$$         final boolean shadow
//$$     ) {
//$$         final BindGroupLayout layout;
//#if MC>=260300
//$$         layout = BindGroupLayout.builder()
//$$             .withUniform("ObliqueFrame", UniformType.UNIFORM_BUFFER)
//$$             .withUniform("ObliqueDraw", UniformType.UNIFORM_BUFFER)
//$$             .withUniform("ShadowMap", UniformType.COMBINED_IMAGE_SAMPLER)
//$$             .build();
//#else
//$$         layout = BindGroupLayout.builder()
//$$             .withUniform("ObliqueFrame", UniformType.UNIFORM_BUFFER)
//$$             .withUniform("ObliqueDraw", UniformType.UNIFORM_BUFFER)
//$$             .withSampler("ShadowMap")
//$$             .build();
//#endif
//$$         final RenderPipeline.Builder builder = RenderPipeline.builder()
//$$             .withLocation(
//$$                 "pipeline/confluxmap_oblique_"
//$$                     + (shadow ? "shadow" : translucent ? "translucent" : "opaque")
//$$             )
//$$             .withVertexShader(Ids.of("confluxmap", SHADER_ID))
//$$             .withFragmentShader(Ids.of("confluxmap", SHADER_ID))
//$$             .withBindGroupLayout(layout)
//$$             .withPolygonMode(PolygonMode.FILL)
//$$             .withCull(!shadow)
//$$             .withDepthStencilState(shadow
//$$                 ? new DepthStencilState(CompareOp.LESS_THAN, true, 1.1f, 2.0f)
//$$                 : new DepthStencilState(CompareOp.LESS_THAN_OR_EQUAL, !translucent))
//$$             .withVertexBinding(0, vertexFormat())
//$$             .withPrimitiveTopology(PrimitiveTopology.TRIANGLES);
//$$         if (!shadow) {
//#if MC>=260400
//$$             builder.withColorTargetState(new ColorTargetState(
//$$                 translucent ? Optional.of(BlendFunction.TRANSLUCENT) : Optional.empty(),
//$$                 ColorTargetState.WRITE_ALL
//$$             ));
//#else
//$$             builder.withColorTargetState(new ColorTargetState(
//$$                 translucent ? Optional.of(BlendFunction.TRANSLUCENT) : Optional.empty(),
//$$                 GpuFormat.RGBA8_UNORM,
//$$                 ColorTargetState.WRITE_ALL
//$$             ));
//#endif
//$$         }
//$$         return builder.build();
//$$     }
//$$
//$$     private static VertexFormat vertexFormat() {
//$$         return VertexFormat.builder(1)
//$$             .addAttribute("Position", GpuFormat.RGB32_FLOAT)
//$$             .addAttribute("Packed", GpuFormat.R32_UINT)
//$$             .addAttribute("Color", GpuFormat.RGBA8_UNORM)
//$$             .build();
//$$     }
//$$
//$$     @Override
//$$     public String id() {
//$$         return BACKEND_ID;
//$$     }
//$$
//$$     @Override
//$$     public boolean isOperational() {
//$$         return operational && !closed;
//$$     }
//$$
//$$     @Override
//$$     public FrameStats lastStats() {
//$$         return lastStats;
//$$     }
//$$
//$$     @Override
//$$     public void resetPlanners() {
//$$         pendingMeshClear = true;
//$$     }
//$$
//$$     @Override
//$$     public void close() {
//$$         operational = false;
//$$         if (closed) {
//$$             return;
//$$         }
//$$         closed = true;
//$$         if (RenderSystem.isOnRenderThread()) {
//$$             releaseAllQuietly();
//$$             return;
//$$         }
//$$         pendingClose = true;
//$$         try {
//$$             RenderSystem.queueFencedTask(this::releaseDeferredOnRenderThread);
//$$         } catch (final Throwable ignored) {
//$$             // Renderer is already tearing down; the object is unreachable after this call.
//$$         }
//$$     }
//$$
//$$     private void releaseDeferredOnRenderThread() {
//$$         if (!RenderSystem.isOnRenderThread()) {
//$$             return;
//$$         }
//$$         releaseAllQuietly();
//$$     }
//$$
//$$     @Override
//$$     public void render(final ObliqueRenderRequest request) {
//$$         if (!RenderSystem.isOnRenderThread()) {
//$$             throw new IllegalStateException(
//$$                 "NativeGpuObliqueBackend.render must run on the render thread"
//$$             );
//$$         }
//$$         if (pendingClose) {
//$$             releaseAllQuietly();
//$$             return;
//$$         }
//$$         if (!operational || closed) {
//$$             throw new IllegalStateException("NativeGpuObliqueBackend is not operational");
//$$         }
//$$         if (request == null || !request.full3d()) {
//$$             throw new IllegalArgumentException(
//$$                 "NativeGpuObliqueBackend requires a full-3D request"
//$$             );
//$$         }
//$$         try {
//$$             if (pendingMeshClear) {
//$$                 pendingMeshClear = false;
//$$                 clearMeshesQuietly();
//$$             }
//$$             renderFrame(request);
//$$         } catch (final RuntimeException | Error error) {
//$$             failAndRelease();
//$$             throw error;
//$$         } catch (final Throwable error) {
//$$             failAndRelease();
//$$             throw new IllegalStateException(
//$$                 "ConfluxMap native GPU oblique render failed", error
//$$             );
//$$         }
//$$     }
//$$
//$$     private void failAndRelease() {
//$$         operational = false;
//$$         closed = true;
//$$         releaseAllQuietly();
//$$     }
//$$
//$$     private void renderFrame(final ObliqueRenderRequest request) {
//$$         final long sessionToken = request.session() != null
//$$             ? request.session().token() : 0L;
//$$         if (sessionToken != lastSessionToken) {
//$$             lastSessionToken = sessionToken;
//$$             clearMeshesQuietly();
//$$         }
//$$         final FreeOrbitProjection freeOrbit = request.freeOrbit();
//$$         final FreeOrbitCamera camera = freeOrbit.camera();
//$$         final ConfluxConfig config = request.config();
//$$         final ObliqueTileService obliqueService = request.obliqueService();
//$$         final Minecraft client = Minecraft.getInstance();
//$$
//$$         final int[] targetPixels = targetPixelDimensions(
//$$             request.viewportWidth(), request.viewportHeight(), client
//$$         );
//$$         final int pixelWidth = targetPixels[0];
//$$         final int pixelHeight = targetPixels[1];
//$$         final int maxTextureSize = Math.max(
//$$             1, device.getDeviceInfo().limits().maxTextureSize()
//$$         );
//$$         int targetWidth = pixelWidth;
//$$         int targetHeight = pixelHeight;
//$$         if (targetWidth > maxTextureSize || targetHeight > maxTextureSize) {
//$$             final double shrink = maxTextureSize
//$$                 / (double) Math.max(targetWidth, targetHeight);
//$$             targetWidth = Math.max(1, (int) Math.floor(targetWidth * shrink));
//$$             targetHeight = Math.max(1, (int) Math.floor(targetHeight * shrink));
//$$         }
//$$         ensureTarget(targetWidth, targetHeight);
//$$
//$$         final int lod = ObliqueRenderBackend.selectGpuObliqueLod(
//$$             camera.blocksPerPixel(), config.mapQuality
//$$         );
//$$         final int terrainMinY = request.meshFeed().terrainMinY(MIN_WORLD_Y);
//$$         final int terrainMaxY = request.meshFeed().terrainMaxY(MAX_WORLD_Y);
//$$
//$$         final ClientLevel mcWorld = client != null ? client.level : null;
//$$         final long nowMs = System.nanoTime() / 1_000_000L;
//$$         final long dayTime = mcWorld != null
//$$             ? McChunkShellExtractor.currentDayTime(mcWorld) : 8000L;
//$$         final float tickRate = mcWorld != null
//$$             ? McChunkShellExtractor.currentTickRate(mcWorld) : 20.0f;
//$$         final boolean sprinting = mcWorld != null
//$$             && McChunkShellExtractor.isTickSprinting(mcWorld);
//$$         final boolean tickAccelLocked = obliqueService.tickAccelerationLock().update(
//$$             nowMs, dayTime, tickRate, sprinting
//$$         );
//$$
//$$         final DaylightAtmosphere.HourPreset activePreset;
//$$         final ContinuousSun.State sun;
//$$         if (config.obliqueAutoDaylight) {
//$$             if (tickAccelLocked) {
//$$                 activePreset = TickAccelerationLock.LOCKED_PRESET;
//$$                 sun = ContinuousSun.atHour(TickAccelerationLock.LOCKED_PRESET.hour24());
//$$             } else {
//$$                 activePreset = DaylightAtmosphere.presetForDayTime(dayTime);
//$$                 sun = ContinuousSun.atTicks(dayTime);
//$$             }
//$$         } else {
//$$             activePreset = DaylightAtmosphere.presetForHour(config.obliqueManualHour);
//$$             sun = ContinuousSun.atHour(config.obliqueManualHour);
//$$         }
//$$         final int displayShadowSlot =
//$$             obliqueService.resolveSynchronizedShadowSlot(activePreset);
//$$         final boolean shadowsEnabled =
//$$             config.obliqueShowShadows && sun.shadowStrength() > 0.001f;
//$$
//$$         shadowDepthSpanScratch[0] = 512.0f;
//$$         final float[] lightViewProj = ObliqueShadowMath.computeStableSceneShadowMatrix(
//$$             camera, terrainMinY, terrainMaxY,
//$$             sun.dirX(), sun.dirY(), sun.dirZ(), shadowSize, shadowDepthSpanScratch
//$$         );
//$$         final float shadowBias = ObliqueShadowMath.shadowBiasForDepthSpan(
//$$             shadowDepthSpanScratch[0]
//$$         );
//$$         final float[] viewProj = camera.viewProjectionMatrix();
//$$         final double radius = Math.max(
//$$             64.0,
//$$             Math.hypot(camera.halfWidthBlocks(), camera.halfHeightBlocks())
//$$         );
//$$         final float fogStart = (float) (radius * 0.9);
//$$         final float fogEnd = (float) Math.max(fogStart + 16.0, radius * 2.2);
//$$         final float pitchRad = (float) Math.toRadians(camera.pitchDeg());
//$$
//$$         frameBytes.clear();
//$$         ObliqueUniforms.packFrame(
//$$             frameBytes,
//$$             viewProj,
//$$             lightViewProj,
//$$             sun,
//$$             shadowBias,
//$$             FOG_DENSITY,
//$$             fogStart,
//$$             fogEnd,
//$$             (float) camera.centerX(),
//$$             (float) camera.centerY(),
//$$             (float) camera.centerZ(),
//$$             pitchRad,
//$$             zZeroToOne,
//$$             shadowSize,
//$$             shadowsEnabled
//$$         );
//$$         shadowFrameBytes.clear();
//$$         ObliqueUniforms.packFrame(
//$$             shadowFrameBytes,
//$$             lightViewProj,
//$$             lightViewProj,
//$$             sun,
//$$             shadowBias,
//$$             FOG_DENSITY,
//$$             fogStart,
//$$             fogEnd,
//$$             (float) camera.centerX(),
//$$             (float) camera.centerY(),
//$$             (float) camera.centerZ(),
//$$             pitchRad,
//$$             zZeroToOne,
//$$             shadowSize,
//$$             false
//$$         );
//$$
//$$         final List<ObliqueMeshFeed.MeshEntry> entries = new ArrayList<>();
//$$         request.meshFeed().collectVisible(
//$$             request.session().dimension(),
//$$             request.baseLayer().type(),
//$$             freeOrbit,
//$$             lod,
//$$             terrainMinY,
//$$             terrainMaxY,
//$$             sessionToken,
//$$             entries::add
//$$         );
//$$         final int serial = ++frameSerial;
//$$         final List<GpuMesh> activeMeshes = new ArrayList<>(entries.size());
//$$         int uploadsRemaining = MAX_UPLOADS_PER_FRAME;
//$$         for (final ObliqueMeshFeed.MeshEntry entry : entries) {
//$$             if (entry == null || entry.key() == null || entry.data() == null) {
//$$                 continue;
//$$             }
//$$             final ChunkMeshData data = entry.data();
//$$             if (data.isEmpty() || data.indexCount() <= 0) {
//$$                 continue;
//$$             }
//$$             final ChunkMeshKey key = entry.key();
//$$             GpuMesh existing = meshes.get(key);
//$$             if (existing != null
//$$                 && (existing.closed
//$$                     || existing.revision != entry.revision()
//$$                     || existing.data != data)) {
//$$                 if (!existing.closed && uploadsRemaining <= 0) {
//$$                     existing.lastFrame = serial;
//$$                     activeMeshes.add(existing);
//$$                     continue;
//$$                 }
//$$                 meshes.remove(key);
//$$                 meshCacheBytes -= existing.byteSize;
//$$                 existing.closeQuietly();
//$$                 existing = null;
//$$             }
//$$             if (existing != null) {
//$$                 existing.lastFrame = serial;
//$$                 activeMeshes.add(existing);
//$$             } else if (uploadsRemaining > 0) {
//$$                 uploadsRemaining--;
//$$                 final GpuMesh uploaded = uploadMesh(entry, serial);
//$$                 meshes.put(key, uploaded);
//$$                 meshCacheBytes += uploaded.byteSize;
//$$                 activeMeshes.add(uploaded);
//$$             }
//$$         }
//$$         evictMeshCache(serial);
//$$
//$$         final CommandEncoder encoder = device.createCommandEncoder();
//$$         frameBytes.position(0);
//$$         frameBytes.limit(ObliqueUniforms.FRAME_UBO_BYTES);
//$$         encoder.writeToBuffer(frameBuffer.slice(), frameBytes);
//$$         if (shadowsEnabled) {
//$$             shadowFrameBytes.position(0);
//$$             shadowFrameBytes.limit(ObliqueUniforms.FRAME_UBO_BYTES);
//$$             encoder.writeToBuffer(shadowFrameBuffer.slice(), shadowFrameBytes);
//$$         }
//$$
//$$         final int background = request.backgroundColorArgb();
//$$         final float bgR = ((background >> 16) & 0xFF) / 255.0f;
//$$         final float bgG = ((background >> 8) & 0xFF) / 255.0f;
//$$         final float bgB = (background & 0xFF) / 255.0f;
//$$         encoder.clearColorAndDepthTextures(
//$$             colorTexture,
//$$             new Vector4f(bgR, bgG, bgB, 1.0f),
//$$             depthTexture,
//$$             1.0
//$$         );
//$$         if (shadowsEnabled) {
//$$             encoder.clearDepthTexture(shadowTexture, 1.0);
//$$         }
//$$
//$$         if (shadowsEnabled) {
//$$             try (RenderPass pass = createShadowPass(encoder)) {
//$$                 setPipeline(pass, shadowPipeline);
//$$                 pass.setUniform("ObliqueFrame", shadowFrameBuffer);
//$$                 bindShadow(pass, dummyView, shadowSampler);
//$$                 for (final GpuMesh mesh : activeMeshes) {
//$$                     if (mesh.opaqueIndexCount <= 0) {
//$$                         continue;
//$$                     }
//$$                     if (!ObliqueRenderBackend.intersectsClipFrustum(
//$$                         lightViewProj,
//$$                         mesh.originX, mesh.minY, mesh.originZ,
//$$                         mesh.originX + 16.0, mesh.maxY, mesh.originZ + 16.0
//$$                     )) {
//$$                         continue;
//$$                     }
//$$                     pass.setUniform("ObliqueDraw", mesh.originBuffer);
//$$                     pass.setVertexBuffer(0, mesh.vertexBuffer.slice());
//$$                     pass.setIndexBuffer(mesh.indexBuffer, IndexType.INT);
//$$                     pass.drawIndexed(mesh.opaqueIndexCount, 1, 0, 0, 0);
//$$                 }
//$$             }
//$$         }
//$$
//$$         try (RenderPass pass = createScenePass(encoder)) {
//$$             setPipeline(pass, opaquePipeline);
//$$             pass.setUniform("ObliqueFrame", frameBuffer);
//$$             bindShadow(
//$$                 pass, shadowsEnabled ? shadowView : dummyView, shadowSampler
//$$             );
//$$             final List<GpuMesh> translucentMeshes = new ArrayList<>();
//$$             final double fx = camera.forward().x();
//$$             final double fz = camera.forward().z();
//$$             for (final GpuMesh mesh : activeMeshes) {
//$$                 if (mesh.translucentIndexCount > 0) {
//$$                     mesh.forwardDepth = (mesh.originX + 8.0) * fx + (mesh.originZ + 8.0) * fz;
//$$                     translucentMeshes.add(mesh);
//$$                 }
//$$                 if (mesh.opaqueIndexCount <= 0) {
//$$                     continue;
//$$                 }
//$$                 pass.setUniform("ObliqueDraw", mesh.originBuffer);
//$$                 pass.setVertexBuffer(0, mesh.vertexBuffer.slice());
//$$                 pass.setIndexBuffer(mesh.indexBuffer, IndexType.INT);
//$$                 pass.drawIndexed(mesh.opaqueIndexCount, 1, 0, 0, 0);
//$$             }
//$$             if (!translucentMeshes.isEmpty()) {
//$$                 translucentMeshes.sort(NativeGpuObliqueBackend::compareTranslucentBackToFront);
//$$                 setPipeline(pass, translucentPipeline);
//$$                 for (final GpuMesh mesh : translucentMeshes) {
//$$                     pass.setUniform("ObliqueDraw", mesh.originBuffer);
//$$                     pass.setVertexBuffer(0, mesh.vertexBuffer.slice());
//$$                     pass.setIndexBuffer(mesh.indexBuffer, IndexType.INT);
//$$                     pass.drawIndexed(
//$$                         mesh.translucentIndexCount, 1, mesh.translucentOffset, 0, 0
//$$                     );
//$$                 }
//$$             }
//$$         }
//$$
//$$         ObliqueComposite.draw(
//$$             request.matrices(),
//$$             colorView,
//$$             request.viewportWidth(),
//$$             request.viewportHeight()
//$$         );
//$$
//$$         final int visibleCount = activeMeshes.size();
//$$         this.lastStats = new FrameStats(
//$$             activePreset,
//$$             displayShadowSlot,
//$$             tickAccelLocked,
//$$             lod,
//$$             visibleCount,
//$$             shadowsEnabled ? visibleCount : 0
//$$         );
//$$     }
//$$
//$$     private static int compareTranslucentBackToFront(final GpuMesh a, final GpuMesh b) {
//$$         final int cmp = Double.compare(b.forwardDepth, a.forwardDepth);
//$$         if (cmp != 0) {
//$$             return cmp;
//$$         }
//$$         final int cx = Float.compare(a.originX, b.originX);
//$$         return cx != 0 ? cx : Float.compare(a.originZ, b.originZ);
//$$     }
//$$
//$$     private static int[] targetPixelDimensions(
//$$         final int viewportWidth,
//$$         final int viewportHeight,
//$$         final Minecraft client
//$$     ) {
//$$         if (client != null && client.getWindow() != null) {
//$$             final var window = client.getWindow();
//$$             if (viewportWidth == window.getGuiScaledWidth()
//$$                 && viewportHeight == window.getGuiScaledHeight()
//$$                 && window.getWidth() > 0
//$$                 && window.getHeight() > 0) {
//$$                 return new int[] { window.getWidth(), window.getHeight() };
//$$             }
//$$             final double scale = Math.max(1.0, window.getGuiScale());
//$$             return new int[] {
//$$                 Math.max(1, (int) Math.round(viewportWidth * scale)),
//$$                 Math.max(1, (int) Math.round(viewportHeight * scale))
//$$             };
//$$         }
//$$         return new int[] { Math.max(1, viewportWidth), Math.max(1, viewportHeight) };
//$$     }
//$$
//$$     private void ensureTarget(final int widthPx, final int heightPx) {
//$$         if (colorTexture != null
//$$             && colorView != null
//$$             && depthTexture != null
//$$             && depthView != null
//$$             && targetWidthPx == widthPx
//$$             && targetHeightPx == heightPx) {
//$$             return;
//$$         }
//$$         releaseTargetQuietly();
//$$         GpuTexture newColor = null;
//$$         GpuTextureView newColorView = null;
//$$         GpuTexture newDepth = null;
//$$         GpuTextureView newDepthView = null;
//$$         try {
//$$             newColor = device.createTexture(
//$$                 () -> "Conflux oblique color",
//$$                 GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING,
//$$                 GpuFormat.RGBA8_UNORM,
//$$                 widthPx,
//$$                 heightPx,
//$$                 1,
//$$                 1
//$$             );
//$$             newColorView = device.createTextureView(newColor);
//$$             newDepth = device.createTexture(
//$$                 () -> "Conflux oblique depth",
//$$                 GpuTexture.USAGE_RENDER_ATTACHMENT,
//$$                 GpuFormat.D32_FLOAT,
//$$                 widthPx,
//$$                 heightPx,
//$$                 1,
//$$                 1
//$$             );
//$$             newDepthView = device.createTextureView(newDepth);
//$$         } catch (final RuntimeException | Error error) {
//$$             closeQuietly(newDepthView);
//$$             closeQuietly(newDepth);
//$$             closeQuietly(newColorView);
//$$             closeQuietly(newColor);
//$$             throw error;
//$$         }
//$$         colorTexture = newColor;
//$$         colorView = newColorView;
//$$         depthTexture = newDepth;
//$$         depthView = newDepthView;
//$$         targetWidthPx = widthPx;
//$$         targetHeightPx = heightPx;
//$$     }
//$$
//$$     private void releaseTargetQuietly() {
//$$         closeQuietly(depthView);
//$$         depthView = null;
//$$         closeQuietly(colorView);
//$$         colorView = null;
//$$         closeQuietly(depthTexture);
//$$         depthTexture = null;
//$$         closeQuietly(colorTexture);
//$$         colorTexture = null;
//$$         targetWidthPx = 0;
//$$         targetHeightPx = 0;
//$$     }
//$$
//$$     private GpuMesh uploadMesh(
//$$         final ObliqueMeshFeed.MeshEntry entry,
//$$         final int serial
//$$     ) {
//$$         final ChunkMeshData data = entry.data();
//$$         final int vertexBytes = data.vertexCount() * MeshVertexFormat.VERTEX_BYTES;
//$$         final int indexBytes = data.indexCount() * MeshVertexFormat.INDEX_BYTES;
//$$         GpuBuffer vertexBuffer = null;
//$$         GpuBuffer indexBuffer = null;
//$$         GpuBuffer originBuffer = null;
//$$         try {
//$$             vertexBuffer = device.createBuffer(
//$$                 () -> "Conflux oblique vertices",
//$$                 GpuBuffer.USAGE_VERTEX,
//$$                 copyDirect(data.vertexBuffer(), vertexBytes)
//$$             );
//$$             indexBuffer = device.createBuffer(
//$$                 () -> "Conflux oblique indices",
//$$                 GpuBuffer.USAGE_INDEX,
//$$                 copyDirect(data.indexBuffer(), indexBytes)
//$$             );
//$$             originBuffer = device.createBuffer(
//$$                 () -> "Conflux oblique draw",
//$$                 GpuBuffer.USAGE_UNIFORM,
//$$                 originBytes(entry.originX(), entry.originY(), entry.originZ())
//$$             );
//$$             return new GpuMesh(
//$$                 entry.revision(),
//$$                 data,
//$$                 vertexBuffer,
//$$                 indexBuffer,
//$$                 originBuffer,
//$$                 entry.originX(),
//$$                 entry.originZ(),
//$$                 data.minY(),
//$$                 data.maxY(),
//$$                 data.opaqueIndexCount(),
//$$                 data.translucentIndexCount(),
//$$                 data.opaqueIndexCount(),
//$$                 vertexBytes + indexBytes + ObliqueUniforms.DRAW_UBO_BYTES,
//$$                 serial
//$$             );
//$$         } catch (final RuntimeException | Error error) {
//$$             closeQuietly(originBuffer);
//$$             closeQuietly(indexBuffer);
//$$             closeQuietly(vertexBuffer);
//$$             throw error;
//$$         }
//$$     }
//$$
//$$     private static ByteBuffer copyDirect(final ByteBuffer source, final int byteCount) {
//$$         final ByteBuffer destination = ByteBuffer
//$$             .allocateDirect(byteCount)
//$$             .order(ByteOrder.LITTLE_ENDIAN);
//$$         final ByteBuffer copy = source.duplicate();
//$$         copy.position(0);
//$$         copy.limit(byteCount);
//$$         destination.put(copy);
//$$         destination.flip();
//$$         return destination;
//$$     }
//$$
//$$     private static ByteBuffer originBytes(
//$$         final float originX,
//$$         final float originY,
//$$         final float originZ
//$$     ) {
//$$         final ByteBuffer packed = ObliqueUniforms.newDrawBuffer();
//$$         ObliqueUniforms.packDraw(packed, originX, originY, originZ);
//$$         return copyDirect(packed, ObliqueUniforms.DRAW_UBO_BYTES);
//$$     }
//$$
//$$     private void evictMeshCache(final int serial) {
//$$         if (meshCacheBytes <= MESH_CACHE_CAP_BYTES) {
//$$             return;
//$$         }
//$$         final Iterator<Map.Entry<ChunkMeshKey, GpuMesh>> iterator =
//$$             meshes.entrySet().iterator();
//$$         while (meshCacheBytes > MESH_CACHE_CAP_BYTES && iterator.hasNext()) {
//$$             final GpuMesh mesh = iterator.next().getValue();
//$$             if (mesh.lastFrame == serial) {
//$$                 continue;
//$$             }
//$$             iterator.remove();
//$$             meshCacheBytes -= mesh.byteSize;
//$$             mesh.closeQuietly();
//$$         }
//$$     }
//$$
//$$     private void clearMeshesQuietly() {
//$$         final Iterator<Map.Entry<ChunkMeshKey, GpuMesh>> iterator =
//$$             meshes.entrySet().iterator();
//$$         while (iterator.hasNext()) {
//$$             final GpuMesh mesh = iterator.next().getValue();
//$$             iterator.remove();
//$$             mesh.closeQuietly();
//$$         }
//$$         meshCacheBytes = 0L;
//$$     }
//$$
//$$     private void releaseAllQuietly() {
//$$         if (released) {
//$$             return;
//$$         }
//$$         released = true;
//$$         operational = false;
//$$         closed = true;
//$$         pendingClose = false;
//$$         pendingMeshClear = false;
//$$         try {
//$$             clearMeshesQuietly();
//$$         } catch (final Throwable ignored) {
//$$         }
//$$         closeQuietly(shadowView);
//$$         shadowView = null;
//$$         closeQuietly(dummyView);
//$$         dummyView = null;
//$$         closeQuietly(colorView);
//$$         colorView = null;
//$$         closeQuietly(depthView);
//$$         depthView = null;
//$$         closeQuietly(shadowTexture);
//$$         shadowTexture = null;
//$$         closeQuietly(dummyDepth);
//$$         dummyDepth = null;
//$$         closeQuietly(colorTexture);
//$$         colorTexture = null;
//$$         closeQuietly(depthTexture);
//$$         depthTexture = null;
//$$         closeQuietly(frameBuffer);
//$$         frameBuffer = null;
//$$         closeQuietly(shadowFrameBuffer);
//$$         shadowFrameBuffer = null;
//$$         closeQuietly(shadowSampler);
//$$         shadowSampler = null;
//$$         targetWidthPx = 0;
//$$         targetHeightPx = 0;
//$$     }
//$$
//$$     private static void closeQuietly(final AutoCloseable resource) {
//$$         if (resource == null) {
//$$             return;
//$$         }
//$$         try {
//$$             resource.close();
//$$         } catch (final Throwable ignored) {
//$$         }
//$$     }
//$$
//#if MC>=260400
//$$     private RenderPass createShadowPass(final CommandEncoder encoder) {
//$$         final RenderPassDescriptor.Builder builder =
//$$             RenderPassDescriptor.builder(RenderPassLayouts.DEPTH_ONLY);
//$$         builder.withAttachment(shadowView, 1.0f);
//$$         return encoder.createRenderPass(builder.build());
//$$     }
//$$
//$$     private RenderPass createScenePass(final CommandEncoder encoder) {
//$$         final RenderPassDescriptor.Builder builder =
//$$             RenderPassDescriptor.builder(RenderPassLayouts.COLOR_DEPTH);
//$$         builder.withAttachment(colorView);
//$$         builder.withAttachment(depthView);
//$$         return encoder.createRenderPass(builder.build());
//$$     }
//#elseif MC>=260300
//$$     private RenderPass createShadowPass(final CommandEncoder encoder) {
//$$         return encoder.createRenderPass(
//$$             RenderPassDescriptor.builder(() -> "Conflux oblique shadow")
//$$                 .withUnusedColorAttachment()
//$$                 .withDepthAttachment(shadowView)
//$$                 .build()
//$$         );
//$$     }
//$$
//$$     private RenderPass createScenePass(final CommandEncoder encoder) {
//$$         return encoder.createRenderPass(
//$$             RenderPassDescriptor.builder(() -> "Conflux oblique scene")
//$$                 .withColorAttachment(colorView)
//$$                 .withDepthAttachment(depthView)
//$$                 .build()
//$$         );
//$$     }
//#else
//$$     private RenderPass createShadowPass(final CommandEncoder encoder) {
//$$         return encoder.createRenderPass(
//$$             RenderPassDescriptor.create(() -> "Conflux oblique shadow")
//$$                 .withUnusedColorAttachment()
//$$                 .withDepthAttachment(shadowView)
//$$         );
//$$     }
//$$
//$$     private RenderPass createScenePass(final CommandEncoder encoder) {
//$$         return encoder.createRenderPass(
//$$             RenderPassDescriptor.create(() -> "Conflux oblique scene")
//$$                 .withColorAttachment(colorView)
//$$                 .withDepthAttachment(depthView)
//$$         );
//$$     }
//#endif
//$$
//#if MC>=260400
//$$     private static void setPipeline(
//$$         final RenderPass pass,
//$$         final RenderPipeline pipeline
//$$     ) {
//$$         pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline, pass.activeSubpass()));
//$$     }
//$$
//$$     private static void bindShadow(
//$$         final RenderPass pass,
//$$         final GpuTextureView view,
//$$         final GpuSampler sampler
//$$     ) {
//$$         pass.setUniform("ShadowMap", view, sampler);
//$$     }
//#elseif MC>=260300
//$$     private static void setPipeline(
//$$         final RenderPass pass,
//$$         final RenderPipeline pipeline
//$$     ) {
//$$         pass.setPipeline(RenderSystem.fallbackPipelineCache.get(pipeline));
//$$     }
//$$
//$$     private static void bindShadow(
//$$         final RenderPass pass,
//$$         final GpuTextureView view,
//$$         final GpuSampler sampler
//$$     ) {
//$$         pass.setUniform("ShadowMap", view, sampler);
//$$     }
//#else
//$$     private static void setPipeline(
//$$         final RenderPass pass,
//$$         final RenderPipeline pipeline
//$$     ) {
//$$         pass.setPipeline(pipeline);
//$$     }
//$$
//$$     private static void bindShadow(
//$$         final RenderPass pass,
//$$         final GpuTextureView view,
//$$         final GpuSampler sampler
//$$     ) {
//$$         pass.bindTexture("ShadowMap", view, sampler);
//$$     }
//#endif
//$$
//$$     private static final class GpuMesh {
//$$         final long revision;
//$$         final ChunkMeshData data;
//$$         final GpuBuffer vertexBuffer;
//$$         final GpuBuffer indexBuffer;
//$$         final GpuBuffer originBuffer;
//$$         final float originX;
//$$         final float originZ;
//$$         final int minY;
//$$         final int maxY;
//$$         final int opaqueIndexCount;
//$$         final int translucentIndexCount;
//$$         final int translucentOffset;
//$$         final long byteSize;
//$$         int lastFrame;
//$$         double forwardDepth;
//$$         boolean closed;
//$$
//$$         GpuMesh(
//$$             final long revision,
//$$             final ChunkMeshData data,
//$$             final GpuBuffer vertexBuffer,
//$$             final GpuBuffer indexBuffer,
//$$             final GpuBuffer originBuffer,
//$$             final float originX,
//$$             final float originZ,
//$$             final int minY,
//$$             final int maxY,
//$$             final int opaqueIndexCount,
//$$             final int translucentIndexCount,
//$$             final int translucentOffset,
//$$             final long byteSize,
//$$             final int lastFrame
//$$         ) {
//$$             this.revision = revision;
//$$             this.data = data;
//$$             this.vertexBuffer = vertexBuffer;
//$$             this.indexBuffer = indexBuffer;
//$$             this.originBuffer = originBuffer;
//$$             this.originX = originX;
//$$             this.originZ = originZ;
//$$             this.minY = minY;
//$$             this.maxY = maxY;
//$$             this.opaqueIndexCount = opaqueIndexCount;
//$$             this.translucentIndexCount = translucentIndexCount;
//$$             this.translucentOffset = translucentOffset;
//$$             this.byteSize = byteSize;
//$$             this.lastFrame = lastFrame;
//$$         }
//$$
//$$         void closeQuietly() {
//$$             if (closed) {
//$$                 return;
//$$             }
//$$             closed = true;
//$$             NativeGpuObliqueBackend.closeQuietly(originBuffer);
//$$             NativeGpuObliqueBackend.closeQuietly(indexBuffer);
//$$             NativeGpuObliqueBackend.closeQuietly(vertexBuffer);
//$$         }
//$$     }
//$$ }
//#endif
