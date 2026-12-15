//#if MC<=12105
//$$ package cn.net.rms.confluxmap.relief.render.gpu;
//$$
//$$ import com.mojang.blaze3d.systems.RenderSystem;
//$$ import net.minecraft.client.render.VertexFormats;
//#endif
//#if MC>=12101 && MC<=12105
//$$ import net.minecraft.client.render.BuiltBuffer;
//#endif
//#if MC==12105
//$$ import com.mojang.blaze3d.vertex.VertexFormat;
//#endif
//#if MC>=12001 && MC<=12006
//$$ import net.minecraft.client.render.BufferBuilder.BuiltBuffer;
//#endif
//#if MC<=11802
//$$ import net.minecraft.client.render.BufferBuilder;
//#endif
//#if MC<=12104
//$$ import net.minecraft.client.render.VertexFormat;
//#endif
//#if MC<=12105
//$$ import cn.net.rms.confluxmap.relief.Diorama;
//$$ import net.minecraft.client.render.RenderLayer;
//$$ import org.slf4j.Logger;
//$$ import org.slf4j.LoggerFactory;
//#endif
//#if MC==12105
//$$ import com.mojang.blaze3d.pipeline.BlendFunction;
//$$ import com.mojang.blaze3d.pipeline.RenderPipeline;
//$$ import com.mojang.blaze3d.platform.DepthTestFunction;
//$$ import net.minecraft.client.gl.UniformType;
//$$ import net.minecraft.client.gl.RenderPipelines;
//#endif
//#if MC>=12103 && MC<=12104
//$$ import net.minecraft.client.render.BufferRenderer;
//#endif
//#if MC<=12104
//$$ import net.minecraft.client.MinecraftClient;
//#endif
//#if MC>=12103 && MC<=12104
//$$ import net.minecraft.client.gl.ShaderProgram;
//$$ import net.minecraft.client.gl.ShaderProgramKeys;
//#endif
//#if MC<=12101
//$$ import net.minecraft.client.render.GameRenderer;
//#endif
//#if MC<=12104
//$$ import net.minecraft.client.render.RenderPhase;
//#endif
//#if MC>=12103 && MC<=12104
//$$ import net.minecraft.client.gl.Defines;
//$$ import net.minecraft.client.gl.ShaderLoader;
//$$ import net.minecraft.client.gl.ShaderProgramKey;
//#endif
//#if MC<=12104
//$$ import org.lwjgl.opengl.GL11;
//#endif
//#if MC<=12006
//$$ import net.minecraft.client.render.BufferRenderer;
//#endif
//#if MC<=12105
//$$
//$$ // How ImmediateCanvas draws before 1.21.6: three render types without depth testing, so the map
//$$ // draws in painter's order like the GUI render state of later versions. Textures are bound by
//$$ // hand (RenderSystem.setShaderTexture) before each draw, so none of these has a texture shard.
//$$ //
//$$ // A mod shader that fails to compile through the game's normal path takes the player's resource
//$$ // packs (1.21.2-1.21.4) or the whole resource reload (1.21.1, 1.21.5) down with it, so the fog's
//$$ // and tile programs only ever come through a side door; fogReady() and tileReady() say whether each
//$$ // may be drawn. A resource reload can change the shaders' sources, so they're checked again after
//$$ // each one.
//#endif
//#if MC>=12101 && MC<=12105
//$$ final class LegacyShaders {
//#endif
//#if MC<=12006
//$$ // Before 1.21 shader shards and render type states were protected, so only a subclass of
//$$ // RenderType can build these. It's never made.
//$$ final class LegacyShaders extends RenderLayer {
//#endif
    //#if MC<=12105
	//$$ private static final Logger LOGGER = LoggerFactory.getLogger("diorama");
    //#endif
    //#if MC==12105
	//$$ private static final RenderPipeline TEXTURED_PIPELINE = RenderPipeline.builder(RenderPipelines.MATRICES_COLOR_SNIPPET)
		//$$ .withLocation(Diorama.id("pipeline/textured"))
		//$$ .withVertexShader("core/position_tex_color")
		//$$ .withFragmentShader("core/position_tex_color")
		//$$ .withSampler("Sampler0")
		//$$ .withBlend(BlendFunction.TRANSLUCENT)
		//$$ .withVertexFormat(VertexFormats.POSITION_TEXTURE_COLOR, VertexFormat.DrawMode.QUADS)
		//$$ .withDepthTestFunction(DepthTestFunction.NO_DEPTH_TEST)
		//$$ .withDepthWrite(false)
		//$$ .withCull(false)
		//$$ .build();
	//$$ private static final RenderPipeline SOLID_PIPELINE = RenderPipeline.builder(RenderPipelines.MATRICES_COLOR_SNIPPET)
		//$$ .withLocation(Diorama.id("pipeline/solid"))
		//$$ .withVertexShader("core/position_color")
		//$$ .withFragmentShader("core/position_color")
		//$$ .withBlend(BlendFunction.TRANSLUCENT)
		//$$ .withVertexFormat(VertexFormats.POSITION_COLOR, VertexFormat.DrawMode.QUADS)
		//$$ .withDepthTestFunction(DepthTestFunction.NO_DEPTH_TEST)
		//$$ .withDepthWrite(false)
		//$$ .build();
	//$$ // Not registered with RenderPipelines: a registered pipeline that fails to compile fails the
	//$$ // resource reload. Unregistered ones compile on first use from the current shader sources.
	//$$ private static final RenderPipeline FOG_PIPELINE = RenderPipeline.builder(RenderPipelines.MATRICES_COLOR_SNIPPET)
		//$$ .withLocation(Diorama.id("pipeline/fog"))
		//$$ .withVertexShader(Diorama.id("core/fog"))
		//$$ .withFragmentShader(Diorama.id("core/fog"))
		//$$ .withUniform("GameTime", UniformType.FLOAT)
		//$$ .withSampler("Sampler0")
		//$$ .withSampler("Sampler1")
		//$$ .withSampler("Sampler2")
		//$$ .withBlend(BlendFunction.TRANSLUCENT)
		//$$ .withVertexFormat(VertexFormats.POSITION_TEXTURE_COLOR, VertexFormat.DrawMode.QUADS)
		//$$ .withDepthTestFunction(DepthTestFunction.NO_DEPTH_TEST)
		//$$ .withDepthWrite(false)
		//$$ .withCull(false)
		//$$ .build();
