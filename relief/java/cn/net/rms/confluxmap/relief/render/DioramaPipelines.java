//#if MC>=12108
package cn.net.rms.confluxmap.relief.render;

//#endif
//#if MC>=260102
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
//#endif
//#if MC>=260300
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
//#endif
//#if MC>=12108 && MC<=12111
//$$ import net.minecraft.client.render.VertexFormats;
//#endif
//#if MC>=12108 && MC<=260200
//$$ import com.mojang.blaze3d.pipeline.BlendFunction;
//#endif
//#if MC>=260102 && MC<=260200
//$$ import com.mojang.blaze3d.pipeline.ColorTargetState;
//#endif
//#if MC==260200
//$$ import com.mojang.blaze3d.PrimitiveTopology;
//#endif
//#if MC>=12108 && MC<=260102
//$$ import com.mojang.blaze3d.vertex.VertexFormat;
//#endif
//#if MC>=12108 && MC<=12111
//$$ import com.mojang.blaze3d.platform.DepthTestFunction;
//#endif
//#if MC>=12108 && MC<=260200 || MC==260400
//$$ import com.mojang.blaze3d.pipeline.RenderPipeline;
//#endif
//#if MC==260300
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
//#endif
//#if MC>=12108
import cn.net.rms.confluxmap.relief.Diorama;
//#endif
//#if MC>=260300
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
//#endif
//#if MC==260200
//$$ import com.mojang.blaze3d.pipeline.BindGroupLayout;
//#endif
//#if MC>=260200
import net.minecraft.client.renderer.BindGroupLayouts;
//#endif
//#if MC==260400
//$$ import net.minecraft.client.renderer.pipeline.RenderPipelines;
//#endif
//#if MC>=260102 && MC<=260300
import net.minecraft.client.renderer.RenderPipelines;
//#endif
//#if MC>=12108 && MC<=12111
//$$ import net.minecraft.client.gl.RenderPipelines;
//#endif
//#if MC>=12108

public final class DioramaPipelines {
	/** The fog over unknown map areas: known-area mask in sampler 0, noise in sampler 1, details in sampler 2. */
//#endif
    //#if MC>=260200
	public static final RenderPipeline FOG = mapPipeline("fog", BindGroupLayouts.SAMPLER0_SAMPLER1_SAMPLER2);
    //#endif
    //#if MC>=12108 && MC<=260102
	//$$ public static final RenderPipeline FOG = mapPipeline("fog", 3);
    //#endif
    //#if MC>=12108
	/**
	 * The same fog into the half-resolution layer the map shows it from (FogLayer): written as it
	 * is, not blended, so the layer holds the fog's own colour and cover.
	 */
    //#endif
    //#if MC>=260200
	public static final RenderPipeline FOG_LAYER = mapPipeline("fog", "fog_layer", BindGroupLayouts.SAMPLER0_SAMPLER1_SAMPLER2, false);
    //#endif
    //#if MC>=12108 && MC<=260102
	//$$ public static final RenderPipeline FOG_LAYER = mapPipeline("fog", "fog_layer", 3, false);
    //#endif
    //#if MC>=12108
	/** A tile with its mip levels in sampler 0; see {@code tile.fsh}. */
    //#endif
    //#if MC>=260200
	public static final RenderPipeline TILE = mapPipeline("tile", BindGroupLayouts.SAMPLER0);
    //#endif
    //#if MC>=12108 && MC<=260102
	//$$ public static final RenderPipeline TILE = mapPipeline("tile", 1);
    //#endif
    //#if MC>=12108

	/** A tile at night with its block light: the tile in sampler 0, the light in sampler 1; see {@code tile_night.fsh}. */
    //#endif
    //#if MC>=260200
	public static final RenderPipeline TILE_NIGHT = mapPipeline("tile_night", BindGroupLayouts.SAMPLER0_SAMPLER1);
	public static final RenderPipeline BALANCED = mapPipeline("balanced", BindGroupLayouts.SAMPLER0_SAMPLER1);
    //#endif
    //#if MC>=12108 && MC<=260102
	//$$ public static final RenderPipeline TILE_NIGHT = mapPipeline("tile_night", 2);
	//$$ public static final RenderPipeline BALANCED = mapPipeline("balanced", 2);
    //#endif
    //#if MC>=12108

