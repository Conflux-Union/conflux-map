//#if MC>=260200
package cn.net.rms.confluxmap.relief.render.gpu;

import com.mojang.blaze3d.systems.RenderSystem;
//#endif
//#if MC>=260300
import com.mojang.renderpearl.api.GpuFormat;
//#endif
//#if MC==260400
//$$ import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
//#endif
//#if MC>=260300
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFactor;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
//#endif
//#if MC==260200
//$$ import com.mojang.blaze3d.GpuFormat;
//$$ import com.mojang.blaze3d.buffers.GpuBuffer;
//$$ import com.mojang.blaze3d.buffers.GpuBufferSlice;
//$$ import com.mojang.blaze3d.systems.CommandEncoder;
//$$ import com.mojang.blaze3d.systems.GpuQueryPool;
//$$ import com.mojang.blaze3d.systems.RenderPass;
//$$ import com.mojang.blaze3d.systems.RenderPassDescriptor;
//$$ import com.mojang.blaze3d.systems.GpuDevice;
//$$ import com.mojang.blaze3d.pipeline.BindGroupLayout;
//$$ import com.mojang.blaze3d.platform.BlendFactor;
//$$ import com.mojang.blaze3d.pipeline.BlendFunction;
//$$ import com.mojang.blaze3d.pipeline.ColorTargetState;
//$$ import com.mojang.blaze3d.platform.CompareOp;
//$$ import com.mojang.blaze3d.pipeline.DepthStencilState;
//$$ import com.mojang.blaze3d.IndexType;
//$$ import com.mojang.blaze3d.PrimitiveTopology;
//#endif
//#if MC==260200 || MC==260400
//$$ import com.mojang.blaze3d.pipeline.RenderPipeline;
//#endif
//#if MC==260300
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
//#endif
//#if MC>=260300
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
//#endif
//#if MC==260200
//$$ import com.mojang.blaze3d.shaders.UniformType;
//$$ import com.mojang.blaze3d.textures.AddressMode;
//$$ import com.mojang.blaze3d.textures.FilterMode;
//$$ import com.mojang.blaze3d.textures.GpuSampler;
//$$ import com.mojang.blaze3d.textures.GpuTexture;
//$$ import com.mojang.blaze3d.textures.GpuTextureView;
//#endif
//#if MC==260200 || MC==260400
//$$ import com.mojang.blaze3d.vertex.VertexFormat;
//#endif
//#if MC==260300
import com.mojang.renderpearl.api.vertex.VertexFormat;
//#endif
//#if MC>=260200
import cn.net.rms.confluxmap.relief.Diorama;
import cn.net.rms.confluxmap.relief.Projection;
import cn.net.rms.confluxmap.relief.bake.GpuMesher;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import org.joml.Vector4f;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;
import static cn.net.rms.confluxmap.relief.render.gpu.GpuTileBaker.FACE_BYTES;
import static cn.net.rms.confluxmap.relief.render.gpu.GpuTileBaker.SCENE;
import static cn.net.rms.confluxmap.relief.render.gpu.GpuTileBaker.SHADOW_SIZE;
import static cn.net.rms.confluxmap.relief.render.gpu.GpuTileBaker.SKY_HEIGHT;
import static cn.net.rms.confluxmap.relief.render.gpu.GpuTileBaker.SKY_WIDTH;
import static cn.net.rms.confluxmap.relief.render.gpu.GpuTileBaker.UBO_SIZE;
import static cn.net.rms.confluxmap.relief.render.gpu.GpuTileBaker.VOXEL_HEIGHT;
import static cn.net.rms.confluxmap.relief.render.gpu.GpuTileBaker.VOXEL_WIDTH;

/**
 * Bakes through Minecraft's own GPU layer, which from 26.2 can express everything a bake needs
 * and runs on OpenGL and Vulkan alike. Pipelines aren't registered: they compile the first time
 * they're used, so a broken shader only sends tiles back to the tracer.
 */
final class BlazeBakeBackend implements BakeBackend {
	private @Nullable Targets targets;
	private long timestampSlot;

	private static final VertexFormat CORNER = VertexFormat.builder(0)
		.addAttribute("Corner", GpuFormat.RGBA8_UNORM)
		.build();
	private static final VertexFormat FACE = VertexFormat.builder(1)
		.addAttribute("Cell", GpuFormat.RGBA16_SINT)
		.addAttribute("Color", GpuFormat.RGBA8_UNORM)
		.addAttribute("Occlusion", GpuFormat.RGBA8_UNORM)
		.addAttribute("FaceLight", GpuFormat.RGBA8_UNORM)
		.addAttribute("SkyIndex", GpuFormat.R32_SINT)
		.addAttribute("Box", GpuFormat.RG32_SINT)
		.addAttribute("Haze", GpuFormat.RGBA32_SINT)
		.build();
	private static final VertexFormat CASTER = VertexFormat.builder(1)
		.addAttribute("Cell", GpuFormat.RGBA16_SINT)
		.addAttribute("Box", GpuFormat.RG32_SINT)
		.build();