//$$
	//$$ // The same into FogLayer's texture: written as it is, not blended.
	//$$ private static final RenderPipeline FOG_LAYER_PIPELINE = RenderPipeline.builder(RenderPipelines.MATRICES_COLOR_SNIPPET)
		//$$ .withLocation(Diorama.id("pipeline/fog_layer"))
		//$$ .withVertexShader(Diorama.id("core/fog"))
		//$$ .withFragmentShader(Diorama.id("core/fog"))
		//$$ .withUniform("GameTime", UniformType.FLOAT)
		//$$ .withSampler("Sampler0")
		//$$ .withSampler("Sampler1")
		//$$ .withSampler("Sampler2")
		//$$ .withoutBlend()
		//$$ .withVertexFormat(VertexFormats.POSITION_TEXTURE_COLOR, VertexFormat.DrawMode.QUADS)
		//$$ .withDepthTestFunction(DepthTestFunction.NO_DEPTH_TEST)
		//$$ .withDepthWrite(false)
		//$$ .withCull(false)
		//$$ .build();
//$$
	//$$ private static final RenderPipeline TILE_PIPELINE = RenderPipeline.builder(RenderPipelines.MATRICES_COLOR_SNIPPET)
		//$$ .withLocation(Diorama.id("pipeline/tile"))
		//$$ .withVertexShader(Diorama.id("core/fog"))
		//$$ .withFragmentShader(Diorama.id("core/tile"))
		//$$ .withSampler("Sampler0")
		//$$ .withBlend(BlendFunction.TRANSLUCENT)
		//$$ .withVertexFormat(VertexFormats.POSITION_TEXTURE_COLOR, VertexFormat.DrawMode.QUADS)
		//$$ .withDepthTestFunction(DepthTestFunction.NO_DEPTH_TEST)
		//$$ .withDepthWrite(false)
		//$$ .withCull(false)
		//$$ .build();
//$$
	//$$ private static final RenderPipeline TILE_NIGHT_PIPELINE = RenderPipeline.builder(RenderPipelines.MATRICES_COLOR_SNIPPET)
		//$$ .withLocation(Diorama.id("pipeline/tile_night"))
		//$$ .withVertexShader(Diorama.id("core/fog"))
		//$$ .withFragmentShader(Diorama.id("core/tile_night"))
		//$$ .withSampler("Sampler0")
		//$$ .withSampler("Sampler1")
		//$$ .withBlend(BlendFunction.TRANSLUCENT)
		//$$ .withVertexFormat(VertexFormats.POSITION_TEXTURE_COLOR, VertexFormat.DrawMode.QUADS)
		//$$ .withDepthTestFunction(DepthTestFunction.NO_DEPTH_TEST)
		//$$ .withDepthWrite(false)
		//$$ .withCull(false)
		//$$ .build();
	//$$ private static final RenderPipeline BALANCED_PIPELINE = RenderPipeline.builder(RenderPipelines.MATRICES_COLOR_SNIPPET)
		//$$ .withLocation(Diorama.id("pipeline/balanced"))
		//$$ .withVertexShader(Diorama.id("core/fog"))
		//$$ .withFragmentShader(Diorama.id("core/balanced"))
		//$$ .withSampler("Sampler0")
		//$$ .withSampler("Sampler1")
		//$$ .withBlend(BlendFunction.TRANSLUCENT)
		//$$ .withVertexFormat(VertexFormats.POSITION_TEXTURE_COLOR, VertexFormat.DrawMode.QUADS)
		//$$ .withDepthTestFunction(DepthTestFunction.NO_DEPTH_TEST)
		//$$ .withDepthWrite(false)
		//$$ .withCull(false)
		//$$ .build();
