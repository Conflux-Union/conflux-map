package cn.net.rms.confluxmap.relief.render;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.pipeline.BlendFunction;

import com.mojang.renderpearl.api.pipeline.ColorTargetState;

import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import cn.net.rms.confluxmap.relief.Diorama;

import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import net.minecraft.client.renderer.BindGroupLayouts;

import net.minecraft.client.renderer.RenderPipelines;

public final class DioramaPipelines {
	/** The fog over unknown map areas: known-area mask in sampler 0, noise in sampler 1, details in sampler 2. */

	public static final RenderPipeline FOG = mapPipeline("fog", BindGroupLayouts.SAMPLER0_SAMPLER1_SAMPLER2);

	/**
	 * The same fog into the half-resolution layer the map shows it from (FogLayer): written as it
	 * is, not blended, so the layer holds the fog's own colour and cover.
	 */

	public static final RenderPipeline FOG_LAYER = mapPipeline("fog", "fog_layer", BindGroupLayouts.SAMPLER0_SAMPLER1_SAMPLER2, false);

	/** A tile with its mip levels in sampler 0; see {@code tile.fsh}. */

	public static final RenderPipeline TILE = mapPipeline("tile", BindGroupLayouts.SAMPLER0);
    /** One surface pass so a translucent minimap never layers two opaque maps. */
    public static final RenderPipeline BALANCED = mapPipeline("balanced", BindGroupLayouts.SAMPLER0_SAMPLER1);

	/** A tile at night with its block light: the tile in sampler 0, the light in sampler 1; see {@code tile_night.fsh}. */

	public static final RenderPipeline TILE_NIGHT = mapPipeline("tile_night", BindGroupLayouts.SAMPLER0_SAMPLER1);

	/**
	 * One of the map's own shaders, with the fog's vertex shader. Each version builds it like its
	 * own vanilla GUI_TEXTURED_SNIPPET, with the globals added.
	 */

	private static RenderPipeline mapPipeline(String name, BindGroupLayout samplers) {
		return mapPipeline(name, name, samplers, true);
	}

	private static RenderPipeline mapPipeline(String name, String location, BindGroupLayout samplers, boolean blended) {
		return register(RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
			.withLocation(Diorama.id("pipeline/" + location))
			.withBindGroupLayout(BindGroupLayouts.PROJECTION)
			.withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
			.withVertexShader(Diorama.id("core/fog"))
			.withFragmentShader(Diorama.id("core/" + name))
			.withBindGroupLayout(samplers)
			.withColorTargetState(blended ? new ColorTargetState(BlendFunction.TRANSLUCENT) : ColorTargetState.DEFAULT)
			.withVertexBinding(0, DefaultVertexFormat.POSITION_TEX_COLOR)
			.withPrimitiveTopology(PrimitiveTopology.QUADS)
			.build());
	}

	private DioramaPipelines() {
	}

	// Fabric: into vanilla's list, which shaders compile from. NeoForge constructs mods in parallel and
	// that list isn't thread-safe, so there DioramaNeoForge hands the pipeline to NeoForge's
	// RegisterRenderPipelinesEvent instead.
	private static RenderPipeline register(RenderPipeline pipeline) {

		return RenderPipelines.register(pipeline);

	}

	// Forces class loading so the pipeline is registered before shaders compile.
	public static void init() {
	}
}