	private static final BindGroupLayout BAKE = BindGroupLayout.builder().withUniform("DioramaBake", UniformType.UNIFORM_BUFFER).build();
	private static final BindGroupLayout SHADOW_MAP = samplers("ShadowMap");
	private static final BindGroupLayout SKY = samplers("Sky");
	private static final BindGroupLayout VOXELS = samplers("Voxels");
	private static final BindGroupLayout SCENE_SAMPLERS = samplers("SceneColor", "SceneDepth", "SceneAux", "Tint", "WaterColor", "WaterDepth");

	// The few calls 26.2 spells differently from 26.3.

	private static BindGroupLayout samplers(String... names) {
		BindGroupLayout.Builder builder = BindGroupLayout.builder();
		for (String name : names) {
//#endif
            //#if MC>=260300
			builder.withUniform(name, UniformType.COMBINED_IMAGE_SAMPLER);
            //#endif
            //#if MC==260200
			//$$ builder.withSampler(name);
            //#endif
    //#if MC>=260200
		}
		return builder.build();
	}

	private static void bind(RenderPass pass, String name, GpuTextureView view, GpuSampler sampler) {
    //#endif
        //#if MC>=260300
		pass.setUniform(name, view, sampler);
        //#endif
        //#if MC==260200
		//$$ pass.bindTexture(name, view, sampler);
        //#endif
    //#if MC>=260200
	}

	/**
	 * 26.2 gives every pipeline and pass a colour target, and sizes a pass by its first one, so a
	 * depth-only pass there draws into a stand-in target it never writes.
	 */
	private static RenderPipeline.Builder depthOnly(RenderPipeline.Builder builder) {
    //#endif
        //#if MC==260200
		//$$ builder.withColorTargetState(new ColorTargetState(Optional.empty(), GpuFormat.R8_UNORM, ColorTargetState.WRITE_NONE));
        //#endif
    //#if MC>=260200
		return builder;
	}

	/** Whether the pipeline compiled; compiles it the first time. */
    //#endif
    //#if MC==260400
	//$$ private static final RenderPassLayout SKY_LAYOUT = RenderPassLayout.simple("Relief sky", GpuFormat.R8_UNORM);
    //$$ private static final RenderPassLayout SHADOW_LAYOUT = net.minecraft.client.renderer.RenderPassLayouts.DEPTH_ONLY;
    //$$ private static final RenderPassLayout SCENE_LAYOUT = RenderPassLayout.simple("Relief scene", GpuFormat.RGBA16_FLOAT, GpuFormat.RGBA16_FLOAT, GpuFormat.D32_FLOAT);
    //$$ private static final RenderPassLayout LAYER_LAYOUT = RenderPassLayout.simple("Relief layer", GpuFormat.RGBA16_FLOAT, GpuFormat.D32_FLOAT);
    //$$ private static final RenderPassLayout OUTPUT_LAYOUT = RenderPassLayout.simple("Relief tile", GpuFormat.RGBA8_UNORM, GpuFormat.RG8_UNORM);
//$$
    //$$ private static boolean ready(RenderPipeline pipeline, RenderPassLayout layout) {
		//$$ return RenderSystem.getCompiledPipelineNullable(pipeline, layout.subpass(0)) != null;
    //#endif
    //#if MC>=260200 && MC<=260300
	private static boolean ready(RenderPipeline pipeline) {
    //#endif
        //#if MC==260300
		return RenderSystem.getCompiledPipelineNullable(pipeline) != null;
        //#endif
        //#if MC==260200
		//$$ return RenderSystem.getDevice().precompilePipeline(pipeline).isValid();
        //#endif
    //#if MC>=260200
	}