//$$
	//$$ static final RenderLayer TEXTURED = RenderLayer.of("confluxmap_relief_textured", 1536, TEXTURED_PIPELINE, RenderLayer.MultiPhaseParameters.builder().build(false));
	//$$ static final RenderLayer SOLID = RenderLayer.of("confluxmap_relief_solid", 1536, SOLID_PIPELINE, RenderLayer.MultiPhaseParameters.builder().build(false));
	//$$ static final RenderLayer FOG = RenderLayer.of("confluxmap_relief_fog", 1536, FOG_PIPELINE, RenderLayer.MultiPhaseParameters.builder().build(false));
	//$$ private static final RenderLayer TILE = RenderLayer.of("confluxmap_relief_tile", 1536, TILE_PIPELINE, RenderLayer.MultiPhaseParameters.builder().build(false));
	//$$ private static final RenderLayer TILE_NIGHT = RenderLayer.of("confluxmap_relief_tile_night", 1536, TILE_NIGHT_PIPELINE, RenderLayer.MultiPhaseParameters.builder().build(false));
	//$$ private static final RenderLayer BALANCED = RenderLayer.of("confluxmap_relief_balanced", 1536, BALANCED_PIPELINE, RenderLayer.MultiPhaseParameters.builder().build(false));
    //#endif
    //#if MC>=12103 && MC<=12104
	//$$ private static final ShaderProgramKey FOG_PROGRAM = new ShaderProgramKey(Diorama.id("core/fog"), VertexFormats.POSITION_TEXTURE_COLOR, Defines.EMPTY);
	//$$ private static final ShaderProgramKey TILE_PROGRAM = new ShaderProgramKey(Diorama.id("core/tile"), VertexFormats.POSITION_TEXTURE_COLOR, Defines.EMPTY);
	//$$ private static final ShaderProgramKey TILE_NIGHT_PROGRAM = new ShaderProgramKey(Diorama.id("core/tile_night"), VertexFormats.POSITION_TEXTURE_COLOR, Defines.EMPTY);
	//$$ private static final ShaderProgramKey BALANCED_PROGRAM = new ShaderProgramKey(Diorama.id("core/balanced"), VertexFormats.POSITION_TEXTURE_COLOR, Defines.EMPTY);
	//$$ private static final RenderPhase.ShaderProgram TEXTURED_SHADER = new RenderPhase.ShaderProgram(ShaderProgramKeys.POSITION_TEX_COLOR);
	//$$ // No shader shard: drawFog sets the program fogReady() got through the side door. A shard would
	//$$ // fetch it through the normal path, which on a compile failure clears the player's resource packs.
	//$$ private static final RenderPhase.ShaderProgram FOG_SHADER = RenderPhase.NO_PROGRAM;
	//$$ private static ShaderProgram fogProgram;
	//$$ private static ShaderProgram tileProgram;
	//$$ private static ShaderProgram tileNightProgram;
	//$$ private static ShaderProgram balancedProgram;
    //#endif
    //#if MC>=12001 && MC<=12101
	//$$ private static net.minecraft.client.gl.ShaderProgram fogShader;
	//$$ private static net.minecraft.client.gl.ShaderProgram fogLayerShader;
    //#endif
    //#if MC<=11802
	//$$ private static net.minecraft.client.render.Shader fogShader;
	//$$ private static net.minecraft.client.render.Shader fogLayerShader;
    //#endif
    //#if MC<=12101
	//$$ // The layer's program failed since the last reload: the map draws the fog directly until the next.
	//$$ private static boolean fogLayerFailed;
    //#endif
    //#if MC>=12001 && MC<=12101
	//$$ private static net.minecraft.client.gl.ShaderProgram tileShader;
	//$$ private static net.minecraft.client.gl.ShaderProgram tileNightShader;
	//$$ private static net.minecraft.client.gl.ShaderProgram balancedShader;
	//$$ private static final RenderPhase.ShaderProgram TILE_NIGHT_SHADER = new RenderPhase.ShaderProgram(() -> tileNightShader);
	//$$ private static final RenderPhase.ShaderProgram BALANCED_SHADER = new RenderPhase.ShaderProgram(() -> balancedShader);
	//$$ private static final RenderPhase.ShaderProgram TEXTURED_SHADER = new RenderPhase.ShaderProgram(GameRenderer::getPositionTexColorProgram);
	//$$ private static final RenderPhase.ShaderProgram FOG_SHADER = new RenderPhase.ShaderProgram(() -> fogShader);
	//$$ private static final RenderPhase.ShaderProgram FOG_LAYER_SHADER = new RenderPhase.ShaderProgram(() -> fogLayerShader);
	//$$ private static final RenderPhase.ShaderProgram TILE_SHADER = new RenderPhase.ShaderProgram(() -> tileShader);
    //#endif
    //#if MC<=11802
	//$$ private static net.minecraft.client.render.Shader tileShader;
	//$$ private static net.minecraft.client.render.Shader tileNightShader;
	//$$ private static net.minecraft.client.render.Shader balancedShader;
	//$$ private static final RenderPhase.Shader TILE_NIGHT_SHADER = new RenderPhase.Shader(() -> tileNightShader);
	//$$ private static final RenderPhase.Shader BALANCED_SHADER = new RenderPhase.Shader(() -> balancedShader);
	//$$ private static final RenderPhase.Shader TEXTURED_SHADER = new RenderPhase.Shader(GameRenderer::getPositionTexColorShader);
	//$$ private static final RenderPhase.Shader FOG_SHADER = new RenderPhase.Shader(() -> fogShader);
	//$$ private static final RenderPhase.Shader FOG_LAYER_SHADER = new RenderPhase.Shader(() -> fogLayerShader);
	//$$ private static final RenderPhase.Shader TILE_SHADER = new RenderPhase.Shader(() -> tileShader);
    //#endif
    //#if MC<=12104
	//$$ // Each resource reload makes new instances of vanilla's own programs; this is the one seen at the
	//$$ // last check, so a different one means the fog has to be checked again.
	//$$ private static Object fogReload;
	//$$ private static Object tileReload;
	//$$ private static Object tileNightReload;
	//$$ private static Object balancedReload;
    //#endif
    //#if MC<=12105
	//$$ private static boolean fogFailed;
	//$$ private static boolean tileFailed;
	//$$ private static boolean tileNightFailed;
	//$$ private static boolean balancedFailed;