	/**
	 * One of the map's own shaders, with the fog's vertex shader. Each version builds it like its
	 * own vanilla GUI_TEXTURED_SNIPPET, with the globals added.
	 */
    //#endif
    //#if MC>=260200
	private static RenderPipeline mapPipeline(String name, BindGroupLayout samplers) {
    //#endif
    //#if MC>=12108 && MC<=260102
	//$$ private static RenderPipeline mapPipeline(String name, int samplers) {
    //#endif
    //#if MC>=12108
		return mapPipeline(name, name, samplers, true);
	}

    //#endif
    //#if MC>=260200
	private static RenderPipeline mapPipeline(String name, String location, BindGroupLayout samplers, boolean blended) {
		return register(RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
    //#endif
    //#if MC>=12108 && MC<=260102
	//$$ private static RenderPipeline mapPipeline(String name, String location, int samplers, boolean blended) {
    //#endif
        //#if MC==260102
		//$$ RenderPipeline.Builder builder = RenderPipeline.builder(RenderPipelines.MATRICES_PROJECTION_SNIPPET, RenderPipelines.GLOBALS_SNIPPET)
        //#endif
        //#if MC>=12108 && MC<=12111
		//$$ RenderPipeline.Builder builder = RenderPipeline.builder(RenderPipelines.TRANSFORMS_AND_PROJECTION_SNIPPET, RenderPipelines.GLOBALS_SNIPPET)
        //#endif
            //#if MC>=12108
			.withLocation(Diorama.id("pipeline/" + location))
            //#endif
            //#if MC>=260300
			.withBindGroupLayout(BindGroupLayouts.PROJECTION)
			.withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
            //#endif
            //#if MC==260200
			//$$ .withBindGroupLayout(BindGroupLayouts.MATRICES_PROJECTION)
            //#endif
            //#if MC>=12108
			.withVertexShader(Diorama.id("core/fog"))
			.withFragmentShader(Diorama.id("core/" + name))
            //#endif
            //#if MC>=260200
			.withBindGroupLayout(samplers)
            //#endif
            //#if MC>=12108 && MC<=260102
			//$$ .withSampler("Sampler0")
            //#endif
            //#if MC>=260102
			.withColorTargetState(blended ? new ColorTargetState(BlendFunction.TRANSLUCENT) : ColorTargetState.DEFAULT)
            //#endif
            //#if MC>=260200
			.withVertexBinding(0, DefaultVertexFormat.POSITION_TEX_COLOR)
			.withPrimitiveTopology(PrimitiveTopology.QUADS)
			.build());
            //#endif
            //#if MC==260102
			//$$ .withVertexFormat(DefaultVertexFormat.POSITION_TEX_COLOR, VertexFormat.Mode.QUADS);
            //#endif
        //#if MC>=12108 && MC<=12111
			//$$ .withVertexFormat(VertexFormats.POSITION_TEXTURE_COLOR, VertexFormat.DrawMode.QUADS)
			//$$ .withDepthTestFunction(DepthTestFunction.NO_DEPTH_TEST)
			//$$ // Nothing is written with the test off, but left at its default of on the pipeline counts
			//$$ // as wanting a depth texture: NeoForge's development runs then warn on every fog layer
			//$$ // draw, whose pass has none.
			//$$ .withDepthWrite(false);
		//$$ if (blended) {
			//$$ builder.withBlend(BlendFunction.TRANSLUCENT);
		//$$ } else {
			//$$ builder.withoutBlend();
		//$$ }
        //#endif
        //#if MC>=12108 && MC<=260102
		//$$ if (samplers > 1) {
			//$$ builder.withSampler("Sampler1");
		//$$ }
		//$$ if (samplers > 2) {
			//$$ builder.withSampler("Sampler2");
		//$$ }
		//$$ return register(builder.build());
        //#endif
    //#if MC>=12108
	}

	private DioramaPipelines() {
	}

	// Fabric: into vanilla's list, which shaders compile from. NeoForge constructs mods in parallel and
	// that list isn't thread-safe, so there DioramaNeoForge hands the pipeline to NeoForge's
	// RegisterRenderPipelinesEvent instead.
	private static RenderPipeline register(RenderPipeline pipeline) {
    //#endif
        //#if MC==260400
		//$$ // The 26.4 precompile list closes in class initialization. The active pass compiles on first use.
		//$$ return pipeline;
        //#endif
        //#if MC>=12108 && MC<=260300
		return RenderPipelines.register(pipeline);
        //#endif
//#if MC>=12108
	}

	// Forces class loading so the pipeline is registered before shaders compile.
	public static void init() {
	}
}
//#endif
