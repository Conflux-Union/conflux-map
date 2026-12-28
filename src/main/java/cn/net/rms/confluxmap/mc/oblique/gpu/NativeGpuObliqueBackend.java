package cn.net.rms.confluxmap.mc.oblique.gpu;

//#if MC>=260200
//$$ import cn.net.rms.confluxmap.compat.Ids;
//$$ import cn.net.rms.confluxmap.core.config.ConfluxConfig;
//$$ import cn.net.rms.confluxmap.core.model.DimensionId;
//$$ import cn.net.rms.confluxmap.core.model.MapLayer;
//$$ import cn.net.rms.confluxmap.core.oblique.ContinuousSun;
//$$ import cn.net.rms.confluxmap.core.oblique.DaylightAtmosphere;
//$$ import cn.net.rms.confluxmap.core.oblique.FreeOrbitCamera;
//$$ import cn.net.rms.confluxmap.core.oblique.FreeOrbitProjection;
//$$ import cn.net.rms.confluxmap.core.oblique.ObliqueColumnSource;
//$$ import cn.net.rms.confluxmap.core.oblique.ObliqueHeightfieldField;
//$$ import cn.net.rms.confluxmap.core.oblique.ObliqueMeshFeed;
//$$ import cn.net.rms.confluxmap.core.oblique.ObliqueShadowMath;
//$$ import cn.net.rms.confluxmap.core.oblique.ObliqueTileService;
//$$ import cn.net.rms.confluxmap.core.oblique.ObliqueUniforms;
//$$ import cn.net.rms.confluxmap.core.oblique.TickAccelerationLock;
//$$ import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshData;
//$$ import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshKey;
//$$ import cn.net.rms.confluxmap.core.oblique.mesh.MeshVertexFormat;
//$$ import cn.net.rms.confluxmap.mc.oblique.CpuObliqueBackend;
//$$ import cn.net.rms.confluxmap.mc.oblique.ObliqueRenderBackend;
//$$ import cn.net.rms.confluxmap.mc.oblique.ObliqueRenderRequest;
//$$ import cn.net.rms.confluxmap.mc.render.MutableTexture;
//$$ import cn.net.rms.confluxmap.mc.snapshot.McChunkShellExtractor;
//$$ import com.mojang.blaze3d.systems.RenderSystem;
//$$ import java.nio.ByteBuffer;
//$$ import java.nio.ByteOrder;
//$$ import java.util.ArrayList;
//$$ import java.util.Arrays;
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
//$$  * target; at near zoom ({@code lod == 0}) renders full-screen LOD0 shadow, Early-Z opaque,
//$$  * cutout, and translucent water passes, and at mid/far zoom ({@code lod > 0}, replacing legacy
//$$  * LOD 1-4 coarse meshes) switches to full-screen GPU Heightfield DDA raymarching through
//$$  * {@code CommandEncoder}/{@code RenderPass}, then composites the offscreen color view onto
//$$  * the GUI through {@link ObliqueComposite}. All GPU resources are render-thread owned;
//$$  * planner resets and closes requested from other threads are deferred safely.
//$$  */
//$$ public final class NativeGpuObliqueBackend implements ObliqueRenderBackend {
//$$     private static final String BACKEND_ID = "native-gpu";
//$$     private static final int SHADOW_SIZE = 2048;
//$$     private static final int MAX_DDA_TARGET_EDGE_PX = 1920;
//$$     private static final float FOG_DENSITY = 0.35f;
//$$     private static final int MIN_WORLD_Y = -64;
//$$     private static final int MAX_WORLD_Y = 320;
//$$     private static final long MESH_CACHE_CAP_BYTES = 192L * 1024L * 1024L;
//$$     private static final int MAX_UPLOADS_PER_FRAME = 128;
//$$     private static final String SHADER_ID = "core/oblique_terrain";
//$$     private static final String OPAQUE_FRAGMENT_SHADER_ID = "core/oblique_terrain_opaque";
//$$     private static final String SHADOW_OPAQUE_SHADER_ID = "core/oblique_shadow_opaque";
//$$     private static final String SHADOW_CUTOUT_SHADER_ID = "core/oblique_shadow_cutout";
//$$     private static final String HEIGHTFIELD_SHADER_ID = "core/oblique_heightfield";
//$$
//$$     private static final RenderPipeline OPAQUE_PIPELINE = buildTerrainPipeline(false, false);
//$$     private static final RenderPipeline CUTOUT_PIPELINE = buildTerrainPipeline(false, true);
//$$     private static final RenderPipeline TRANSLUCENT_PIPELINE = buildTerrainPipeline(true, false);
//$$     private static final RenderPipeline SHADOW_OPAQUE_PIPELINE = buildShadowPipeline(false);
//$$     private static final RenderPipeline SHADOW_CUTOUT_PIPELINE = buildShadowPipeline(true);
//$$     private static final RenderPipeline HEIGHTFIELD_PIPELINE = buildHeightfieldPipeline();
//$$
//$$     private final float[] shadowDepthSpanScratch = new float[1];
//$$     private final List<ObliqueMeshFeed.MeshEntry> entriesScratch = new ArrayList<>(256);
//$$     private final List<GpuMesh> activeMeshesScratch = new ArrayList<>(256);
//$$     private final List<GpuMesh> cutoutMeshesScratch = new ArrayList<>(128);
//$$     private final List<GpuMesh> translucentMeshesScratch = new ArrayList<>(128);
//$$
//$$     private final ByteBuffer frameBytes = ByteBuffer
//$$         .allocateDirect(ObliqueUniforms.FRAME_UBO_BYTES)
//$$         .order(ByteOrder.LITTLE_ENDIAN);
//$$     private final ByteBuffer heightfieldBytes = ByteBuffer
//$$         .allocateDirect(ObliqueHeightfieldField.UNIFORM_BYTES)
//$$         .order(ByteOrder.LITTLE_ENDIAN);
//$$     private final ByteBuffer originStagingBytes = ByteBuffer
//$$         .allocateDirect(ObliqueUniforms.DRAW_UBO_BYTES)
//$$         .order(ByteOrder.LITTLE_ENDIAN);
//$$     private ByteBuffer uploadStagingBytes = ByteBuffer
//$$         .allocateDirect(64 * 1024)
//$$         .order(ByteOrder.LITTLE_ENDIAN);
//$$     private final Map<ChunkMeshKey, GpuMesh> meshes =
//$$         new LinkedHashMap<>(64, 0.75f, true);
//$$     private final ObliqueHeightfieldField heightfield = new ObliqueHeightfieldField();
//$$     private long heightfieldInvalidationCursor = -1L;
//$$
//$$     private GpuDevice device;
//$$     private GpuSampler shadowSampler;
//$$     private boolean ownsShadowSampler;
//$$     private GpuBuffer frameBuffer;
//$$     private GpuBuffer heightfieldUniformBuffer;
//$$     private GpuBuffer heightfieldVertexBuffer;
//$$     private GpuBuffer heightfieldIndexBuffer;
//$$     private MutableTexture heightfieldHeightTexture;
//$$     private MutableTexture heightfieldColorTexture;
//$$     private GpuTexture shadowTexture;
//$$     private GpuTextureView shadowView;
//#if MC<260400
//$$     private GpuTexture shadowColorTexture;
//$$     private GpuTextureView shadowColorView;
//#endif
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
//$$     private final long startNanos = System.nanoTime();
//$$     private boolean asyncBuildsPaused;
//$$     private boolean shadowMapValid;
//$$     private long cachedShadowFingerprint;
//$$     private final float[] cachedLightViewProj = new float[16];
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
//$$         precompilePipelines(
//$$             gpuDevice,
//$$             OPAQUE_PIPELINE,
//$$             CUTOUT_PIPELINE,
//$$             TRANSLUCENT_PIPELINE,
//$$             SHADOW_OPAQUE_PIPELINE,
//$$             SHADOW_CUTOUT_PIPELINE,
//$$             HEIGHTFIELD_PIPELINE
//$$         );
//$$
//$$         initShadowSampler(gpuDevice);
//$$         this.frameBuffer = gpuDevice.createBuffer(
//$$             () -> "Conflux oblique frame",
//$$             GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST,
//$$             ObliqueUniforms.FRAME_UBO_BYTES
//$$         );
//$$         this.heightfieldUniformBuffer = gpuDevice.createBuffer(
//$$             () -> "Conflux oblique heightfield",
//$$             GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST,
//$$             ObliqueHeightfieldField.UNIFORM_BYTES
//$$         );
//$$         final ByteBuffer triVerts = ByteBuffer.allocateDirect(9 * Float.BYTES)
//$$             .order(ByteOrder.LITTLE_ENDIAN);
//$$         triVerts.putFloat(-1.0f).putFloat(-1.0f).putFloat(0.0f);
//$$         triVerts.putFloat(3.0f).putFloat(-1.0f).putFloat(0.0f);
//$$         triVerts.putFloat(-1.0f).putFloat(3.0f).putFloat(0.0f);
//$$         triVerts.flip();
//$$         this.heightfieldVertexBuffer = gpuDevice.createBuffer(
//$$             () -> "Conflux oblique heightfield vertices",
//$$             GpuBuffer.USAGE_VERTEX,
//$$             triVerts
//$$         );
//$$         final ByteBuffer triIndices = ByteBuffer.allocateDirect(3 * Integer.BYTES)
//$$             .order(ByteOrder.LITTLE_ENDIAN);
//$$         triIndices.putInt(0).putInt(1).putInt(2).flip();
//$$         this.heightfieldIndexBuffer = gpuDevice.createBuffer(
//$$             () -> "Conflux oblique heightfield indices",
//$$             GpuBuffer.USAGE_INDEX,
//$$             triIndices
//$$         );
//$$         this.heightfieldHeightTexture = new MutableTexture(
//$$             "Conflux oblique heightfield height",
//$$             ObliqueHeightfieldField.GRID_SIZE,
//$$             ObliqueHeightfieldField.HEIGHT_ATLAS_HEIGHT
//$$         );
//$$         this.heightfieldColorTexture = new MutableTexture(
//$$             "Conflux oblique heightfield color",
//$$             ObliqueHeightfieldField.GRID_SIZE,
//$$             ObliqueHeightfieldField.GRID_SIZE
//$$         );
//$$
//$$         this.shadowTexture = gpuDevice.createTexture(
//$$             () -> "Conflux oblique shadow",
//$$             GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST,
//$$             GpuFormat.D32_FLOAT,
//$$             shadowSize,
//$$             shadowSize,
//$$             1,
//$$             1
//$$         );
//$$         this.shadowView = gpuDevice.createTextureView(shadowTexture);
//#if MC<260400
//$$         // 26.2/26.3 RenderPassDescriptor requires a real color attachment (withUnusedColorAttachment
//$$         // inserts null and triggers getFirst().textureView() NPE in createRenderPass).
//$$         this.shadowColorTexture = gpuDevice.createTexture(
//$$             () -> "Conflux oblique shadow color",
//$$             GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_DST,
//$$             GpuFormat.RGBA8_UNORM,
//$$             shadowSize,
//$$             shadowSize,
//$$             1,
//$$             1
//$$         );
//$$         this.shadowColorView = gpuDevice.createTextureView(shadowColorTexture);
//#endif
//$$         this.dummyDepth = gpuDevice.createTexture(
//$$             () -> "Conflux oblique dummy depth",
//$$             GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST,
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
//$$         final RenderPipeline cutout,
//$$         final RenderPipeline translucent,
//$$         final RenderPipeline shadowOpaque,
//$$         final RenderPipeline shadowCutout,
//$$         final RenderPipeline heightfield
//$$     ) {
//#if MC>=260400
//$$         RenderSystem.getCompiledPipeline(opaque, RenderPassLayouts.COLOR_DEPTH.subpass(0));
//$$         RenderSystem.getCompiledPipeline(cutout, RenderPassLayouts.COLOR_DEPTH.subpass(0));
//$$         RenderSystem.getCompiledPipeline(translucent, RenderPassLayouts.COLOR_DEPTH.subpass(0));
//$$         RenderSystem.getCompiledPipeline(shadowOpaque, RenderPassLayouts.DEPTH_ONLY.subpass(0));
//$$         RenderSystem.getCompiledPipeline(shadowCutout, RenderPassLayouts.DEPTH_ONLY.subpass(0));
//$$         RenderSystem.getCompiledPipeline(heightfield, RenderPassLayouts.COLOR_DEPTH.subpass(0));
//#elseif MC>=260300
//$$         RenderSystem.fallbackPipelineCache.get(opaque);
//$$         RenderSystem.fallbackPipelineCache.get(cutout);
//$$         RenderSystem.fallbackPipelineCache.get(translucent);
//$$         RenderSystem.fallbackPipelineCache.get(shadowOpaque);
//$$         RenderSystem.fallbackPipelineCache.get(shadowCutout);
//$$         RenderSystem.fallbackPipelineCache.get(heightfield);
//#else
//$$         device.precompilePipeline(opaque);
//$$         device.precompilePipeline(cutout);
//$$         device.precompilePipeline(translucent);
//$$         device.precompilePipeline(shadowOpaque);
//$$         device.precompilePipeline(shadowCutout);
//$$         device.precompilePipeline(heightfield);
//#endif
//$$     }
//$$
//$$     private void initShadowSampler(final GpuDevice device) {
//$$         try {
//$$             this.shadowSampler = device.createSampler(
//$$                 AddressMode.CLAMP_TO_EDGE,
//$$                 AddressMode.CLAMP_TO_EDGE,
//$$                 FilterMode.NEAREST,
//$$                 FilterMode.NEAREST,
//$$                 1,
//$$                 OptionalDouble.empty()
//$$             );
//$$             this.ownsShadowSampler = true;
//$$         } catch (final RuntimeException firstError) {
//$$             try {
//$$                 this.shadowSampler = RenderSystem.getSamplerCache().getSampler(
//$$                     AddressMode.CLAMP_TO_EDGE,
//$$                     AddressMode.CLAMP_TO_EDGE,
//$$                     FilterMode.NEAREST,
//$$                     FilterMode.NEAREST,
//$$                     false
//$$                 );
//$$                 this.ownsShadowSampler = false;
//$$             } catch (final RuntimeException secondError) {
//$$                 firstError.addSuppressed(secondError);
//$$                 throw firstError;
//$$             }
//$$         }
//$$     }
//$$
//$$     private static RenderPipeline buildTerrainPipeline(
//$$         final boolean translucent,
//$$         final boolean cutout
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
//$$         final String fragId = (!translucent && !cutout) ? OPAQUE_FRAGMENT_SHADER_ID : SHADER_ID;
//$$         final String suffix = translucent ? "translucent" : (cutout ? "cutout" : "opaque");
//$$         final RenderPipeline.Builder builder = RenderPipeline.builder()
//$$             .withLocation("pipeline/confluxmap_oblique_" + suffix)
//$$             .withVertexShader(Ids.of("confluxmap", SHADER_ID))
//$$             .withFragmentShader(Ids.of("confluxmap", fragId))
//$$             .withBindGroupLayout(layout)
//$$             .withPolygonMode(PolygonMode.FILL)
//$$             .withCull(true)
//$$             .withDepthStencilState(new DepthStencilState(CompareOp.LESS_THAN_OR_EQUAL, !translucent))
//$$             .withVertexBinding(0, vertexFormat())
//$$             .withPrimitiveTopology(PrimitiveTopology.TRIANGLES);
//#if MC>=260400
//$$         builder.withColorTargetState(new ColorTargetState(
//$$             translucent ? Optional.of(BlendFunction.TRANSLUCENT) : Optional.empty(),
//$$             ColorTargetState.WRITE_ALL
//$$         ));
//#else
//$$         builder.withColorTargetState(new ColorTargetState(
//$$             translucent ? Optional.of(BlendFunction.TRANSLUCENT) : Optional.empty(),
//$$             GpuFormat.RGBA8_UNORM,
//$$             ColorTargetState.WRITE_ALL
//$$         ));
//#endif
//$$         return builder.build();
//$$     }
//$$
//$$     private static RenderPipeline buildShadowPipeline(final boolean cutout) {
//$$         final BindGroupLayout layout = BindGroupLayout.builder()
//$$             .withUniform("ObliqueFrame", UniformType.UNIFORM_BUFFER)
//$$             .withUniform("ObliqueDraw", UniformType.UNIFORM_BUFFER)
//$$             .build();
//$$         final String shaderId = cutout ? SHADOW_CUTOUT_SHADER_ID : SHADOW_OPAQUE_SHADER_ID;
//$$         final RenderPipeline.Builder builder = RenderPipeline.builder()
//$$             .withLocation("pipeline/confluxmap_oblique_shadow_" + (cutout ? "cutout" : "opaque"))
//$$             .withVertexShader(Ids.of("confluxmap", shaderId))
//$$             .withFragmentShader(Ids.of("confluxmap", shaderId))
//$$             .withBindGroupLayout(layout)
//$$             .withPolygonMode(PolygonMode.FILL)
//$$             .withCull(false)
//$$             .withDepthStencilState(new DepthStencilState(CompareOp.LESS_THAN, true, 1.1f, 2.0f))
//$$             .withVertexBinding(0, vertexFormat())
//$$             .withPrimitiveTopology(PrimitiveTopology.TRIANGLES);
//#if MC<260400
//$$         // 26.2/26.3 shadow passes bind a matching dummy RGBA8 color attachment, so every pipeline
//$$         // declares one ColorTargetState to match the render pass color attachment count.
//$$         builder.withColorTargetState(new ColorTargetState(
//$$             Optional.empty(),
//$$             GpuFormat.RGBA8_UNORM,
//$$             ColorTargetState.WRITE_ALL
//$$         ));
//#endif
//$$         return builder.build();
//$$     }
//$$
//$$     private static RenderPipeline buildHeightfieldPipeline() {
//$$         final BindGroupLayout layout;
//#if MC>=260300
//$$         layout = BindGroupLayout.builder()
//$$             .withUniform("ObliqueFrame", UniformType.UNIFORM_BUFFER)
//$$             .withUniform("ObliqueHeightfield", UniformType.UNIFORM_BUFFER)
//$$             .withUniform("HeightTex", UniformType.COMBINED_IMAGE_SAMPLER)
//$$             .withUniform("ColorTex", UniformType.COMBINED_IMAGE_SAMPLER)
//$$             .build();
//#else
//$$         layout = BindGroupLayout.builder()
//$$             .withUniform("ObliqueFrame", UniformType.UNIFORM_BUFFER)
//$$             .withUniform("ObliqueHeightfield", UniformType.UNIFORM_BUFFER)
//$$             .withSampler("HeightTex")
//$$             .withSampler("ColorTex")
//$$             .build();
//#endif
//$$         final RenderPipeline.Builder builder = RenderPipeline.builder()
//$$             .withLocation("pipeline/confluxmap_oblique_heightfield")
//$$             .withVertexShader(Ids.of("confluxmap", HEIGHTFIELD_SHADER_ID))
//$$             .withFragmentShader(Ids.of("confluxmap", HEIGHTFIELD_SHADER_ID))
//$$             .withBindGroupLayout(layout)
//$$             .withPolygonMode(PolygonMode.FILL)
//$$             .withCull(false)
//$$             .withDepthStencilState(new DepthStencilState(CompareOp.LESS_THAN_OR_EQUAL, false))
//$$             .withVertexBinding(0, heightfieldVertexFormat())
//$$             .withPrimitiveTopology(PrimitiveTopology.TRIANGLES);
//#if MC>=260400
//$$         builder.withColorTargetState(new ColorTargetState(
//$$             Optional.empty(),
//$$             ColorTargetState.WRITE_ALL
//$$         ));
//#else
//$$         builder.withColorTargetState(new ColorTargetState(
//$$             Optional.empty(),
//$$             GpuFormat.RGBA8_UNORM,
//$$             ColorTargetState.WRITE_ALL
//$$         ));
//#endif
//$$         return builder.build();
//$$     }
//$$
//$$     private static VertexFormat vertexFormat() {
//$$         // stepRate = 0 -> per-vertex input (stepRate = 1 would make the binding per-instance).
//$$         return VertexFormat.builder(0)
//$$             .addAttribute("Position", GpuFormat.RGB32_FLOAT)
//$$             .addAttribute("Packed", GpuFormat.R32_UINT)
//$$             .addAttribute("Color", GpuFormat.RGBA8_UNORM)
//$$             .build();
//$$     }
//$$
//$$     private static VertexFormat heightfieldVertexFormat() {
//$$         return VertexFormat.builder(0)
//$$             .addAttribute("Position", GpuFormat.RGB32_FLOAT)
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
//$$             throw new IllegalStateException("NativeGpuObliqueBackend is closed");
//$$         }
//$$         if (!operational || closed) {
//$$             throw new IllegalStateException("NativeGpuObliqueBackend is not operational");
//$$         }
//$$         if (request == null || !request.full3d() || request.freeOrbit() == null || request.meshFeed() == null) {
//$$             throw new IllegalArgumentException(
//$$                 "NativeGpuObliqueBackend requires a full-3D request"
//$$             );
//$$         }
//$$         if (request.viewportWidth() <= 0 || request.viewportHeight() <= 0) {
//$$             return;
//$$         }
//$$         try {
//$$             if (pendingMeshClear) {
//$$                 pendingMeshClear = false;
//$$                 clearMeshesQuietly();
//$$                 heightfield.clear();
//$$                 heightfieldInvalidationCursor = -1L;
//$$                 shadowMapValid = false;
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
//$$             heightfield.clear();
//$$             heightfieldInvalidationCursor = -1L;
//$$             shadowMapValid = false;
//$$         }
//$$         final FreeOrbitProjection freeOrbit = request.freeOrbit();
//$$         final FreeOrbitCamera camera = freeOrbit.camera();
//$$         final ConfluxConfig config = request.config();
//$$         final ObliqueTileService obliqueService = request.obliqueService();
//$$         final Minecraft client = Minecraft.getInstance();
//$$
//$$         final ObliqueMeshFeed meshFeed = request.meshFeed();
//$$         final int lod = ObliqueRenderBackend.selectGpuObliqueLod(
//$$             camera.blocksPerPixel(), config.mapQuality
//$$         );
//$$         final int terrainMinY = meshFeed.terrainMinY(MIN_WORLD_Y);
//$$         final int terrainMaxY = meshFeed.terrainMaxY(MAX_WORLD_Y);
//$$
//$$         final ClientLevel mcWorld = client != null ? client.level : null;
//$$         final long nowNanos = System.nanoTime();
//$$         final long nowMs = nowNanos / 1_000_000L;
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
//$$         final ObliqueColumnSource columnSource = meshFeed.columnSource();
//$$         final boolean useHeightfieldDda = columnSource != null
//$$             && heightfieldHeightTexture != null
//$$             && heightfieldColorTexture != null
//$$             && lod > 0;
//$$         final boolean useNearMeshes = !useHeightfieldDda;
//$$         if (useHeightfieldDda) {
//$$             heightfieldInvalidationCursor = meshFeed.syncHeightfieldInvalidations(
//$$                 heightfieldInvalidationCursor, heightfield
//$$             );
//$$             final boolean fadingTo2d = request.compositeOpacity() < 0.999f;
//$$             final int tileBudget = fadingTo2d
//$$                 ? 4
//$$                 : (!heightfield.hasValidData() ? 256 : ObliqueHeightfieldField.DEFAULT_TILES_PER_FRAME);
//$$             heightfield.update(
//$$                 columnSource,
//$$                 freeOrbit,
//$$                 terrainMinY,
//$$                 terrainMaxY,
//$$                 tileBudget,
//$$                 fadingTo2d
//$$             );
//$$         }
//$$
//$$         entriesScratch.clear();
//$$         final DimensionId dimension = request.session() != null && request.session().dimension() != null
//$$             ? request.session().dimension()
//$$             : DimensionId.OVERWORLD;
//$$         final MapLayer.Type layerType = request.baseLayer() != null && request.baseLayer().type() != null
//$$             ? request.baseLayer().type()
//$$             : MapLayer.Type.SURFACE;
//$$         if (useNearMeshes) {
//$$             asyncBuildsPaused = false;
//$$             meshFeed.collectVisible(
//$$                 dimension,
//$$                 layerType,
//$$                 freeOrbit,
//$$                 lod,
//$$                 terrainMinY,
//$$                 terrainMaxY,
//$$                 sessionToken,
//$$                 0,
//$$                 entriesScratch::add
//$$             );
//$$         } else if (!asyncBuildsPaused) {
//$$             meshFeed.pauseAsyncBuilds();
//$$             asyncBuildsPaused = true;
//$$         }
//$$         final boolean drawHeightfield = useHeightfieldDda && heightfield.hasValidData();
//$$
//$$         final int[] targetPixels = targetPixelDimensions(
//$$             request.viewportWidth(), request.viewportHeight(), client
//$$         );
//$$         final int maxTextureSize = Math.max(
//$$             1, device.getDeviceInfo().limits().maxTextureSize()
//$$         );
//$$         final int effectiveCap = drawHeightfield && entriesScratch.isEmpty()
//$$             ? Math.min(maxTextureSize, MAX_DDA_TARGET_EDGE_PX)
//$$             : maxTextureSize;
//$$         int targetWidth = targetPixels[0];
//$$         int targetHeight = targetPixels[1];
//$$         final int maxDim = Math.max(targetWidth, targetHeight);
//$$         if (maxDim > effectiveCap) {
//$$             final double shrink = effectiveCap / (double) maxDim;
//$$             targetWidth = Math.max(1, (int) Math.floor(targetWidth * shrink));
//$$             targetHeight = Math.max(1, (int) Math.floor(targetHeight * shrink));
//$$         }
//$$         ensureTarget(targetWidth, targetHeight);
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
//$$         final float timeSeconds = (float) (((nowNanos - startNanos) * 1e-9) % 3600.0);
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
//$$             shadowsEnabled,
//$$             timeSeconds,
//$$             63.0f,
//$$             (float) camera.blocksPerPixel()
//$$         );
//$$         if (drawHeightfield) {
//$$             heightfield.packUniforms(
//$$                 heightfieldBytes,
//$$                 camera,
//$$                 0.0f,
//$$                 (float) camera.centerX(),
//$$                 (float) camera.centerZ(),
//$$                 0.0f
//$$             );
//$$         }
//$$
//$$         final int serial = ++frameSerial;
//$$         activeMeshesScratch.clear();
//$$         int uploadsRemaining = MAX_UPLOADS_PER_FRAME;
//$$         for (int i = 0; i < entriesScratch.size(); i++) {
//$$             final ObliqueMeshFeed.MeshEntry entry = entriesScratch.get(i);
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
//$$                     || existing.vertexCount != data.vertexCount()
//$$                     || existing.indexCount != data.indexCount())) {
//$$                 if (!existing.closed && uploadsRemaining <= 0) {
//$$                     existing.lastFrame = serial;
//$$                     activeMeshesScratch.add(existing);
//$$                     continue;
//$$                 }
//$$                 meshes.remove(key);
//$$                 meshCacheBytes -= existing.byteSize;
//$$                 existing.closeQuietly();
//$$                 existing = null;
//$$             }
//$$             if (existing != null) {
//$$                 existing.lastFrame = serial;
//$$                 activeMeshesScratch.add(existing);
//$$             } else if (uploadsRemaining > 0) {
//$$                 uploadsRemaining--;
//$$                 final GpuMesh uploaded = uploadMesh(entry, serial);
//$$                 meshes.put(key, uploaded);
//$$                 meshCacheBytes += uploaded.byteSize;
//$$                 activeMeshesScratch.add(uploaded);
//$$             }
//$$         }
//$$         evictMeshCache(serial);
//$$
//$$         final boolean shadowPassActive = shadowsEnabled && !activeMeshesScratch.isEmpty();
//$$
//$$         if (drawHeightfield && heightfield.needsGpuUpload()) {
//$$             heightfieldHeightTexture.writeArgbPixelsAndUpload(
//$$                 heightfield.heightAtlasArgb(),
//$$                 ObliqueHeightfieldField.GRID_SIZE,
//$$                 ObliqueHeightfieldField.HEIGHT_ATLAS_HEIGHT
//$$             );
//$$             heightfieldColorTexture.writeArgbPixelsAndUpload(
//$$                 heightfield.colorAtlasArgb(),
//$$                 ObliqueHeightfieldField.GRID_SIZE,
//$$                 ObliqueHeightfieldField.GRID_SIZE
//$$             );
//$$             heightfield.markGpuUploaded();
//$$         }
//$$
//$$         final CommandEncoder encoder = device.createCommandEncoder();
//$$         frameBytes.position(0);
//$$         frameBytes.limit(ObliqueUniforms.FRAME_UBO_BYTES);
//$$         encoder.writeToBuffer(frameBuffer.slice(), frameBytes);
//$$         if (drawHeightfield) {
//$$             heightfieldBytes.position(0);
//$$             heightfieldBytes.limit(ObliqueHeightfieldField.UNIFORM_BYTES);
//$$             encoder.writeToBuffer(heightfieldUniformBuffer.slice(), heightfieldBytes);
//$$         }
//$$
//$$         final int background = request.backgroundColorArgb();
//$$         final float baseR = ((background >> 16) & 0xFF) / 255.0f;
//$$         final float baseG = ((background >> 8) & 0xFF) / 255.0f;
//$$         final float baseB = (background & 0xFF) / 255.0f;
//$$         final float horizonBlend = computeHorizonClearBlend(camera.pitchDeg());
//$$         final float skyTargetR = sun.zenithR() * 0.62f + sun.fogR() * 0.38f;
//$$         final float skyTargetG = sun.zenithG() * 0.62f + sun.fogG() * 0.38f;
//$$         final float skyTargetB = sun.zenithB() * 0.62f + sun.fogB() * 0.38f;
//$$         final float bgR = baseR + (skyTargetR - baseR) * horizonBlend;
//$$         final float bgG = baseG + (skyTargetG - baseG) * horizonBlend;
//$$         final float bgB = baseB + (skyTargetB - baseB) * horizonBlend;
//$$         encoder.clearColorAndDepthTextures(
//$$             colorTexture,
//$$             new Vector4f(bgR, bgG, bgB, 1.0f),
//$$             depthTexture,
//$$             1.0
//$$         );
//$$
//$$         if (shadowPassActive) {
//$$             final long shadowFingerprint = computeShadowFingerprint(activeMeshesScratch, lightViewProj);
//$$             final boolean needsShadowRedraw = !shadowMapValid
//$$                 || shadowFingerprint != cachedShadowFingerprint
//$$                 || !Arrays.equals(cachedLightViewProj, lightViewProj);
//$$             if (needsShadowRedraw) {
//$$                 encoder.clearDepthTexture(shadowTexture, 1.0);
//$$                 cutoutMeshesScratch.clear();
//$$                 try (RenderPass pass = createShadowPass(encoder)) {
//$$                     setPipeline(pass, SHADOW_OPAQUE_PIPELINE);
//$$                     pass.setUniform("ObliqueFrame", frameBuffer);
//$$                     for (int i = 0; i < activeMeshesScratch.size(); i++) {
//$$                         final GpuMesh mesh = activeMeshesScratch.get(i);
//$$                         if (mesh.opaqueIndexCount <= 0) {
//$$                             continue;
//$$                         }
//$$                         if (!ObliqueRenderBackend.intersectsClipFrustum(
//$$                             lightViewProj,
//$$                             mesh.originX, mesh.minY, mesh.originZ,
//$$                             mesh.originX + 16.0, mesh.maxY, mesh.originZ + 16.0
//$$                         )) {
//$$                             continue;
//$$                         }
//$$                         if (mesh.cutoutIndexCount > 0) {
//$$                             cutoutMeshesScratch.add(mesh);
//$$                         }
//$$                         if (mesh.solidOpaqueIndexCount <= 0) {
//$$                             continue;
//$$                         }
//$$                         pass.setUniform("ObliqueDraw", mesh.originBuffer);
//$$                         pass.setVertexBuffer(0, mesh.vertexBuffer.slice());
//$$                         pass.setIndexBuffer(mesh.indexBuffer, mesh.indexType);
//$$                         pass.drawIndexed(mesh.solidOpaqueIndexCount, 1, 0, 0, 0);
//$$                     }
//$$                     if (!cutoutMeshesScratch.isEmpty()) {
//$$                         setPipeline(pass, SHADOW_CUTOUT_PIPELINE);
//$$                         pass.setUniform("ObliqueFrame", frameBuffer);
//$$                         for (int i = 0; i < cutoutMeshesScratch.size(); i++) {
//$$                             final GpuMesh mesh = cutoutMeshesScratch.get(i);
//$$                             pass.setUniform("ObliqueDraw", mesh.originBuffer);
//$$                             pass.setVertexBuffer(0, mesh.vertexBuffer.slice());
//$$                             pass.setIndexBuffer(mesh.indexBuffer, mesh.indexType);
//$$                             pass.drawIndexed(
//$$                                 mesh.cutoutIndexCount, 1, mesh.solidOpaqueIndexCount, 0, 0
//$$                             );
//$$                         }
//$$                         cutoutMeshesScratch.clear();
//$$                     }
//$$                 }
//$$                 System.arraycopy(lightViewProj, 0, cachedLightViewProj, 0, 16);
//$$                 cachedShadowFingerprint = shadowFingerprint;
//$$                 shadowMapValid = true;
//$$             }
//$$         } else {
//$$             shadowMapValid = false;
//$$         }
//$$
//$$         cutoutMeshesScratch.clear();
//$$         translucentMeshesScratch.clear();
//$$         try (RenderPass pass = createScenePass(encoder)) {
//$$             if (!activeMeshesScratch.isEmpty()) {
//$$                 final double fx = camera.forward().x();
//$$                 final double fz = camera.forward().z();
//$$                 for (int i = 0; i < activeMeshesScratch.size(); i++) {
//$$                     final GpuMesh mesh = activeMeshesScratch.get(i);
//$$                     mesh.forwardDepth = (mesh.originX + 8.0) * fx + (mesh.originZ + 8.0) * fz;
//$$                 }
//$$                 // Front-to-back sort maximizes Early-Z hardware rejection for solid opaque terrain.
//$$                 activeMeshesScratch.sort(NativeGpuObliqueBackend::compareFrontToBack);
//$$
//$$                 // Sub-pass 1: Pure solid opaque terrain (Early-Z safe shader with zero discard).
//$$                 setPipeline(pass, OPAQUE_PIPELINE);
//$$                 pass.setUniform("ObliqueFrame", frameBuffer);
//$$                 bindShadow(
//$$                     pass, shadowPassActive ? shadowView : dummyView, shadowSampler
//$$                 );
//$$                 for (int i = 0; i < activeMeshesScratch.size(); i++) {
//$$                     final GpuMesh mesh = activeMeshesScratch.get(i);
//$$                     if (mesh.cutoutIndexCount > 0) {
//$$                         cutoutMeshesScratch.add(mesh);
//$$                     }
//$$                     if (mesh.translucentIndexCount > 0) {
//$$                         translucentMeshesScratch.add(mesh);
//$$                     }
//$$                     if (mesh.solidOpaqueIndexCount <= 0) {
//$$                         continue;
//$$                     }
//$$                     pass.setUniform("ObliqueDraw", mesh.originBuffer);
//$$                     pass.setVertexBuffer(0, mesh.vertexBuffer.slice());
//$$                     pass.setIndexBuffer(mesh.indexBuffer, mesh.indexType);
//$$                     pass.drawIndexed(mesh.solidOpaqueIndexCount, 1, 0, 0, 0);
//$$                 }
//$$
//$$                 // Sub-pass 2: Cutout foliage (alpha-tested silhouette shader).
//$$                 if (!cutoutMeshesScratch.isEmpty()) {
//$$                     setPipeline(pass, CUTOUT_PIPELINE);
//$$                     pass.setUniform("ObliqueFrame", frameBuffer);
//$$                     bindShadow(
//$$                         pass, shadowPassActive ? shadowView : dummyView, shadowSampler
//$$                     );
//$$                     for (int i = 0; i < cutoutMeshesScratch.size(); i++) {
//$$                         final GpuMesh mesh = cutoutMeshesScratch.get(i);
//$$                         pass.setUniform("ObliqueDraw", mesh.originBuffer);
//$$                         pass.setVertexBuffer(0, mesh.vertexBuffer.slice());
//$$                         pass.setIndexBuffer(mesh.indexBuffer, mesh.indexType);
//$$                         pass.drawIndexed(
//$$                             mesh.cutoutIndexCount, 1, mesh.solidOpaqueIndexCount, 0, 0
//$$                         );
//$$                     }
//$$                     cutoutMeshesScratch.clear();
//$$                 }
//$$             }
//$$             if (drawHeightfield) {
//$$                 final GpuTextureView hfHeightView = heightfieldHeightTexture.gpuTextureView();
//$$                 final GpuTextureView hfColorView = heightfieldColorTexture.gpuTextureView();
//$$                 if (hfHeightView != null && hfColorView != null) {
//$$                     setPipeline(pass, HEIGHTFIELD_PIPELINE);
//$$                     pass.setUniform("ObliqueFrame", frameBuffer);
//$$                     pass.setUniform("ObliqueHeightfield", heightfieldUniformBuffer);
//$$                     bindTexture(pass, "HeightTex", hfHeightView, shadowSampler);
//$$                     bindTexture(pass, "ColorTex", hfColorView, shadowSampler);
//$$                     pass.setVertexBuffer(0, heightfieldVertexBuffer.slice());
//$$                     pass.setIndexBuffer(heightfieldIndexBuffer, IndexType.INT);
//$$                     pass.drawIndexed(3, 1, 0, 0, 0);
//$$                 }
//$$             }
//$$             if (!translucentMeshesScratch.isEmpty()) {
//$$                 translucentMeshesScratch.sort(NativeGpuObliqueBackend::compareTranslucentBackToFront);
//$$                 setPipeline(pass, TRANSLUCENT_PIPELINE);
//$$                 pass.setUniform("ObliqueFrame", frameBuffer);
//$$                 bindShadow(
//$$                     pass, shadowPassActive ? shadowView : dummyView, shadowSampler
//$$                 );
//$$                 for (int i = 0; i < translucentMeshesScratch.size(); i++) {
//$$                     final GpuMesh mesh = translucentMeshesScratch.get(i);
//$$                     pass.setUniform("ObliqueDraw", mesh.originBuffer);
//$$                     pass.setVertexBuffer(0, mesh.vertexBuffer.slice());
//$$                     pass.setIndexBuffer(mesh.indexBuffer, mesh.indexType);
//$$                     pass.drawIndexed(
//$$                         mesh.translucentIndexCount, 1, mesh.translucentOffset, 0, 0
//$$                     );
//$$                 }
//$$                 translucentMeshesScratch.clear();
//$$             }
//$$         }
//$$
//$$         ObliqueComposite.draw(
//$$             request.matrices(),
//$$             colorView,
//$$             request.viewportWidth(),
//$$             request.viewportHeight(),
//$$             request.compositeOpacity()
//$$         );
//$$
//$$         final int visibleCount = activeMeshesScratch.size() + (drawHeightfield ? 1 : 0);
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
//$$     private static float computeHorizonClearBlend(final double pitchDeg) {
//$$         final double t = Math.max(0.0, Math.min(1.0, (55.0 - pitchDeg) / 37.0));
//$$         return (float) (t * t * (3.0 - 2.0 * t) * 0.58);
//$$     }
//$$
//$$     private long computeShadowFingerprint(final List<GpuMesh> drawList, final float[] lightViewProj) {
//$$         long h = 0x9E3779B97F4A7C15L ^ shadowSize;
//$$         for (int i = 0; i < drawList.size(); i++) {
//$$             final GpuMesh mesh = drawList.get(i);
//$$             if (mesh.opaqueIndexCount <= 0) {
//$$                 continue;
//$$             }
//$$             if (!ObliqueRenderBackend.intersectsClipFrustum(
//$$                 lightViewProj,
//$$                 mesh.originX, mesh.minY, mesh.originZ,
//$$                 mesh.originX + 16.0, mesh.maxY, mesh.originZ + 16.0
//$$             )) {
//$$                 continue;
//$$             }
//$$             long entryHash = mesh.revision * 0xBF58476D1CE4E5B9L;
//$$             entryHash ^= ((long) System.identityHashCode(mesh.vertexBuffer) << 32)
//$$                 ^ (mesh.opaqueIndexCount & 0xFFFFFFFFL);
//$$             entryHash ^= Float.floatToRawIntBits(mesh.originX) * 0x94D049BB133111EBL;
//$$             entryHash ^= Float.floatToRawIntBits(mesh.originZ) * 0x517CC1B727220A95L;
//$$             h += entryHash ^ (entryHash >>> 31);
//$$         }
//$$         return h;
//$$     }
//$$
//$$     private static int compareFrontToBack(final GpuMesh a, final GpuMesh b) {
//$$         final int cmp = Double.compare(a.forwardDepth, b.forwardDepth);
//$$         if (cmp != 0) {
//$$             return cmp;
//$$         }
//$$         final int cx = Float.compare(a.originX, b.originX);
//$$         return cx != 0 ? cx : Float.compare(a.originZ, b.originZ);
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
//$$             final com.mojang.blaze3d.platform.Window window = client.getWindow();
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
//$$                 GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST,
//$$                 GpuFormat.RGBA8_UNORM,
//$$                 widthPx,
//$$                 heightPx,
//$$                 1,
//$$                 1
//$$             );
//$$             newColorView = device.createTextureView(newColor);
//$$             newDepth = device.createTexture(
//$$                 () -> "Conflux oblique depth",
//$$                 GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_DST,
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
//$$         final int indexBytes = data.indexCount() * data.indexBytesPerElement();
//$$         final IndexType indexType = data.shortIndices() ? IndexType.SHORT : IndexType.INT;
//$$         GpuBuffer vertexBuffer = null;
//$$         GpuBuffer indexBuffer = null;
//$$         GpuBuffer originBuffer = null;
//$$         try {
//$$             vertexBuffer = device.createBuffer(
//$$                 () -> "Conflux oblique vertices",
//$$                 GpuBuffer.USAGE_VERTEX,
//$$                 stageUploadBytes(data.vertexBuffer(), vertexBytes)
//$$             );
//$$             indexBuffer = device.createBuffer(
//$$                 () -> "Conflux oblique indices",
//$$                 GpuBuffer.USAGE_INDEX,
//$$                 stageUploadBytes(data.indexBuffer(), indexBytes)
//$$             );
//$$             originBuffer = device.createBuffer(
//$$                 () -> "Conflux oblique draw",
//$$                 GpuBuffer.USAGE_UNIFORM,
//$$                 stageOriginBytes(entry.originX(), entry.originY(), entry.originZ())
//$$             );
//$$             return new GpuMesh(
//$$                 entry.revision(),
//$$                 data.vertexCount(),
//$$                 data.indexCount(),
//$$                 vertexBuffer,
//$$                 indexBuffer,
//$$                 originBuffer,
//$$                 entry.originX(),
//$$                 entry.originZ(),
//$$                 data.minY(),
//$$                 data.maxY(),
//$$                 data.solidOpaqueIndexCount(),
//$$                 data.cutoutIndexCount(),
//$$                 data.opaqueIndexCount(),
//$$                 data.translucentIndexCount(),
//$$                 data.opaqueIndexCount(),
//$$                 indexType,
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
//$$     private ByteBuffer stageUploadBytes(final ByteBuffer source, final int byteCount) {
//$$         if (uploadStagingBytes.capacity() < byteCount) {
//$$             int nextCap = Math.max(64 * 1024, uploadStagingBytes.capacity());
//$$             while (nextCap < byteCount) {
//$$                 nextCap <<= 1;
//$$             }
//$$             uploadStagingBytes = ByteBuffer
//$$                 .allocateDirect(nextCap)
//$$                 .order(ByteOrder.LITTLE_ENDIAN);
//$$         }
//$$         final ByteBuffer copy = source.duplicate();
//$$         copy.position(0);
//$$         copy.limit(byteCount);
//$$         uploadStagingBytes.clear();
//$$         uploadStagingBytes.put(copy);
//$$         uploadStagingBytes.flip();
//$$         return uploadStagingBytes;
//$$     }
//$$
//$$     private ByteBuffer stageOriginBytes(
//$$         final float originX,
//$$         final float originY,
//$$         final float originZ
//$$     ) {
//$$         originStagingBytes.clear();
//$$         ObliqueUniforms.packDraw(originStagingBytes, originX, originY, originZ);
//$$         originStagingBytes.position(0);
//$$         originStagingBytes.limit(ObliqueUniforms.DRAW_UBO_BYTES);
//$$         return originStagingBytes;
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
//$$         shadowMapValid = false;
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
//#if MC<260400
//$$         closeQuietly(shadowColorView);
//$$         shadowColorView = null;
//#endif
//$$         closeQuietly(dummyView);
//$$         dummyView = null;
//$$         closeQuietly(colorView);
//$$         colorView = null;
//$$         closeQuietly(depthView);
//$$         depthView = null;
//$$         closeQuietly(shadowTexture);
//$$         shadowTexture = null;
//#if MC<260400
//$$         closeQuietly(shadowColorTexture);
//$$         shadowColorTexture = null;
//#endif
//$$         closeQuietly(dummyDepth);
//$$         dummyDepth = null;
//$$         closeQuietly(colorTexture);
//$$         colorTexture = null;
//$$         closeQuietly(depthTexture);
//$$         depthTexture = null;
//$$         closeQuietly(frameBuffer);
//$$         frameBuffer = null;
//$$         closeQuietly(heightfieldUniformBuffer);
//$$         heightfieldUniformBuffer = null;
//$$         closeQuietly(heightfieldVertexBuffer);
//$$         heightfieldVertexBuffer = null;
//$$         closeQuietly(heightfieldIndexBuffer);
//$$         heightfieldIndexBuffer = null;
//$$         closeQuietly(heightfieldHeightTexture);
//$$         heightfieldHeightTexture = null;
//$$         closeQuietly(heightfieldColorTexture);
//$$         heightfieldColorTexture = null;
//$$         heightfield.clear();
//$$         heightfieldInvalidationCursor = -1L;
//$$         shadowMapValid = false;
//$$         asyncBuildsPaused = false;
//$$         if (ownsShadowSampler) {
//$$             closeQuietly(shadowSampler);
//$$             ownsShadowSampler = false;
//$$         }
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
//$$                 .withColorAttachment(shadowColorView)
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
//$$                 .withRenderArea(new RenderPass.RenderArea(0, 0, shadowSize, shadowSize))
//$$                 .withColorAttachment(shadowColorView)
//$$                 .withDepthAttachment(shadowView)
//$$         );
//$$     }
//$$
//$$     private RenderPass createScenePass(final CommandEncoder encoder) {
//$$         return encoder.createRenderPass(
//$$             RenderPassDescriptor.create(() -> "Conflux oblique scene")
//$$                 .withRenderArea(new RenderPass.RenderArea(0, 0, targetWidthPx, targetHeightPx))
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
//$$         bindTexture(pass, "ShadowMap", view, sampler);
//$$     }
//$$
//$$     private static void bindTexture(
//$$         final RenderPass pass,
//$$         final String name,
//$$         final GpuTextureView view,
//$$         final GpuSampler sampler
//$$     ) {
//$$         pass.setUniform(name, view, sampler);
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
//$$         bindTexture(pass, "ShadowMap", view, sampler);
//$$     }
//$$
//$$     private static void bindTexture(
//$$         final RenderPass pass,
//$$         final String name,
//$$         final GpuTextureView view,
//$$         final GpuSampler sampler
//$$     ) {
//$$         pass.setUniform(name, view, sampler);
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
//$$         bindTexture(pass, "ShadowMap", view, sampler);
//$$     }
//$$
//$$     private static void bindTexture(
//$$         final RenderPass pass,
//$$         final String name,
//$$         final GpuTextureView view,
//$$         final GpuSampler sampler
//$$     ) {
//$$         pass.bindTexture(name, view, sampler);
//$$     }
//#endif
//$$
//$$     private static final class GpuMesh {
//$$         final long revision;
//$$         final int vertexCount;
//$$         final int indexCount;
//$$         final GpuBuffer vertexBuffer;
//$$         final GpuBuffer indexBuffer;
//$$         final GpuBuffer originBuffer;
//$$         final float originX;
//$$         final float originZ;
//$$         final int minY;
//$$         final int maxY;
//$$         final int solidOpaqueIndexCount;
//$$         final int cutoutIndexCount;
//$$         final int opaqueIndexCount;
//$$         final int translucentIndexCount;
//$$         final int translucentOffset;
//$$         final IndexType indexType;
//$$         final long byteSize;
//$$         int lastFrame;
//$$         double forwardDepth;
//$$         boolean closed;
//$$
//$$         GpuMesh(
//$$             final long revision,
//$$             final int vertexCount,
//$$             final int indexCount,
//$$             final GpuBuffer vertexBuffer,
//$$             final GpuBuffer indexBuffer,
//$$             final GpuBuffer originBuffer,
//$$             final float originX,
//$$             final float originZ,
//$$             final int minY,
//$$             final int maxY,
//$$             final int solidOpaqueIndexCount,
//$$             final int cutoutIndexCount,
//$$             final int opaqueIndexCount,
//$$             final int translucentIndexCount,
//$$             final int translucentOffset,
//$$             final IndexType indexType,
//$$             final long byteSize,
//$$             final int lastFrame
//$$         ) {
//$$             this.revision = revision;
//$$             this.vertexCount = vertexCount;
//$$             this.indexCount = indexCount;
//$$             this.vertexBuffer = vertexBuffer;
//$$             this.indexBuffer = indexBuffer;
//$$             this.originBuffer = originBuffer;
//$$             this.originX = originX;
//$$             this.originZ = originZ;
//$$             this.minY = minY;
//$$             this.maxY = maxY;
//$$             this.solidOpaqueIndexCount = solidOpaqueIndexCount;
//$$             this.cutoutIndexCount = cutoutIndexCount;
//$$             this.opaqueIndexCount = opaqueIndexCount;
//$$             this.translucentIndexCount = translucentIndexCount;
//$$             this.translucentOffset = translucentOffset;
//$$             this.indexType = indexType;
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