//$$
    //#endif
    //#if MC==12105
	//$$ static boolean fogReady() {
		//$$ // Compiled at most once per resource reload (the device clears its pipeline cache then).
		//$$ boolean ready = RenderSystem.getDevice().precompilePipeline(FOG_PIPELINE).isValid();
		//$$ if (!ready && !fogFailed) {
			//$$ fogFailed = true;
			//$$ LOGGER.error("Diorama's fog shader didn't compile; the map draws without fog");
		//$$ }
		//$$ return ready;
    //#endif
    //#if MC<=12104
	//$$ static final RenderLayer TEXTURED = create("confluxmap_relief_textured", VertexFormats.POSITION_TEXTURE_COLOR, TEXTURED_SHADER);
    //#endif
    //#if MC>=12103 && MC<=12104
	//$$ static final RenderLayer SOLID = create("confluxmap_relief_solid", VertexFormats.POSITION_COLOR, RenderPhase.POSITION_COLOR_PROGRAM);
    //#endif
    //#if MC>=12001 && MC<=12101
	//$$ static final RenderLayer SOLID = create("confluxmap_relief_solid", VertexFormats.POSITION_COLOR, RenderPhase.COLOR_PROGRAM);
    //#endif
    //#if MC<=11802
	//$$ static final RenderLayer SOLID = create("confluxmap_relief_solid", VertexFormats.POSITION_COLOR, RenderPhase.COLOR_SHADER);
    //#endif
    //#if MC<=12104
	//$$ static final RenderLayer FOG = create("confluxmap_relief_fog", VertexFormats.POSITION_TEXTURE_COLOR, FOG_SHADER);
    //#endif
    //#if MC>=12103 && MC<=12104
	//$$ private static final RenderLayer TILE = create("confluxmap_relief_tile", VertexFormats.POSITION_TEXTURE_COLOR, FOG_SHADER);
	//$$ private static final RenderLayer TILE_NIGHT = create("confluxmap_relief_tile_night", VertexFormats.POSITION_TEXTURE_COLOR, FOG_SHADER);
	//$$ private static final RenderLayer BALANCED = create("confluxmap_relief_balanced", VertexFormats.POSITION_TEXTURE_COLOR, FOG_SHADER);
    //#endif
    //#if MC<=12101
	//$$ private static final RenderLayer FOG_LAYER = create("confluxmap_relief_fog_layer", VertexFormats.POSITION_TEXTURE_COLOR, FOG_LAYER_SHADER);
	//$$ private static final RenderLayer TILE = create("confluxmap_relief_tile", VertexFormats.POSITION_TEXTURE_COLOR, TILE_SHADER);
	//$$ private static final RenderLayer TILE_NIGHT = create("confluxmap_relief_tile_night", VertexFormats.POSITION_TEXTURE_COLOR, TILE_NIGHT_SHADER);
	//$$ private static final RenderLayer BALANCED = create("confluxmap_relief_balanced", VertexFormats.POSITION_TEXTURE_COLOR, BALANCED_SHADER);
    //#endif
    //#if MC>=12001 && MC<=12104
	//$$ private static RenderLayer create(String name, VertexFormat format, RenderPhase.ShaderProgram shader) {
    //#endif
    //#if MC<=11802
	//$$ private static RenderLayer create(String name, VertexFormat format, RenderPhase.Shader shader) {
    //#endif
        //#if MC<=12104
		//$$ // The form vanilla makes public. The one without the two flags (false here) does the same,
		//$$ // but only Fabric API opens it up.
        //#endif
        //#if MC>=12001 && MC<=12104
		//$$ return RenderLayer.of(name, format, VertexFormat.DrawMode.QUADS, 1536, false, false, RenderLayer.MultiPhaseParameters.builder()
			//$$ .program(shader)
        //#endif
        //#if MC<=11802
		//$$ return RenderLayer.of(name, format, VertexFormat.DrawMode.QUADS, 1536, RenderLayer.MultiPhaseParameters.builder()
			//$$ .shader(shader)
        //#endif
            //#if MC<=12104
			//$$ .transparency(RenderPhase.TRANSLUCENT_TRANSPARENCY)
			//$$ .depthTest(RenderPhase.ALWAYS_DEPTH_TEST)
			//$$ .cull(RenderPhase.DISABLE_CULLING)
			//$$ .writeMaskState(RenderPhase.COLOR_MASK)
			//$$ .build(false));
            //#endif
    //#if MC<=12105
	//$$ }
//$$
    //#endif
    //#if MC==12105
	//$$ static boolean tileReady() {
		//$$ boolean ready = RenderSystem.getDevice().precompilePipeline(TILE_PIPELINE).isValid();
		//$$ if (!ready && !tileFailed) {
			//$$ tileFailed = true;
			//$$ LOGGER.error("Diorama's tile shader didn't compile; the map draws a little softer");
    //#endif
    //#if MC<=12104
	//$$ static boolean fogReady() {
    //#endif
        //#if MC>=12103 && MC<=12104
		//$$ ShaderLoader shaders = MinecraftClient.getInstance().getShaderLoader();
		//$$ Object reload = shaders.getOrCreateProgram(ShaderProgramKeys.POSITION_TEX_COLOR);
        //#endif
        //#if MC>=12001 && MC<=12101
		//$$ net.minecraft.client.gl.ShaderProgram reload = GameRenderer.getPositionTexColorProgram();
        //#endif
        //#if MC<=11802
		//$$ net.minecraft.client.render.Shader reload = GameRenderer.getPositionTexColorShader();
        //#endif
        //#if MC<=12104
		//$$ if (reload != fogReload) {
			//$$ fogReload = reload;
			//$$ fogFailed = false;
        //#endif
            //#if MC<=12101
			//$$ if (fogShader != null) {
				//$$ fogShader.close();
				//$$ fogShader = null;
			//$$ }
			//$$ if (fogLayerShader != null) {
				//$$ fogLayerShader.close();
				//$$ fogLayerShader = null;
			//$$ }
			//$$ fogLayerFailed = false;
            //#endif
        //#if MC<=12105
		//$$ }
        //#endif
        //#if MC==12105
		//$$ return ready;
        //#endif
        //#if MC>=12103 && MC<=12104
		//$$ fogProgram = null;
		//$$ if (fogFailed) {
			//$$ return false;
        //#endif
        //#if MC<=12101
		//$$ // Built by hand rather than through Fabric's core shader callback, whose failure would fail
		//$$ // the whole resource reload. The json lives in the minecraft namespace, where the vanilla
		//$$ // constructor looks; its stages name confluxmap_relief:fog, which Fabric API resolves. The game doesn't
		//$$ // know about it, so it's closed and built again here after a reload. The json also has the
		//$$ // blend and attributes 1.20.1 reads, as vanilla's position_tex_color does there: without
		//$$ // them the program turns blending off, and its inputs aren't bound to the vertex format's
		//$$ // slots. 1.21 ignores both.
		//$$ if (fogShader == null && !fogFailed) {
			//$$ try {
        //#endif
                //#if MC>=12001 && MC<=12101
				//$$ fogShader = new net.minecraft.client.gl.ShaderProgram(MinecraftClient.getInstance().getResourceManager(), "confluxmap_relief_fog", VertexFormats.POSITION_TEXTURE_COLOR);
                //#endif
                //#if MC<=11802
				//$$ fogShader = new net.minecraft.client.render.Shader(MinecraftClient.getInstance().getResourceManager(), "confluxmap_relief_fog", VertexFormats.POSITION_TEXTURE_COLOR);
                //#endif
            //#if MC<=12101
			//$$ } catch (Exception e) {
				//$$ fogFailed = true;
				//$$ LOGGER.error("Diorama's fog shader didn't compile; the map draws without fog", e);
			//$$ }
            //#endif
        //#if MC==11701 || MC>=12001 && MC<=12104
		//$$ }
        //#endif
        //#if MC>=12103 && MC<=12104
		//$$ // Asked every frame: once compiled it comes from the shader manager's cache, which a reload
		//$$ // replaces, so a program from before a reload is never drawn. getProgramForLoading throws
		//$$ // where getProgram would start the resource pack recovery.
		//$$ try {
			//$$ fogProgram = shaders.getProgramToLoad(FOG_PROGRAM);
			//$$ return true;
		//$$ } catch (Exception e) {
			//$$ fogFailed = true;
			//$$ LOGGER.error("Diorama's fog shader didn't compile; the map draws without fog", e);
			//$$ return false;
        //#endif
        //#if MC==11802 || MC>=12103 && MC<=12104
		//$$ }
        //#endif
        //#if MC<=12101
		//$$ return fogShader != null;
        //#endif
    //#if MC<=12105
	//$$ }