	private static void use(RenderPass pass, RenderPipeline pipeline) {
    //#endif
        //#if MC==260400
		//$$ pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline, pass.activeSubpass()));
        //#endif
        //#if MC==260300
		pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline));
        //#endif
        //#if MC==260200
		//$$ pass.setPipeline(pipeline);
        //#endif
    //#if MC>=260200
	}

	/** A pass over several targets of one size. */
	private static final class Pass {
		private final java.util.function.Supplier<String> label;
		private final java.util.List<GpuTextureView> colors = new java.util.ArrayList<>();
		private final java.util.List<Optional<org.joml.Vector4fc>> clears = new java.util.ArrayList<>();
		private @Nullable GpuTextureView depth;
		private OptionalDouble depthClear = OptionalDouble.empty();

		Pass(java.util.function.Supplier<String> label) {
			this.label = label;
		}

		Pass color(GpuTextureView view, Optional<org.joml.Vector4fc> clear) {
			this.colors.add(view);
			this.clears.add(clear);
			return this;
		}

		Pass depth(GpuTextureView view, OptionalDouble clear) {
			this.depth = view;
			this.depthClear = clear;
			return this;
		}

		RenderPass open(CommandEncoder encoder, int size) {
    //#endif
            //#if MC==260400
			//$$ RenderPassDescriptor.Builder d = RenderPassDescriptor.builder(this.label, this.depth == null ? OUTPUT_LAYOUT : this.colors.isEmpty() ? SHADOW_LAYOUT : this.colors.size() == 2 ? SCENE_LAYOUT : LAYER_LAYOUT);
            //#endif
            //#if MC==260300
			RenderPassDescriptor.Builder d = RenderPassDescriptor.builder(this.label);
            //#endif
            //#if MC==260200
			//$$ RenderPassDescriptor d = RenderPassDescriptor.create(this.label);
            //#endif
            //#if MC>=260200
			for (int i = 0; i < this.colors.size(); i++) {
            //#endif
                //#if MC==260400
				//$$ if (this.clears.get(i).isPresent()) d.withAttachment(this.colors.get(i), this.clears.get(i).get());
				//$$ else d.withAttachment(this.colors.get(i));
                //#endif
                //#if MC==260300
				d.withColorAttachment(this.colors.get(i), this.clears.get(i));
                //#endif
                //#if MC==260200
				//$$ d = d.withColorAttachment(this.colors.get(i), this.clears.get(i));
                //#endif
            //#if MC>=260200
			}
			if (this.depth != null) {
            //#endif
                //#if MC==260400
				//$$ if (this.depthClear.isPresent()) d.withAttachment(this.depth, (float)this.depthClear.getAsDouble());
				//$$ else d.withAttachment(this.depth);
                //#endif
                //#if MC==260300
				d.withDepthAttachment(this.depth, this.depthClear);
                //#endif
                //#if MC==260200
				//$$ d = d.withDepthAttachment(this.depth, this.depthClear);
                //#endif
            //#if MC>=260200
			}
            //#endif
            //#if MC>=260300
			return encoder.createRenderPass(d.build());
            //#endif
            //#if MC==260200
			//$$ return encoder.createRenderPass(d.withRenderArea(new RenderPass.RenderArea(0, 0, size, size)));
            //#endif
    //#if MC>=260200
		}
	}

	private static ColorTargetState target(GpuFormat format) {
    //#endif
        //#if MC==260400
		//$$ return new ColorTargetState(Optional.empty(), ColorTargetState.WRITE_ALL);
        //#endif
        //#if MC>=260200 && MC<=260300
		return new ColorTargetState(Optional.empty(), format, ColorTargetState.WRITE_ALL);
        //#endif
    //#if MC>=260200
	}

	// Not registered: compiled the first time they're used, so a broken shader only sends tiles back to the tracer.
	private static final RenderPipeline SKY_PASS = faces("bake_sky", "SKY_PASS", FACE)
		.withBindGroupLayout(VOXELS)
		.withColorTargetState(target(GpuFormat.R8_UNORM))
		.withPrimitiveTopology(PrimitiveTopology.POINTS)
		.build();
	private static final RenderPipeline SHADOW = depthOnly(faces("bake_shadow", "SHADOW", CASTER))
		.withDepthStencilState(DepthStencilState.DEFAULT)
		.build();
	private static final RenderPipeline OPAQUE = faces("bake_opaque", null, FACE)
		.withBindGroupLayout(SHADOW_MAP)
		.withBindGroupLayout(SKY)
		.withBindGroupLayout(VOXELS)
		.withColorTargetState(0, target(GpuFormat.RGBA16_FLOAT))
		.withColorTargetState(1, target(GpuFormat.RGBA16_FLOAT))
		.withDepthStencilState(DepthStencilState.DEFAULT)
		.build();
	// Near to far: each face adds its colour times what the ones in front let through (the
	// target's alpha), and lets through less behind it.
	private static final RenderPipeline TINTED = faces("bake_tinted", "TINTED", FACE)
		.withBindGroupLayout(SHADOW_MAP)
		.withBindGroupLayout(SKY)
		.withColorTargetState(new ColorTargetState(
			Optional.of(new BlendFunction(BlendFactor.DST_ALPHA, BlendFactor.ONE, BlendFactor.ZERO, BlendFactor.ONE_MINUS_SRC_ALPHA)),
    //#endif
            //#if MC==260400
			//$$ ColorTargetState.WRITE_ALL
            //#endif
            //#if MC>=260200 && MC<=260300
			GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL
            //#endif
    //#if MC>=260200
		))
		.withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false))
		.build();
	private static final RenderPipeline WATER = faces("bake_water", "WATER", FACE)
		.withBindGroupLayout(SHADOW_MAP)
		.withBindGroupLayout(SKY)
		.withBindGroupLayout(VOXELS)
		.withColorTargetState(target(GpuFormat.RGBA16_FLOAT))
		.withDepthStencilState(DepthStencilState.DEFAULT)
		.build();
	private static final RenderPipeline COMPOSITE = depthRange(RenderPipeline.builder())
		.withLocation(Diorama.id("pipeline/bake_composite"))
		.withVertexShader(Diorama.id("core/bake_composite"))
		.withFragmentShader(Diorama.id("core/bake_composite"))
		.withBindGroupLayout(BAKE)
		.withBindGroupLayout(SCENE_SAMPLERS)
		.withColorTargetState(0, ColorTargetState.DEFAULT)
		.withColorTargetState(1, target(GpuFormat.RG8_UNORM))
		.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
		.build();

	private static RenderPipeline.Builder faces(String name, @Nullable String define, VertexFormat instances) {
		RenderPipeline.Builder builder = RenderPipeline.builder()
			.withLocation(Diorama.id("pipeline/" + name))
			.withVertexShader(Diorama.id("core/bake"))
			.withFragmentShader(Diorama.id("core/bake"))
			.withBindGroupLayout(BAKE)
			.withVertexBinding(0, CORNER)
			.withVertexBinding(1, instances)
			.withPrimitiveTopology(PrimitiveTopology.QUADS)
			.withCull(false);
		if (define != null) {
			builder.withShaderDefine(define);
		}
		return depthRange(builder);
	}

	/** 26.3 tells shaders how its depth range runs; 26.2 leaves it to the pipeline. */
	private static RenderPipeline.Builder depthRange(RenderPipeline.Builder builder) {
    //#endif
        //#if MC==260200
		//$$ if (RenderSystem.getDevice().getDeviceInfo().isZZeroToOne()) {
			//$$ builder.withShaderDefine("CONFLUX_RELIEF_DEPTH_ZERO_TO_ONE");
		//$$ }
        //#endif
    //#if MC>=260200
		return builder;
	}

	private @Nullable String device;

	@Override
	public @Nullable String device() {
		if (this.device == null) {
			var info = RenderSystem.getDevice().getDeviceInfo();
			this.device = info.name() + " (" + info.vendorName() + ", " + info.backendName() + " " + info.driverInfo() + ")";
			Diorama.LOGGER.info("GPU baking on {}", this.device);
		}
		return this.device;
	}

	@Override
	public boolean draw(GpuTileBaker.Job job) {
		long start = System.nanoTime();
		int skyFaces = job.opaqueCount + job.waterCount;
    //#endif
        //#if MC==260400
		//$$ if (!ready(SKY_PASS, SKY_LAYOUT) || !ready(SHADOW, SHADOW_LAYOUT) || !ready(OPAQUE, SCENE_LAYOUT) || !ready(TINTED, LAYER_LAYOUT) || !ready(WATER, LAYER_LAYOUT) || !ready(COMPOSITE, OUTPUT_LAYOUT)) {
        //#endif
        //#if MC>=260200 && MC<=260300
		if (!ready(SKY_PASS) || !ready(SHADOW) || !ready(OPAQUE) || !ready(TINTED) || !ready(WATER) || !ready(COMPOSITE)) {
        //#endif
        //#if MC>=260200
			return false;
		}
		GpuDevice device = RenderSystem.getDevice();
		CommandEncoder encoder = device.createCommandEncoder();
		Targets t = targets();
		int slot = (int) (timestampSlot++ % (Targets.TIMESTAMPS / 2)) * 2;
		encoder.writeTimestamp(t.timestamps, slot);
		encoder.writeToBuffer(t.ubo.slice(), job.uniforms);
		if (job.voxels != null && job.voxelRows > 0) {
        //#endif
            //#if MC>=260300
			encoder.writeToTexture(t.voxels, job.voxels, 0, 0, 0, 0, VOXEL_WIDTH, job.voxelRows);
            //#endif
            //#if MC==260200
			//$$ // 26.2's OpenGL writeToTexture sends every texture as bytes, which scrambles these 32-bit
			//$$ // words; a copy from a buffer sends the texture's own type.
			//$$ GpuBufferSlice upload = t.voxelUpload.slice(0, (long) job.voxelRows * VOXEL_WIDTH * 4);
			//$$ encoder.writeToBuffer(upload, job.voxels);
			//$$ encoder.copyBufferToTexture(upload, 0, 0, VOXEL_WIDTH, job.voxelRows, t.voxels, 0, 0, VOXEL_WIDTH, job.voxelRows, 0, 0);
            //#endif
        //#if MC>=260200
		}

		GpuBuffer faceBuffer = null;
		GpuBuffer casterBuffer = null;
		try {
			faceBuffer = job.faceCount() == 0 ? null : t.faces(device, encoder, job.faces);
			casterBuffer = job.casterCount == 0 ? null : t.casters(device, encoder, job.casters);
			RenderSystem.AutoStorageIndexBuffer quads = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
			GpuBuffer indices = quads.getBuffer(6);
			IndexType indexType = quads.type();
			GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
			long opaqueBytes = (long) job.opaqueCount * FACE_BYTES;
			long tintedBytes = (long) job.tintedCount * FACE_BYTES;
			long waterBytes = (long) job.waterCount * FACE_BYTES;

			if (job.voxels != null && faceBuffer != null && skyFaces > 0) {
        //#endif
                //#if MC==260400
				//$$ try (RenderPass pass = encoder.createRenderPass(() -> "Diorama bake sky", SKY_LAYOUT, t.skyView, Optional.empty())) {
                //#endif
                //#if MC>=260200 && MC<=260300
				try (RenderPass pass = encoder.createRenderPass(() -> "Diorama bake sky", t.skyView, Optional.empty())) {
                //#endif
            //#if MC>=260200
					use(pass, SKY_PASS);
					pass.setUniform("DioramaBake", t.ubo);
					bind(pass, "Voxels", t.voxelsView, t.voxelSampler);
					pass.setVertexBuffer(0, t.corners.slice());
					if (job.opaqueCount > 0) {
						pass.setVertexBuffer(1, faceBuffer.slice(0, opaqueBytes));
						pass.draw(4, job.opaqueCount, 0, 0);
					}
					if (job.waterCount > 0) {
						pass.setVertexBuffer(1, faceBuffer.slice(opaqueBytes + tintedBytes, waterBytes));
						pass.draw(4, job.waterCount, 0, 0);
					}
				}
			}
			Pass shadowPass = new Pass(() -> "Diorama bake shadow").depth(t.shadowView, OptionalDouble.of(0.0));
            //#endif
            //#if MC==260200
			//$$ shadowPass.color(t.shadowStandInView, Optional.empty());
            //#endif
            //#if MC>=260200
			try (RenderPass pass = shadowPass.open(encoder, SHADOW_SIZE)) {
				if (casterBuffer != null) {
					use(pass, SHADOW);
					pass.setUniform("DioramaBake", t.ubo);
					pass.setVertexBuffer(0, t.corners.slice());
					pass.setVertexBuffer(1, casterBuffer.slice());
					pass.setIndexBuffer(indices, indexType);
					pass.drawIndexed(6, job.casterCount, 0, 0, 0);
				}
			}
			try (RenderPass pass = new Pass(() -> "Diorama bake scene")
				.color(t.sceneColorView, Optional.of(VOID))
				.color(t.sceneAuxView, Optional.of(CLEAR))
				.depth(t.sceneDepthView, OptionalDouble.of(0.0))
				.open(encoder, SCENE)) {
				if (faceBuffer != null && job.opaqueCount > 0) {
					use(pass, OPAQUE);
					pass.setUniform("DioramaBake", t.ubo);
					bind(pass, "ShadowMap", t.shadowView, nearest);
					bind(pass, "Sky", t.skyView, nearest);
					// Under a roof, for the shadows the shadow map misses.
					bind(pass, "Voxels", t.voxelsView, t.voxelSampler);
					pass.setVertexBuffer(0, t.corners.slice());
					pass.setIndexBuffer(indices, indexType);
					pass.setVertexBuffer(1, faceBuffer.slice(0, opaqueBytes));
					pass.drawIndexed(6, job.opaqueCount, 0, 0, 0);
				}
			}
			// Plants and glass have their own pass: blending differently per target needs a
			// Vulkan feature Minecraft doesn't turn on.
			try (RenderPass pass = new Pass(() -> "Diorama bake tint")
				.color(t.tintView, Optional.of(NO_TINT))
				.depth(t.sceneDepthView, OptionalDouble.empty())
				.open(encoder, SCENE)) {
				if (faceBuffer != null && job.tintedCount > 0) {
					use(pass, TINTED);
					pass.setUniform("DioramaBake", t.ubo);
					bind(pass, "ShadowMap", t.shadowView, nearest);
					bind(pass, "Sky", t.skyView, nearest);
					pass.setVertexBuffer(0, t.corners.slice());
					pass.setIndexBuffer(indices, indexType);
					pass.setVertexBuffer(1, faceBuffer.slice(opaqueBytes, tintedBytes));
					pass.drawIndexed(6, job.tintedCount, 0, 0, 0);
				}
			}
			try (RenderPass pass = encoder.createRenderPass(
            //#endif
                //#if MC==260400
				//$$ () -> "Diorama bake water", LAYER_LAYOUT, t.waterColorView, Optional.of(CLEAR), t.waterDepthView, OptionalDouble.of(0.0)
                //#endif
                //#if MC>=260200 && MC<=260300
				() -> "Diorama bake water", t.waterColorView, Optional.of(CLEAR), t.waterDepthView, OptionalDouble.of(0.0)
                //#endif
            //#if MC>=260200
			)) {
				if (faceBuffer != null && job.waterCount > 0) {
					use(pass, WATER);
					pass.setUniform("DioramaBake", t.ubo);
					bind(pass, "ShadowMap", t.shadowView, nearest);
					bind(pass, "Sky", t.skyView, nearest);
					// For the shadows the shadow map misses, as on the ground.
					bind(pass, "Voxels", t.voxelsView, t.voxelSampler);
					pass.setVertexBuffer(0, t.corners.slice());
					pass.setIndexBuffer(indices, indexType);
					pass.setVertexBuffer(1, faceBuffer.slice(opaqueBytes + tintedBytes, waterBytes));
					pass.drawIndexed(6, job.waterCount, 0, 0, 0);
				}
			}
			try (RenderPass pass = new Pass(() -> "Diorama bake composite")
				.color(t.outputView, Optional.empty())
				.color(t.outputInfoView, Optional.empty())
				.open(encoder, Projection.TILE_PIXELS)) {
				use(pass, COMPOSITE);
				pass.setUniform("DioramaBake", t.ubo);
				bind(pass, "SceneColor", t.sceneColorView, nearest);
				bind(pass, "SceneDepth", t.sceneDepthView, nearest);
				bind(pass, "SceneAux", t.sceneAuxView, nearest);
				bind(pass, "Tint", t.tintView, nearest);
				bind(pass, "WaterColor", t.waterColorView, nearest);
				bind(pass, "WaterDepth", t.waterDepthView, nearest);
				pass.draw(3, 1, 0, 0);
			}

			int size = Projection.TILE_PIXELS;
			GpuBuffer readback = device.createBuffer(() -> "Diorama bake readback", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, (long) size * size * 4);
			boolean wantsInfo = job.mesh.overlays != null;
			// The sky view's block light shares the overlays' texture, two bytes a pixel.
			boolean wantsLight = !job.mesh.lit;
			GpuBuffer infoReadback = wantsInfo || wantsLight
				? device.createBuffer(() -> "Diorama bake info readback", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, (long) size * size * 2) : null;
			// The colour finishes the job; the overlay bits and light, read back first, ride along.
			// Both backends run these callbacks in the order the copies were recorded.
			byte[][] info = new byte[2][];
			GpuQueryPool timestamps = t.timestamps;
			long[] recorded = new long[1];
			job.pending();
			if (infoReadback != null) {
            //#endif
            //#if MC==260400
				//$$ encoder.copyTextureToBuffer(t.outputInfo, infoReadback, 0L, 0);
            //$$ }
            //$$ encoder.copyTextureToBuffer(t.output, readback, 0L, 0);
            //$$ encoder.writeTimestamp(t.timestamps, slot + 1);
            //$$ encoder.submit();
            //$$ RenderSystem.queueFencedTask(() -> {
                //$$ if (infoReadback != null) {
            //#endif
                //#if MC>=260200 && MC<=260300
				encoder.copyTextureToBuffer(t.outputInfo, infoReadback, 0L, () -> {
                //#endif
                    //#if MC>=260200
					try (GpuBufferSlice.MappedView view = infoReadback.map(true, false)) {
						byte[] both = new byte[size * size * 2];
						view.data().get(both);
						info[0] = wantsInfo ? GpuTileBaker.channel(both, 0) : null;
						info[1] = wantsLight ? GpuTileBaker.channel(both, 1) : null;
					} catch (Throwable e) {
						Diorama.LOGGER.error("Reading back GPU tile overlays {} failed", job.mesh.key, e);
					} finally {
						infoReadback.close();
					}
                    //#endif
                //#if MC==260400
				//$$ }
                //#endif
            //#if MC>=260200 && MC<=260300
				}, 0);
			}
			encoder.copyTextureToBuffer(t.output, readback, 0L, () -> {
            //#endif
                //#if MC>=260200
				try {
					if (wantsInfo && info[0] == null || wantsLight && info[1] == null) {
						// Overlays or light were asked for and didn't come back: let the tracer bake it.
						job.fail();
						return;
					}
					int[] pixels = new int[size * size];
					try (GpuBufferSlice.MappedView view = readback.map(true, false)) {
						view.data().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(pixels);
					}
					job.done(pixels, info[0], info[1], recorded[0], gpuNanos(timestamps, slot));
				} catch (Throwable e) {
					Diorama.LOGGER.error("Reading back GPU tile {} failed", job.mesh.key, e);
					job.fail();
				} finally {
					readback.close();
				}
                //#endif
            //#if MC==260400
			//$$ });
            //#endif
            //#if MC>=260200 && MC<=260300
			}, 0);
			// After the copies, so both clocks count them.
			encoder.writeTimestamp(t.timestamps, slot + 1);
            //#endif
    //#if MC>=260200
			recorded[0] = System.nanoTime() - start;
			GpuTileBaker.recorded(recorded[0]);
		} finally {
			job.free();
		}
		return true;
	}

	private static long gpuNanos(GpuQueryPool pool, int slot) {
		OptionalLong[] values = pool.getValues(slot, 2);
		if (values[0].isEmpty() || values[1].isEmpty()) {
			return -1;
		}
		return (long) ((values[1].getAsLong() - values[0].getAsLong()) * (double) RenderSystem.getDevice().getDeviceInfo().timestampPeriod());
	}

	// What a ray that never meets a block shows: the tracer's near-black floor.
	private static final Vector4f VOID = new Vector4f(0.01F, 0.01F, 0.015F, 1.0F);
	private static final Vector4f CLEAR = new Vector4f(0, 0, 0, 0);
	/** Nothing tinted yet: no colour added, everything let through. */
	private static final Vector4f NO_TINT = new Vector4f(0, 0, 0, 1);

	private Targets targets() {
		if (this.targets == null) {
			this.targets = new Targets();
		}
		return this.targets;
	}

	/**
	 * A nearest sampler an integer texture can use. Minecraft's OpenGL samplers minify "nearest"
	 * with GL_NEAREST_MIPMAP_LINEAR, which OpenGL doesn't allow on integer textures: drivers that
	 * keep to that (Apple's, Mesa's) read the voxel table as zeros, and lose the sky occlusion.
	 */
	private static GpuSampler integerSampler(GpuDevice device) {
		GpuSampler sampler = device.createSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.NEAREST, FilterMode.NEAREST, 1, OptionalDouble.empty());
    //#endif
        //#if MC>=260300
		int gl = sampler instanceof com.mojang.renderpearl.backend.opengl.GlSampler glSampler ? glSampler.getId() : 0;
        //#endif
        //#if MC==260200
		//$$ int gl = sampler instanceof com.mojang.blaze3d.opengl.GlSampler glSampler ? glSampler.getId() : 0;
        //#endif
        //#if MC>=260200
		if (gl != 0) {
			org.lwjgl.opengl.GL33C.glSamplerParameteri(gl, org.lwjgl.opengl.GL33C.GL_TEXTURE_MIN_FILTER, org.lwjgl.opengl.GL33C.GL_NEAREST);
		}
        //#endif
    //#if MC>=260200
		return sampler;
	}

	/** The textures and buffers every bake reuses. Bakes run one after another in stream order, so one set does. */
	private static final class Targets {
		static final int TIMESTAMPS = 128;
		final GpuTexture shadow;
		final GpuTextureView shadowView;
    //#endif
        //#if MC==260200
		//$$ final GpuTexture shadowStandIn;
		//$$ final GpuTextureView shadowStandInView;
        //#endif
        //#if MC>=260200
		final GpuTexture sceneColor;
		final GpuTextureView sceneColorView;
		final GpuTexture sceneAux;
		final GpuTextureView sceneAuxView;
		final GpuTexture tint;
		final GpuTextureView tintView;
		final GpuTexture sceneDepth;
		final GpuTextureView sceneDepthView;
		final GpuTexture waterColor;
		final GpuTextureView waterColorView;
		final GpuTexture waterDepth;
		final GpuTextureView waterDepthView;
		final GpuTexture sky;
		final GpuTextureView skyView;
		final GpuTexture voxels;
		final GpuTextureView voxelsView;
		final GpuSampler voxelSampler;
        //#endif
        //#if MC==260200
		//$$ final GpuBuffer voxelUpload;
        //#endif
        //#if MC>=260200
		final GpuTexture output;
		final GpuTextureView outputView;
		final GpuTexture outputInfo;
		final GpuTextureView outputInfoView;
		final GpuBuffer corners;
		final GpuBuffer ubo;
		final GpuQueryPool timestamps;
		/**
		 * The faces and shadow casters of the bake being drawn, grown to fit and kept. Making them
		 * new for each bake took half of a bake's time on the render thread.
		 */
		private @Nullable GpuBuffer faces;
		private @Nullable GpuBuffer casters;

		GpuBuffer faces(GpuDevice device, CommandEncoder encoder, ByteBuffer data) {
			this.faces = fit(device, this.faces, data.remaining(), "Diorama bake faces");
			encoder.writeToBuffer(this.faces.slice(0, data.remaining()), data);
			return this.faces;
		}

		GpuBuffer casters(GpuDevice device, CommandEncoder encoder, ByteBuffer data) {
			this.casters = fit(device, this.casters, data.remaining(), "Diorama bake casters");
			encoder.writeToBuffer(this.casters.slice(0, data.remaining()), data);
			return this.casters;
		}

		/** {@code buffer} if it holds {@code bytes}, else a new one: the next power of two that does, at least a megabyte. */
		private static GpuBuffer fit(GpuDevice device, @Nullable GpuBuffer buffer, long bytes, String label) {
			if (buffer != null && buffer.size() >= bytes) {
				return buffer;
			}
			if (buffer != null) {
				buffer.close();
			}
			long size = Math.max(1L << 20, Long.highestOneBit(Math.max(1, bytes - 1)) << 1);
			return device.createBuffer(() -> label, GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST, size);
		}

		Targets() {
			GpuDevice device = RenderSystem.getDevice();
			int sampled = GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST;
			int read = GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_SRC;
			int size = Projection.TILE_PIXELS;
			this.shadow = device.createTexture("Diorama bake shadow", sampled, GpuFormat.D32_FLOAT, SHADOW_SIZE, SHADOW_SIZE, 1, 1);
			this.shadowView = device.createTextureView(this.shadow);
        //#endif
            //#if MC==260200
			//$$ this.shadowStandIn = device.createTexture("Diorama bake shadow stand-in", GpuTexture.USAGE_RENDER_ATTACHMENT, GpuFormat.R8_UNORM, SHADOW_SIZE, SHADOW_SIZE, 1, 1);
			//$$ this.shadowStandInView = device.createTextureView(this.shadowStandIn);
            //#endif
            //#if MC>=260200
			this.sceneColor = device.createTexture("Diorama bake scene", sampled, GpuFormat.RGBA16_FLOAT, SCENE, SCENE, 1, 1);
			this.sceneColorView = device.createTextureView(this.sceneColor);
			this.sceneAux = device.createTexture("Diorama bake scene aux", sampled, GpuFormat.RGBA16_FLOAT, SCENE, SCENE, 1, 1);
			this.sceneAuxView = device.createTextureView(this.sceneAux);
			this.tint = device.createTexture("Diorama bake tint", sampled, GpuFormat.RGBA16_FLOAT, SCENE, SCENE, 1, 1);
			this.tintView = device.createTextureView(this.tint);
			this.sceneDepth = device.createTexture("Diorama bake scene depth", sampled, GpuFormat.D32_FLOAT, SCENE, SCENE, 1, 1);
			this.sceneDepthView = device.createTextureView(this.sceneDepth);
			this.waterColor = device.createTexture("Diorama bake water", sampled, GpuFormat.RGBA16_FLOAT, SCENE, SCENE, 1, 1);
			this.waterColorView = device.createTextureView(this.waterColor);
			this.waterDepth = device.createTexture("Diorama bake water depth", sampled, GpuFormat.D32_FLOAT, SCENE, SCENE, 1, 1);
			this.waterDepthView = device.createTextureView(this.waterDepth);
			this.sky = device.createTexture("Diorama bake sky", sampled, GpuFormat.R8_UNORM, SKY_WIDTH, SKY_HEIGHT, 1, 1);
			this.skyView = device.createTextureView(this.sky);
			this.voxels = device.createTexture(
				"Diorama bake voxels", GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST, GpuFormat.R32_UINT, VOXEL_WIDTH, VOXEL_HEIGHT, 1, 1
			);
			this.voxelsView = device.createTextureView(this.voxels);
			this.voxelSampler = integerSampler(device);
            //#endif
            //#if MC==260200
			//$$ this.voxelUpload = device.createBuffer(
				//$$ () -> "Diorama bake voxel upload", GpuBuffer.USAGE_COPY_SRC | GpuBuffer.USAGE_COPY_DST, (long) VOXEL_WIDTH * VOXEL_HEIGHT * 4
			//$$ );
            //#endif
//#if MC>=260200
			this.output = device.createTexture("Diorama bake output", read, GpuFormat.RGBA8_UNORM, size, size, 1, 1);
			this.outputView = device.createTextureView(this.output);
			// Overlay bits in red, block light in green.
			this.outputInfo = device.createTexture("Diorama bake output overlays", read, GpuFormat.RG8_UNORM, size, size, 1, 1);
			this.outputInfoView = device.createTextureView(this.outputInfo);
			ByteBuffer corners = MemoryUtil.memAlloc(16);
			try {
				// (0,0), (1,0), (1,1), (0,1): round the quad, as the shared quad indices expect.
				corners.put((byte) 0).put((byte) 0).put((byte) 0).put((byte) 0);
				corners.put((byte) 255).put((byte) 0).put((byte) 0).put((byte) 0);
				corners.put((byte) 255).put((byte) 255).put((byte) 0).put((byte) 0);
				corners.put((byte) 0).put((byte) 255).put((byte) 0).put((byte) 0);
				corners.flip();
				this.corners = device.createBuffer(() -> "Diorama bake corners", GpuBuffer.USAGE_VERTEX, corners);
			} finally {
				MemoryUtil.memFree(corners);
			}
			this.ubo = device.createBuffer(() -> "Diorama bake UBO", GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, UBO_SIZE);
			this.timestamps = device.createTimestampQueryPool(TIMESTAMPS);
		}
	}
}
//#endif