//$$
    //#endif
    //#if MC<=12104
	//$$ // Whether the fog can be drawn into a FogLayer texture; asked after fogReady.
	//$$ static boolean fogLayerReady() {
    //#endif
        //#if MC>=12103 && MC<=12104
		//$$ return fogProgram != null;
        //#endif
        //#if MC<=12101
		//$$ if (fogLayerShader == null && fogShader != null && !fogLayerFailed) {
			//$$ try {
        //#endif
                //#if MC>=12001 && MC<=12101
				//$$ fogLayerShader = new net.minecraft.client.gl.ShaderProgram(MinecraftClient.getInstance().getResourceManager(), "confluxmap_relief_fog_layer", VertexFormats.POSITION_TEXTURE_COLOR);
                //#endif
                //#if MC<=11802
				//$$ fogLayerShader = new net.minecraft.client.render.Shader(MinecraftClient.getInstance().getResourceManager(), "confluxmap_relief_fog_layer", VertexFormats.POSITION_TEXTURE_COLOR);
                //#endif
        //#if MC<=12101
			//$$ } catch (Exception e) {
				//$$ fogLayerFailed = true;
				//$$ LOGGER.error("Diorama's fog layer shader didn't compile; the map draws the fog directly", e);
			//$$ }
		//$$ }
		//$$ return fogLayerShader != null;
        //#endif
    //#if MC<=12104
	//$$ }
//$$
	//$$ // The caller's viewport, read before the fog layer is drawn.
	//$$ private static final int[] CALLER_VIEWPORT = new int[4];
//$$
	//$$ // Into a FogLayer texture through its framebuffer, {@code size} on a side: the fog written as it
	//$$ // is, not blended. The framebuffer is bound after the render type's state, which from 1.21.2
	//$$ // binds the game's main target. After, the framebuffers the caller had bound for reading and for
	//$$ // drawing, and its viewport, are bound again, so the rest of the map goes where the caller was
	//$$ // drawing: an addon's screen may draw a view into a target of its own (up to 1.21.1: from 1.21.2
	//$$ // every GUI draw's render type binds the main target).
    //#endif
    //#if MC>=12001 && MC<=12104
	//$$ static void drawFogLayer(BuiltBuffer mesh, int framebuffer, int size) {
    //#endif
    //#if MC<=11802
	//$$ static void drawFogLayer(BufferBuilder mesh, int framebuffer, int size) {
		//$$ mesh.end();
    //#endif
        //#if MC<=12104
		//$$ boolean depth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
		//$$ int callerRead = GL11.glGetInteger(org.lwjgl.opengl.GL30.GL_READ_FRAMEBUFFER_BINDING);
		//$$ int callerDraw = GL11.glGetInteger(org.lwjgl.opengl.GL30.GL_DRAW_FRAMEBUFFER_BINDING);
		//$$ GL11.glGetIntegerv(GL11.GL_VIEWPORT, CALLER_VIEWPORT);
        //#endif
        //#if MC>=12103 && MC<=12104
		//$$ FOG.startDrawing();
        //#endif
        //#if MC<=12101
		//$$ FOG_LAYER.startDrawing();
        //#endif
        //#if MC<=12104
		//$$ RenderSystem.disableBlend();
		//$$ RenderSystem.disableDepthTest();
		//$$ com.mojang.blaze3d.platform.GlStateManager._glBindFramebuffer(36160, framebuffer);
		//$$ com.mojang.blaze3d.platform.GlStateManager._viewport(0, 0, size, size);
        //#endif
        //#if MC>=12103 && MC<=12104
		//$$ RenderSystem.setShader(fogProgram);
		//$$ BufferRenderer.drawWithGlobalProgram(mesh);
		//$$ FOG.endDrawing();
        //#endif
        //#if MC>=12001 && MC<=12101
		//$$ net.minecraft.client.render.BufferRenderer.drawWithGlobalProgram(mesh);
        //#endif
        //#if MC<=11802
		//$$ net.minecraft.client.render.BufferRenderer.draw(mesh);
        //#endif
        //#if MC<=12101
		//$$ FOG_LAYER.endDrawing();
        //#endif
    //#if MC<=12104
		//$$ // GL_READ_FRAMEBUFFER, GL_DRAW_FRAMEBUFFER.
		//$$ com.mojang.blaze3d.platform.GlStateManager._glBindFramebuffer(36008, callerRead);
		//$$ com.mojang.blaze3d.platform.GlStateManager._glBindFramebuffer(36009, callerDraw);
		//$$ com.mojang.blaze3d.platform.GlStateManager._viewport(CALLER_VIEWPORT[0], CALLER_VIEWPORT[1], CALLER_VIEWPORT[2], CALLER_VIEWPORT[3]);
		//$$ if (depth) {
			//$$ RenderSystem.enableDepthTest();
		//$$ }
	//$$ }
//$$
	//$$ // As fogReady, for the tile shader.
	//$$ static boolean tileReady() {
    //#endif
        //#if MC>=12103 && MC<=12104
		//$$ ShaderLoader shaders = MinecraftClient.getInstance().getShaderLoader();
		//$$ Object reload = shaders.getOrCreateProgram(ShaderProgramKeys.POSITION_TEX_COLOR);
        //#endif
        //#if MC>=12001 && MC<=12101
		//$$ net.minecraft.client.gl.ShaderProgram reload = GameRenderer.getPositionTexColorProgram();
        //#endif
        //#if MC<=11802
		//$$ net.minecraft.client.render.Shader reload = GameRenderer.getPositionTexColorShader();
        //#endif
        //#if MC<=12104
		//$$ if (reload != tileReload) {
			//$$ tileReload = reload;
			//$$ tileFailed = false;
        //#endif
            //#if MC<=12101
			//$$ if (tileShader != null) {
				//$$ tileShader.close();
				//$$ tileShader = null;
			//$$ }
            //#endif
        //#if MC<=12104
		//$$ }
        //#endif
        //#if MC>=12103 && MC<=12104
		//$$ tileProgram = null;
		//$$ if (tileFailed) {
			//$$ return false;
        //#endif
        //#if MC<=12101
		//$$ if (tileShader == null && !tileFailed) {
			//$$ try {
        //#endif
                //#if MC>=12001 && MC<=12101
				//$$ tileShader = new net.minecraft.client.gl.ShaderProgram(MinecraftClient.getInstance().getResourceManager(), "confluxmap_relief_tile", VertexFormats.POSITION_TEXTURE_COLOR);
                //#endif
                //#if MC<=11802
				//$$ tileShader = new net.minecraft.client.render.Shader(MinecraftClient.getInstance().getResourceManager(), "confluxmap_relief_tile", VertexFormats.POSITION_TEXTURE_COLOR);
                //#endif
            //#if MC<=12101
			//$$ } catch (Exception e) {
				//$$ tileFailed = true;
				//$$ LOGGER.error("Diorama's tile shader didn't compile; the map draws a little softer", e);
			//$$ }
            //#endif
        //#if MC==11701 || MC>=12001 && MC<=12104
		//$$ }
        //#endif
        //#if MC>=12103 && MC<=12104
		//$$ try {
			//$$ tileProgram = shaders.getProgramToLoad(TILE_PROGRAM);
			//$$ return true;
		//$$ } catch (Exception e) {
			//$$ tileFailed = true;
			//$$ LOGGER.error("Diorama's tile shader didn't compile; the map draws a little softer", e);
			//$$ return false;
        //#endif
        //#if MC==11802 || MC>=12103 && MC<=12104
		//$$ }
        //#endif
        //#if MC<=12101
		//$$ return tileShader != null;
        //#endif
    //#if MC<=12104
	//$$ }
//$$
	//$$ // As tileReady, for the night tile shader.
    //#endif
    //#if MC<=12105
	//$$ static boolean tileNightReady() {
    //#endif
        //#if MC==12105
		//$$ boolean ready = RenderSystem.getDevice().precompilePipeline(TILE_NIGHT_PIPELINE).isValid();
		//$$ if (!ready && !tileNightFailed) {
        //#endif
        //#if MC>=12103 && MC<=12104
		//$$ ShaderLoader shaders = MinecraftClient.getInstance().getShaderLoader();
		//$$ Object reload = shaders.getOrCreateProgram(ShaderProgramKeys.POSITION_TEX_COLOR);
        //#endif
        //#if MC>=12001 && MC<=12101
		//$$ net.minecraft.client.gl.ShaderProgram reload = GameRenderer.getPositionTexColorProgram();
        //#endif
        //#if MC<=11802
		//$$ net.minecraft.client.render.Shader reload = GameRenderer.getPositionTexColorShader();
        //#endif
        //#if MC<=12104
		//$$ if (reload != tileNightReload) {
			//$$ tileNightReload = reload;
			//$$ tileNightFailed = false;
        //#endif
            //#if MC<=12101
			//$$ if (tileNightShader != null) {
				//$$ tileNightShader.close();
				//$$ tileNightShader = null;
			//$$ }
            //#endif
        //#if MC<=12104
		//$$ }
        //#endif
        //#if MC>=12103 && MC<=12104
		//$$ tileNightProgram = null;
		//$$ if (tileNightFailed) {
			//$$ return false;
        //#endif
        //#if MC<=12101
		//$$ if (tileNightShader == null && !tileNightFailed) {
			//$$ try {
        //#endif
                //#if MC>=12001 && MC<=12101
				//$$ tileNightShader = new net.minecraft.client.gl.ShaderProgram(MinecraftClient.getInstance().getResourceManager(), "confluxmap_relief_tile_night", VertexFormats.POSITION_TEXTURE_COLOR);
                //#endif
                //#if MC<=11802
				//$$ tileNightShader = new net.minecraft.client.render.Shader(MinecraftClient.getInstance().getResourceManager(), "confluxmap_relief_tile_night", VertexFormats.POSITION_TEXTURE_COLOR);
                //#endif
            //#if MC<=12101
			//$$ } catch (Exception e) {
				//$$ tileNightFailed = true;
				//$$ LOGGER.error("Diorama's night tile shader didn't compile; the map draws night without block light", e);
			//$$ }
            //#endif
        //#if MC<=12104
		//$$ }
        //#endif
        //#if MC>=12103 && MC<=12104
		//$$ try {
			//$$ tileNightProgram = shaders.getProgramToLoad(TILE_NIGHT_PROGRAM);
			//$$ return true;
		//$$ } catch (Exception e) {
        //#endif
            //#if MC>=12103 && MC<=12105
			//$$ tileNightFailed = true;
            //#endif
            //#if MC==12105
			//$$ LOGGER.error("Diorama's night tile shader didn't compile; the map draws night without block light");
            //#endif
            //#if MC>=12103 && MC<=12104
			//$$ LOGGER.error("Diorama's night tile shader didn't compile; the map draws night without block light", e);
			//$$ return false;
            //#endif
        //#if MC>=12103 && MC<=12105
		//$$ }
        //#endif
        //#if MC==12105
		//$$ return ready;
        //#endif
        //#if MC<=12101
		//$$ return tileNightShader != null;
        //#endif
    //#if MC<=12105
	//$$ }
	//$$ static boolean balancedReady() {
    //#endif
        //#if MC==12105
		//$$ boolean ready = RenderSystem.getDevice().precompilePipeline(BALANCED_PIPELINE).isValid();
		//$$ if (!ready && !balancedFailed) {
        //#endif
        //#if MC>=12103 && MC<=12104
		//$$ ShaderLoader shaders = MinecraftClient.getInstance().getShaderLoader();
		//$$ Object reload = shaders.getOrCreateProgram(ShaderProgramKeys.POSITION_TEX_COLOR);
        //#endif
        //#if MC>=12001 && MC<=12101
		//$$ net.minecraft.client.gl.ShaderProgram reload = GameRenderer.getPositionTexColorProgram();
        //#endif
        //#if MC<=11802
		//$$ net.minecraft.client.render.Shader reload = GameRenderer.getPositionTexColorShader();
        //#endif
        //#if MC<=12104
		//$$ if (reload != balancedReload) {
			//$$ balancedReload = reload;
			//$$ balancedFailed = false;
        //#endif
            //#if MC<=12101
			//$$ if (balancedShader != null) {
				//$$ balancedShader.close();
				//$$ balancedShader = null;
			//$$ }
            //#endif
        //#if MC<=12104
		//$$ }
        //#endif
        //#if MC>=12103 && MC<=12104
		//$$ balancedProgram = null;
		//$$ if (balancedFailed) {
			//$$ return false;
        //#endif
        //#if MC<=12101
		//$$ if (balancedShader == null && !balancedFailed) {
			//$$ try {
        //#endif
                //#if MC>=12001 && MC<=12101
				//$$ balancedShader = new net.minecraft.client.gl.ShaderProgram(MinecraftClient.getInstance().getResourceManager(), "confluxmap_relief_balanced", VertexFormats.POSITION_TEXTURE_COLOR);
                //#endif
                //#if MC<=11802
				//$$ balancedShader = new net.minecraft.client.render.Shader(MinecraftClient.getInstance().getResourceManager(), "confluxmap_relief_balanced", VertexFormats.POSITION_TEXTURE_COLOR);
                //#endif
            //#if MC<=12101
			//$$ } catch (Exception e) {
				//$$ balancedFailed = true;
				//$$ LOGGER.error("Diorama's balanced shader failed to compile", e);
			//$$ }
            //#endif
        //#if MC<=12104
		//$$ }
        //#endif
        //#if MC>=12103 && MC<=12104
		//$$ try {
			//$$ balancedProgram = shaders.getProgramToLoad(BALANCED_PROGRAM);
			//$$ return true;
		//$$ } catch (Exception e) {
        //#endif
            //#if MC>=12103 && MC<=12105
			//$$ balancedFailed = true;
            //#endif
            //#if MC==12105
			//$$ LOGGER.error("Diorama's balanced shader failed to compile");
            //#endif
            //#if MC>=12103 && MC<=12104
			//$$ LOGGER.error("Diorama's balanced shader failed to compile", e);
			//$$ return false;
            //#endif
        //#if MC>=12103 && MC<=12105
		//$$ }
        //#endif
        //#if MC==12105
		//$$ return ready;
        //#endif
        //#if MC<=12101
		//$$ return balancedShader != null;
        //#endif
    //#if MC<=12104
	//$$ }
//$$
	//$$ // The depth test shard for "always" leaves depth testing as it found it, and before 1.21.2 the
	//$$ // GUI's flush turns it on, so earlier GUI shapes could hide parts of the map. Off for the draw,
	//$$ // then back as it was.
    //#endif
    //#if MC>=12001 && MC<=12104
	//$$ static void draw(RenderLayer type, BuiltBuffer mesh) {
    //#endif
    //#if MC<=11802
	//$$ static void draw(RenderLayer type, BufferBuilder mesh) {
		//$$ mesh.end();
    //#endif
        //#if MC<=12104
		//$$ boolean depth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
		//$$ RenderSystem.disableDepthTest();
        //#endif
        //#if MC>=12101 && MC<=12104
		//$$ type.draw(mesh);
        //#endif
        //#if MC<=12006
		//$$ // What RenderType.draw does from 1.21.
		//$$ type.startDrawing();
        //#endif
        //#if MC>=12001 && MC<=12006
		//$$ BufferRenderer.drawWithGlobalProgram(mesh);
        //#endif
        //#if MC<=11802
		//$$ BufferRenderer.draw(mesh);
        //#endif
        //#if MC<=12006
		//$$ type.endDrawing();
        //#endif
    //#if MC<=12104
		//$$ if (depth) {
			//$$ RenderSystem.enableDepthTest();
		//$$ }
	//$$ }
//$$
    //#endif
    //#if MC>=12001 && MC<=12104
	//$$ static void drawFog(BuiltBuffer mesh) {
    //#endif
        //#if MC>=12103 && MC<=12104
		//$$ boolean depth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
		//$$ FOG.startDrawing();
		//$$ RenderSystem.disableDepthTest();
		//$$ RenderSystem.setShader(fogProgram);
		//$$ BufferRenderer.drawWithGlobalProgram(mesh);
		//$$ FOG.endDrawing();
		//$$ if (depth) {
			//$$ RenderSystem.enableDepthTest();
		//$$ }
        //#endif
    //#if MC<=11802
	//$$ static void drawFog(BufferBuilder mesh) {
    //#endif
        //#if MC<=12101
		//$$ draw(FOG, mesh);
        //#endif
    //#if MC<=12104
	//$$ }
//$$
    //#endif
    //#if MC>=12001 && MC<=12104
	//$$ static void drawTile(BuiltBuffer mesh) {
    //#endif
        //#if MC>=12103 && MC<=12104
		//$$ boolean depth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
		//$$ TILE.startDrawing();
		//$$ RenderSystem.disableDepthTest();
		//$$ RenderSystem.setShader(tileProgram);
		//$$ BufferRenderer.drawWithGlobalProgram(mesh);
		//$$ TILE.endDrawing();
		//$$ if (depth) {
			//$$ RenderSystem.enableDepthTest();
		//$$ }
        //#endif
    //#if MC<=11802
	//$$ static void drawTile(BufferBuilder mesh) {
    //#endif
        //#if MC<=12101
		//$$ draw(TILE, mesh);
        //#endif
    //#if MC<=12105
	//$$ }
//$$
    //#endif
    //#if MC>=12001 && MC<=12105
	//$$ static void drawTileNight(BuiltBuffer mesh) {
    //#endif
        //#if MC==12105
		//$$ TILE_NIGHT.draw(mesh);
        //#endif
        //#if MC>=12103 && MC<=12104
		//$$ boolean depth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
		//$$ TILE_NIGHT.startDrawing();
		//$$ RenderSystem.disableDepthTest();
		//$$ RenderSystem.setShader(tileNightProgram);
		//$$ BufferRenderer.drawWithGlobalProgram(mesh);
		//$$ TILE_NIGHT.endDrawing();
		//$$ if (depth) {
			//$$ RenderSystem.enableDepthTest();
		//$$ }
        //#endif
    //#if MC<=11802
	//$$ static void drawTileNight(BufferBuilder mesh) {
    //#endif
        //#if MC<=12101
		//$$ draw(TILE_NIGHT, mesh);
        //#endif
    //#if MC<=12105
	//$$ }
    //#endif
    //#if MC>=12001 && MC<=12105
	//$$ static void drawBalanced(BuiltBuffer mesh) {
    //#endif
    //#if MC==12105
		//$$ BALANCED.draw(mesh);
	//$$ }
//$$
	//$$ static void draw(RenderLayer type, BuiltBuffer mesh) {
		//$$ type.draw(mesh);
	//$$ }
//$$
	//$$ static void drawFog(BuiltBuffer mesh) {
		//$$ FOG.draw(mesh);
	//$$ }
//$$
	//$$ static boolean fogLayerReady() {
		//$$ return RenderSystem.getDevice().precompilePipeline(FOG_LAYER_PIPELINE).isValid();
	//$$ }
//$$
	//$$ // Into a FogLayer texture, with the textures bound in slots 0 to 2: a pass of its own.
	//$$ static void drawFogLayer(BuiltBuffer mesh, com.mojang.blaze3d.textures.GpuTexture into) {
		//$$ com.mojang.blaze3d.buffers.GpuBuffer vertices = FOG_LAYER_PIPELINE.getVertexFormat().uploadImmediateVertexBuffer(mesh.getBuffer());
		//$$ RenderSystem.ShapeIndexBuffer indices = RenderSystem.getSequentialBuffer(VertexFormat.DrawMode.QUADS);
		//$$ int count = mesh.getDrawParameters().indexCount();
		//$$ com.mojang.blaze3d.buffers.GpuBuffer indexBuffer = indices.getIndexBuffer(count);
		//$$ try (com.mojang.blaze3d.systems.RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(into, java.util.OptionalInt.of(0))) {
			//$$ pass.setPipeline(FOG_LAYER_PIPELINE);
			//$$ pass.setVertexBuffer(0, vertices);
			//$$ for (int slot = 0; slot < 3; slot++) {
				//$$ com.mojang.blaze3d.textures.GpuTexture texture = RenderSystem.getShaderTexture(slot);
				//$$ if (texture != null) {
					//$$ pass.bindSampler("Sampler" + slot, texture);
				//$$ }
			//$$ }
			//$$ pass.setIndexBuffer(indexBuffer, indices.getIndexType());
			//$$ pass.drawIndexed(0, count);
    //#endif
        //#if MC>=12103 && MC<=12104
		//$$ boolean depth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
		//$$ BALANCED.startDrawing();
		//$$ RenderSystem.disableDepthTest();
		//$$ RenderSystem.setShader(balancedProgram);
		//$$ BufferRenderer.drawWithGlobalProgram(mesh);
		//$$ BALANCED.endDrawing();
		//$$ if (depth) {
			//$$ RenderSystem.enableDepthTest();
        //#endif
        //#if MC>=12103 && MC<=12105
		//$$ }
        //#endif
    //#if MC==12105
		//$$ mesh.close();
	//$$ }
//$$
	//$$ static void drawTile(BuiltBuffer mesh) {
		//$$ TILE.draw(mesh);
    //#endif
    //#if MC<=11802
	//$$ static void drawBalanced(BufferBuilder mesh) {
    //#endif
        //#if MC<=12101
		//$$ draw(BALANCED, mesh);
        //#endif
    //#if MC<=12105
	//$$ }
//$$
	//$$ private LegacyShaders() {
    //#endif
        //#if MC<=12006
		//$$ super("diorama", VertexFormats.POSITION, VertexFormat.DrawMode.QUADS, 0, false, false, () -> {}, () -> {});
        //#endif
//#if MC<=12105
	//$$ }
//$$ }
//#endif
