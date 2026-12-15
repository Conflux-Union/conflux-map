//#if MC<=12105
//$$ package cn.net.rms.confluxmap.relief.render.gpu;
//$$
//$$ import com.mojang.blaze3d.systems.RenderSystem;
//$$ import net.minecraft.client.render.BufferBuilder;
//$$ import net.minecraft.client.render.VertexFormats;
//$$ import net.minecraft.client.render.Tessellator;
//#endif
//#if MC==12105
//$$ import com.mojang.blaze3d.vertex.VertexFormat;
//#endif
//#if MC<=12104
//$$ import net.minecraft.client.render.VertexFormat;
//#endif
//#if MC>=12001 && MC<=12105
//$$ import net.minecraft.client.gui.DrawContext;
//#endif
//#if MC<=11802
//$$ import cn.net.rms.confluxmap.mc.ui.GuiDraw;
//#endif
//#if MC<=12105
//$$ import net.minecraft.client.network.AbstractClientPlayerEntity;
//$$ import net.minecraft.util.Identifier;
//#endif
//#if MC>=12001 && MC<=12105
//$$ import org.joml.Matrix4f;
//#endif
//#if MC==12105
//$$ import com.mojang.blaze3d.textures.GpuTexture;
//$$ import net.minecraft.client.MinecraftClient;
//#endif
//#if MC<=11802
//$$ import net.minecraft.util.math.Matrix4f;
//#endif
//#if MC<=12105
//$$
//$$ // The MapCanvas before 1.21.6, whose GUI draws straight away (or in batches it can flush) rather
//$$ // than through render state: each shape is a small mesh drawn at once through LegacyShaders, with
//$$ // its textures bound by hand. The GUI's scissor is already applied to such draws.
//$$ final class ImmediateCanvas implements MapCanvas {
//#endif
    //#if MC>=12001 && MC<=12105
	//$$ private final DrawContext graphics;
    //#endif
    //#if MC<=11802
	//$$ private final GuiDraw graphics;
    //#endif
    //#if MC>=12001 && MC<=12105
	//$$ ImmediateCanvas(DrawContext graphics) {
    //#endif
    //#if MC<=11802
	//$$ ImmediateCanvas(GuiDraw graphics) {
    //#endif
    //#if MC<=12105
		//$$ this.graphics = graphics;
	//$$ }
//$$
	//$$ @Override
	//$$ public void quad(MapTexture texture, Sampling sampling, float[] corners, float[] uvs, int argb) {
		//$$ BufferBuilder mesh = this.begin(VertexFormats.POSITION_TEXTURE_COLOR);
    //#endif
        //#if MC>=12001 && MC<=12105
		//$$ Matrix4f pose = this.graphics.getMatrices().peek().getPositionMatrix();
        //#endif
        //#if MC==11802
		//$$ Matrix4f pose = this.graphics.matrices().peek().getPositionMatrix();
        //#endif
        //#if MC==11701
		//$$ Matrix4f pose = this.graphics.matrices().peek().getModel();
        //#endif
        //#if MC<=12105
		//$$ for (int i = 0; i < corners.length / 2; i++) {
        //#endif
            //#if MC>=12101 && MC<=12105
			//$$ mesh.vertex(pose, corners[i * 2], corners[i * 2 + 1], 0).texture(uvs[i * 2], uvs[i * 2 + 1]).color(argb);
            //#endif
            //#if MC<=12006
			//$$ // Before 1.21 the vertex setters had other names, and each vertex was ended by hand.
            //#endif
            //#if MC>=11802 && MC<=12006
			//$$ mesh.vertex(pose, corners[i * 2], corners[i * 2 + 1], 0).texture(uvs[i * 2], uvs[i * 2 + 1]).color(argb).next();
            //#endif
            //#if MC==11701
			//$$ mesh.vertex(pose, corners[i * 2], corners[i * 2 + 1], 0).texture(uvs[i * 2], uvs[i * 2 + 1]).color((argb >> 16) & 255, (argb >> 8) & 255, argb & 255, argb >>> 24).next();
            //#endif
        //#if MC<=12105
		//$$ }
		//$$ ((LegacyTexture) texture).bind(0, sampling);
		//$$ // Without the shader the tile is sampled the way it's bound, a little softer.
		//$$ if (sampling == Sampling.TILE_AREA && LegacyShaders.tileReady()) {
        //#endif
            //#if MC>=12001 && MC<=12105
			//$$ LegacyShaders.drawTile(mesh.end());
            //#endif
            //#if MC<=11802
			//$$ LegacyShaders.drawTile(mesh);
            //#endif
        //#if MC<=12105
		//$$ } else {
        //#endif
            //#if MC>=12001 && MC<=12105
			//$$ LegacyShaders.draw(LegacyShaders.TEXTURED, mesh.end());
            //#endif
            //#if MC<=11802
			//$$ LegacyShaders.draw(LegacyShaders.TEXTURED, mesh);
            //#endif
    //#if MC<=12105
		//$$ }
		//$$ unbind(0);
	//$$ }
//$$
	//$$ @Override
	//$$ public void balanced(MapTexture tile, MapTexture light, float[] corners, float[] uvs, int params) {
		//$$ if (!LegacyShaders.balancedReady()) {
			//$$ this.quad(tile, Sampling.CLAMP_CRISP, corners, uvs, (params & 0xff000000) | 0xffffff);
			//$$ return;
		//$$ }
		//$$ BufferBuilder mesh = this.begin(VertexFormats.POSITION_TEXTURE_COLOR);
    //#endif
        //#if MC>=12001 && MC<=12105
		//$$ Matrix4f pose = this.graphics.getMatrices().peek().getPositionMatrix();
        //#endif
        //#if MC==11802
		//$$ Matrix4f pose = this.graphics.matrices().peek().getPositionMatrix();
        //#endif
        //#if MC==11701
		//$$ Matrix4f pose = this.graphics.matrices().peek().getModel();
        //#endif
        //#if MC<=12105
		//$$ for (int i = 0; i < corners.length / 2; i++) {
        //#endif
            //#if MC>=12101 && MC<=12105
			//$$ mesh.vertex(pose, corners[i * 2], corners[i * 2 + 1], 0).texture(uvs[i * 2], uvs[i * 2 + 1]).color(params);
            //#endif
            //#if MC>=11802 && MC<=12006
			//$$ mesh.vertex(pose, corners[i * 2], corners[i * 2 + 1], 0).texture(uvs[i * 2], uvs[i * 2 + 1]).color(params).next();
            //#endif
            //#if MC==11701
			//$$ mesh.vertex(pose, corners[i * 2], corners[i * 2 + 1], 0).texture(uvs[i * 2], uvs[i * 2 + 1]).color((params >> 16) & 255, (params >> 8) & 255, params & 255, params >>> 24).next();
            //#endif
        //#if MC<=12105
		//$$ }
		//$$ ((LegacyTexture) tile).bind(0, Sampling.CLAMP_CRISP);
		//$$ ((LegacyTexture) light).bind(1, Sampling.TILE_SMOOTH);
        //#endif
        //#if MC>=12001 && MC<=12105
		//$$ LegacyShaders.drawBalanced(mesh.end());
        //#endif
        //#if MC<=11802
		//$$ LegacyShaders.drawBalanced(mesh);
        //#endif
    //#if MC<=12105
		//$$ unbind(0);
		//$$ unbind(1);
	//$$ }
//$$
	//$$ @Override
	//$$ public void nightTile(MapTexture tile, Sampling sampling, MapTexture light, float[] corners, float[] uvs, int params) {
		//$$ if (!LegacyShaders.tileNightReady()) {
			//$$ this.quad(tile, sampling, corners, uvs, cn.net.rms.confluxmap.relief.render.NightLook.tintOf(params));
			//$$ return;
		//$$ }
		//$$ BufferBuilder mesh = this.begin(VertexFormats.POSITION_TEXTURE_COLOR);
    //#endif
        //#if MC>=12001 && MC<=12105
		//$$ Matrix4f pose = this.graphics.getMatrices().peek().getPositionMatrix();
        //#endif
        //#if MC==11802
		//$$ Matrix4f pose = this.graphics.matrices().peek().getPositionMatrix();
        //#endif
        //#if MC==11701
		//$$ Matrix4f pose = this.graphics.matrices().peek().getModel();
        //#endif
        //#if MC<=12105
		//$$ for (int i = 0; i < corners.length / 2; i++) {
        //#endif
            //#if MC>=12101 && MC<=12105
			//$$ mesh.vertex(pose, corners[i * 2], corners[i * 2 + 1], 0).texture(uvs[i * 2], uvs[i * 2 + 1]).color(params);
            //#endif
            //#if MC>=11802 && MC<=12006
			//$$ mesh.vertex(pose, corners[i * 2], corners[i * 2 + 1], 0).texture(uvs[i * 2], uvs[i * 2 + 1]).color(params).next();
            //#endif
            //#if MC==11701
			//$$ mesh.vertex(pose, corners[i * 2], corners[i * 2 + 1], 0).texture(uvs[i * 2], uvs[i * 2 + 1]).color((params >> 16) & 255, (params >> 8) & 255, params & 255, params >>> 24).next();
            //#endif
        //#if MC<=12105
		//$$ }
		//$$ ((LegacyTexture) tile).bind(0, sampling);
		//$$ ((LegacyTexture) light).bind(1, Sampling.TILE_SMOOTH);
        //#endif
        //#if MC>=12001 && MC<=12105
		//$$ LegacyShaders.drawTileNight(mesh.end());
        //#endif
        //#if MC<=11802
		//$$ LegacyShaders.drawTileNight(mesh);
        //#endif
    //#if MC<=12105
		//$$ unbind(0);
		//$$ unbind(1);
	//$$ }
//$$
	//$$ @Override
	//$$ public void solid(float[] corners, int argb) {
		//$$ BufferBuilder mesh = this.begin(VertexFormats.POSITION_COLOR);
    //#endif
        //#if MC>=12001 && MC<=12105
		//$$ Matrix4f pose = this.graphics.getMatrices().peek().getPositionMatrix();
        //#endif
        //#if MC==11802
		//$$ Matrix4f pose = this.graphics.matrices().peek().getPositionMatrix();
        //#endif
        //#if MC==11701
		//$$ Matrix4f pose = this.graphics.matrices().peek().getModel();
        //#endif
        //#if MC<=12105
		//$$ for (int i = 0; i < corners.length / 2; i++) {
        //#endif
            //#if MC>=12101 && MC<=12105
			//$$ mesh.vertex(pose, corners[i * 2], corners[i * 2 + 1], 0).color(argb);
            //#endif
            //#if MC>=11802 && MC<=12006
			//$$ mesh.vertex(pose, corners[i * 2], corners[i * 2 + 1], 0).color(argb).next();
            //#endif
            //#if MC==11701
			//$$ mesh.vertex(pose, corners[i * 2], corners[i * 2 + 1], 0).color((argb >> 16) & 255, (argb >> 8) & 255, argb & 255, argb >>> 24).next();
            //#endif
        //#if MC<=12105
		//$$ }
        //#endif
        //#if MC>=12001 && MC<=12105
		//$$ LegacyShaders.draw(LegacyShaders.SOLID, mesh.end());
        //#endif
        //#if MC<=11802
		//$$ LegacyShaders.draw(LegacyShaders.SOLID, mesh);
        //#endif
    //#if MC<=12105
	//$$ }
//$$
	//$$ @Override
	//$$ public void blit(Identifier texture, int x, int y, int u, int v, int w, int h, int texW, int texH, int argb) {
		//$$ this.gameRect(texture, x, y, x + w, y + h, (float) u / texW, (float) v / texH, (float) (u + w) / texW, (float) (v + h) / texH, argb);
	//$$ }
//$$
	//$$ @Override
	//$$ public void solids(float[] xyz, int[] colors, int quads) {
		//$$ BufferBuilder mesh = this.begin(VertexFormats.POSITION_COLOR);
		//$$ for (int i = 0; i < quads * 4; i++) {
    //#endif
            //#if MC>=12101 && MC<=12105
			//$$ mesh.vertex(xyz[i * 3], xyz[i * 3 + 1], xyz[i * 3 + 2]).color(colors[i / 4]);
            //#endif
            //#if MC>=11802 && MC<=12006
			//$$ mesh.vertex(xyz[i * 3], xyz[i * 3 + 1], xyz[i * 3 + 2]).color(colors[i / 4]).next();
            //#endif
            //#if MC==11701
			//$$ mesh.vertex(xyz[i * 3], xyz[i * 3 + 1], xyz[i * 3 + 2]).color((colors[i / 4] >> 16) & 255, (colors[i / 4] >> 8) & 255, colors[i / 4] & 255, colors[i / 4] >>> 24).next();
            //#endif
        //#if MC<=12105
		//$$ }
        //#endif
        //#if MC>=12001 && MC<=12105
		//$$ LegacyShaders.draw(LegacyShaders.SOLID, mesh.end());
        //#endif
        //#if MC<=11802
		//$$ LegacyShaders.draw(LegacyShaders.SOLID, mesh);
        //#endif
    //#if MC<=12105
	//$$ }
//$$
	//$$ @Override
	//$$ public void blits(Identifier texture, float[] xyz, float[] uvs, int[] colors, int quads) {
		//$$ BufferBuilder mesh = this.mesh(xyz, uvs, colors, quads);
    //#endif
        //#if MC==12105
		//$$ RenderSystem.setShaderTexture(0, MinecraftClient.getInstance().getTextureManager().getTexture(texture).getGlTexture());
        //#endif
        //#if MC<=12104
		//$$ RenderSystem.setShaderTexture(0, texture);
        //#endif
        //#if MC>=12001 && MC<=12105
		//$$ LegacyShaders.draw(LegacyShaders.TEXTURED, mesh.end());
        //#endif
        //#if MC<=11802
		//$$ LegacyShaders.draw(LegacyShaders.TEXTURED, mesh);
        //#endif
    //#if MC<=12105
		//$$ unbind(0);
	//$$ }
//$$
	//$$ @Override
	//$$ public void rects(MapTexture texture, Sampling sampling, float[] xyz, float[] uvs, int[] colors, int quads) {
		//$$ BufferBuilder mesh = this.mesh(xyz, uvs, colors, quads);
		//$$ ((LegacyTexture) texture).bind(0, sampling);
    //#endif
        //#if MC>=12001 && MC<=12105
		//$$ LegacyShaders.draw(LegacyShaders.TEXTURED, mesh.end());
        //#endif
        //#if MC<=11802
		//$$ LegacyShaders.draw(LegacyShaders.TEXTURED, mesh);
        //#endif
    //#if MC<=12105
		//$$ unbind(0);
	//$$ }
//$$
	//$$ // Textured quads whose corners are already in GUI coordinates.
	//$$ private BufferBuilder mesh(float[] xyz, float[] uvs, int[] colors, int quads) {
		//$$ BufferBuilder mesh = this.begin(VertexFormats.POSITION_TEXTURE_COLOR);
		//$$ for (int i = 0; i < quads * 4; i++) {
    //#endif
            //#if MC>=12101 && MC<=12105
			//$$ mesh.vertex(xyz[i * 3], xyz[i * 3 + 1], xyz[i * 3 + 2]).texture(uvs[i * 2], uvs[i * 2 + 1]).color(colors[i / 4]);
            //#endif
            //#if MC>=11802 && MC<=12006
			//$$ mesh.vertex(xyz[i * 3], xyz[i * 3 + 1], xyz[i * 3 + 2]).texture(uvs[i * 2], uvs[i * 2 + 1]).color(colors[i / 4]).next();
            //#endif
            //#if MC==11701
			//$$ mesh.vertex(xyz[i * 3], xyz[i * 3 + 1], xyz[i * 3 + 2]).texture(uvs[i * 2], uvs[i * 2 + 1]).color((colors[i / 4] >> 16) & 255, (colors[i / 4] >> 8) & 255, colors[i / 4] & 255, colors[i / 4] >>> 24).next();
            //#endif
    //#if MC<=12105
		//$$ }
		//$$ return mesh;
	//$$ }
//$$
	//$$ @Override
	//$$ public void playerFace(AbstractClientPlayerEntity player, int x, int y, int size, int argb) {
		//$$ // The face and the hat layer over it, as vanilla's PlayerFaceRenderer cuts them from a skin.
    //#endif
        //#if MC>=12006 && MC<=12105
		//$$ Identifier skin = player.getSkinTextures().texture();
        //#endif
        //#if MC<=12001
		//$$ Identifier skin = player.getSkinTexture();
        //#endif
    //#if MC<=12105
		//$$ this.gameRect(skin, x, y, x + size, y + size, 8 / 64.0F, 8 / 64.0F, 16 / 64.0F, 16 / 64.0F, argb);
		//$$ this.gameRect(skin, x, y, x + size, y + size, 40 / 64.0F, 8 / 64.0F, 48 / 64.0F, 16 / 64.0F, argb);
	//$$ }
//$$
	//$$ @Override
	//$$ public void fog(MapTexture mask, MapTexture noise, MapTexture detail, float[] corners, float[] uvs, int x, int y, int width, int height, int params) {
		//$$ if (!LegacyShaders.fogReady()) {
			//$$ return;
		//$$ }
		//$$ BufferBuilder mesh = this.begin(VertexFormats.POSITION_TEXTURE_COLOR);
    //#endif
        //#if MC>=12001 && MC<=12105
		//$$ Matrix4f pose = this.graphics.getMatrices().peek().getPositionMatrix();
        //#endif
        //#if MC==11802
		//$$ Matrix4f pose = this.graphics.matrices().peek().getPositionMatrix();
        //#endif
        //#if MC==11701
		//$$ Matrix4f pose = this.graphics.matrices().peek().getModel();
        //#endif
        //#if MC<=12105
		//$$ for (int i = 0; i < corners.length / 2; i++) {
        //#endif
            //#if MC>=12101 && MC<=12105
			//$$ mesh.vertex(pose, corners[i * 2], corners[i * 2 + 1], 0).texture(uvs[i * 2], uvs[i * 2 + 1]).color(params);
            //#endif
            //#if MC>=11802 && MC<=12006
			//$$ mesh.vertex(pose, corners[i * 2], corners[i * 2 + 1], 0).texture(uvs[i * 2], uvs[i * 2 + 1]).color(params).next();
            //#endif
            //#if MC==11701
			//$$ mesh.vertex(pose, corners[i * 2], corners[i * 2 + 1], 0).texture(uvs[i * 2], uvs[i * 2 + 1]).color((params >> 16) & 255, (params >> 8) & 255, params & 255, params >>> 24).next();
            //#endif
        //#if MC<=12105
		//$$ }
		//$$ ((LegacyTexture) mask).bind(0, Sampling.CLAMP_LINEAR);
		//$$ ((LegacyTexture) noise).bind(1, Sampling.REPEAT_LINEAR);
		//$$ ((LegacyTexture) detail).bind(2, Sampling.CLAMP_LINEAR);
        //#endif
        //#if MC>=12001 && MC<=12105
		//$$ LegacyShaders.drawFog(mesh.end());
        //#endif
        //#if MC<=11802
		//$$ LegacyShaders.drawFog(mesh);
        //#endif
    //#if MC<=12105
		//$$ unbind(0);
		//$$ unbind(1);
		//$$ unbind(2);
	//$$ }
//$$
	//$$ // FogLayer before 1.21.6: the fog drawn into the layer's texture ({@code size} on a side) rather
	//$$ // than the screen, between this canvas's other draws. False if the shader isn't ready.
	//$$ boolean fogLayer(MapTexture target, int size, MapTexture mask, MapTexture noise, MapTexture detail, int width, int height, float u0, float v0, float u1, float v1, int params) {
		//$$ if (!LegacyShaders.fogReady() || !LegacyShaders.fogLayerReady()) {
			//$$ return false;
		//$$ }
		//$$ BufferBuilder mesh = this.begin(VertexFormats.POSITION_TEXTURE_COLOR);
		//$$ // Counter-clockwise with y up: the quad's top edge (v0) lands in the texture's first row,
		//$$ // where the map reads v 0.
    //#endif
        //#if MC>=12101 && MC<=12105
		//$$ mesh.vertex(0, 0, 0).texture(u0, v0).color(params);
		//$$ mesh.vertex(width, 0, 0).texture(u1, v0).color(params);
		//$$ mesh.vertex(width, height, 0).texture(u1, v1).color(params);
		//$$ mesh.vertex(0, height, 0).texture(u0, v1).color(params);
        //#endif
        //#if MC>=11802 && MC<=12006
		//$$ mesh.vertex(0, 0, 0).texture(u0, v0).color(params).next();
		//$$ mesh.vertex(width, 0, 0).texture(u1, v0).color(params).next();
		//$$ mesh.vertex(width, height, 0).texture(u1, v1).color(params).next();
		//$$ mesh.vertex(0, height, 0).texture(u0, v1).color(params).next();
        //#endif
        //#if MC==11701
		//$$ mesh.vertex(0, 0, 0).texture(u0, v0).color((params >> 16) & 255, (params >> 8) & 255, params & 255, params >>> 24).next();
		//$$ mesh.vertex(width, 0, 0).texture(u1, v0).color((params >> 16) & 255, (params >> 8) & 255, params & 255, params >>> 24).next();
		//$$ mesh.vertex(width, height, 0).texture(u1, v1).color((params >> 16) & 255, (params >> 8) & 255, params & 255, params >>> 24).next();
		//$$ mesh.vertex(0, height, 0).texture(u0, v1).color((params >> 16) & 255, (params >> 8) & 255, params & 255, params >>> 24).next();
        //#endif
        //#if MC<=12105
		//$$ // The layer's own depth as well as its own projection. The GUI's model view moves everything
		//$$ // back by an amount that isn't fixed: NeoForge 1.21.1 to 1.21.4 adds 200 for every HUD layer
		//$$ // mods register, and in a big pack that put the quad past any range chosen here, so nothing
		//$$ // was drawn and the map showed no fog (#383).
        //#endif
        //#if MC>=12001 && MC<=12105
		//$$ Matrix4f ortho = new Matrix4f().setOrtho(0, size, 0, size, 1000, 3000);
        //#endif
        //#if MC>=12006 && MC<=12105
		//$$ RenderSystem.getModelViewStack().pushMatrix();
        //#endif
        //#if MC>=12101 && MC<=12105
		//$$ RenderSystem.getModelViewStack().translation(0, 0, -2000);
        //#endif
        //#if MC==12006
		//$$ RenderSystem.getModelViewStack().identity();
        //#endif
        //#if MC<=11802
		//$$ Matrix4f ortho = Matrix4f.projectionMatrix(0, size, 0, size, 1000, 3000);
        //#endif
        //#if MC<=12001
		//$$ RenderSystem.getModelViewStack().push();
		//$$ RenderSystem.getModelViewStack().loadIdentity();
        //#endif
        //#if MC<=12006
		//$$ RenderSystem.getModelViewStack().translate(0, 0, -2000);
        //#endif
        //#if MC<=12101
		//$$ RenderSystem.applyModelViewMatrix();
        //#endif
        //#if MC<=12105
		//$$ RenderSystem.backupProjectionMatrix();
        //#endif
        //#if MC>=12103 && MC<=12105
		//$$ RenderSystem.setProjectionMatrix(ortho, com.mojang.blaze3d.systems.ProjectionType.ORTHOGRAPHIC);
        //#endif
        //#if MC>=12001 && MC<=12101
		//$$ RenderSystem.setProjectionMatrix(ortho, com.mojang.blaze3d.systems.VertexSorter.BY_Z);
        //#endif
        //#if MC<=11802
		//$$ RenderSystem.setProjectionMatrix(ortho);
        //#endif
        //#if MC<=12105
		//$$ ((LegacyTexture) mask).bind(0, Sampling.CLAMP_LINEAR);
		//$$ ((LegacyTexture) noise).bind(1, Sampling.REPEAT_LINEAR);
		//$$ ((LegacyTexture) detail).bind(2, Sampling.CLAMP_LINEAR);
        //#endif
        //#if MC==12105
		//$$ LegacyShaders.drawFogLayer(mesh.end(), ((BlazeTexture) target).texture());
        //#endif
        //#if MC<=12104
		//$$ // The GUI's scissor is in the screen's pixels: off while drawing into the layer.
		//$$ boolean scissor = org.lwjgl.opengl.GL11.glIsEnabled(org.lwjgl.opengl.GL11.GL_SCISSOR_TEST);
		//$$ org.lwjgl.opengl.GL11.glDisable(org.lwjgl.opengl.GL11.GL_SCISSOR_TEST);
		//$$ int framebuffer = ((GlIdTexture) target).framebuffer();
		//$$ // Binds the layer's framebuffer, then the caller's again.
        //#endif
        //#if MC>=12001 && MC<=12104
		//$$ LegacyShaders.drawFogLayer(mesh.end(), framebuffer, size);
        //#endif
        //#if MC<=11802
		//$$ LegacyShaders.drawFogLayer(mesh, framebuffer, size);
        //#endif
        //#if MC<=12104
		//$$ if (scissor) {
			//$$ org.lwjgl.opengl.GL11.glEnable(org.lwjgl.opengl.GL11.GL_SCISSOR_TEST);
		//$$ }
        //#endif
        //#if MC<=12105
		//$$ unbind(0);
		//$$ unbind(1);
		//$$ unbind(2);
		//$$ RenderSystem.restoreProjectionMatrix();
        //#endif
        //#if MC>=12006 && MC<=12105
		//$$ RenderSystem.getModelViewStack().popMatrix();
        //#endif
        //#if MC<=12001
		//$$ RenderSystem.getModelViewStack().pop();
        //#endif
        //#if MC<=12101
		//$$ RenderSystem.applyModelViewMatrix();
        //#endif
    //#if MC<=12105
		//$$ return true;
	//$$ }
//$$
	//$$ // A rectangle of a game texture (a skin), sampled the way the game set that texture up.
	//$$ private void gameRect(Identifier texture, float x0, float y0, float x1, float y1, float u0, float v0, float u1, float v1, int argb) {
		//$$ BufferBuilder mesh = this.begin(VertexFormats.POSITION_TEXTURE_COLOR);
		//$$ this.rect(mesh, x0, y0, x1, y1, u0, v0, u1, v1, argb);
    //#endif
        //#if MC==12105
		//$$ RenderSystem.setShaderTexture(0, MinecraftClient.getInstance().getTextureManager().getTexture(texture).getGlTexture());
        //#endif
        //#if MC<=12104
		//$$ RenderSystem.setShaderTexture(0, texture);
        //#endif
        //#if MC>=12001 && MC<=12105
		//$$ LegacyShaders.draw(LegacyShaders.TEXTURED, mesh.end());
        //#endif
        //#if MC<=11802
		//$$ LegacyShaders.draw(LegacyShaders.TEXTURED, mesh);
        //#endif
    //#if MC<=12105
		//$$ unbind(0);
	//$$ }
//$$
	//$$ private void rect(BufferBuilder mesh, float x0, float y0, float x1, float y1, float u0, float v0, float u1, float v1, int argb) {
    //#endif
        //#if MC>=12001 && MC<=12105
		//$$ Matrix4f pose = this.graphics.getMatrices().peek().getPositionMatrix();
        //#endif
        //#if MC>=12101 && MC<=12105
		//$$ mesh.vertex(pose, x0, y0, 0).texture(u0, v0).color(argb);
		//$$ mesh.vertex(pose, x0, y1, 0).texture(u0, v1).color(argb);
		//$$ mesh.vertex(pose, x1, y1, 0).texture(u1, v1).color(argb);
		//$$ mesh.vertex(pose, x1, y0, 0).texture(u1, v0).color(argb);
        //#endif
        //#if MC==11802
		//$$ Matrix4f pose = this.graphics.matrices().peek().getPositionMatrix();
        //#endif
        //#if MC>=11802 && MC<=12006
		//$$ mesh.vertex(pose, x0, y0, 0).texture(u0, v0).color(argb).next();
		//$$ mesh.vertex(pose, x0, y1, 0).texture(u0, v1).color(argb).next();
		//$$ mesh.vertex(pose, x1, y1, 0).texture(u1, v1).color(argb).next();
		//$$ mesh.vertex(pose, x1, y0, 0).texture(u1, v0).color(argb).next();
        //#endif
        //#if MC==11701
		//$$ Matrix4f pose = this.graphics.matrices().peek().getModel();
		//$$ mesh.vertex(pose, x0, y0, 0).texture(u0, v0).color((argb >> 16) & 255, (argb >> 8) & 255, argb & 255, argb >>> 24).next();
		//$$ mesh.vertex(pose, x0, y1, 0).texture(u0, v1).color((argb >> 16) & 255, (argb >> 8) & 255, argb & 255, argb >>> 24).next();
		//$$ mesh.vertex(pose, x1, y1, 0).texture(u1, v1).color((argb >> 16) & 255, (argb >> 8) & 255, argb & 255, argb >>> 24).next();
		//$$ mesh.vertex(pose, x1, y0, 0).texture(u1, v0).color((argb >> 16) & 255, (argb >> 8) & 255, argb & 255, argb >>> 24).next();
        //#endif
    //#if MC<=12105
	//$$ }
//$$
	//$$ private BufferBuilder begin(VertexFormat format) {
		//$$ // Draws the fills and text the GUI has batched so far first, so they stay underneath.
    //#endif
        //#if MC>=12001 && MC<=12105
		//$$ this.graphics.draw();
        //#endif
        //#if MC>=12101 && MC<=12105
		//$$ return Tessellator.getInstance().begin(VertexFormat.DrawMode.QUADS, format);
        //#endif
        //#if MC<=12006
		//$$ // Before 1.21 the tesselator had one builder, begun again for each mesh.
		//$$ BufferBuilder mesh = Tessellator.getInstance().getBuffer();
		//$$ mesh.begin(VertexFormat.DrawMode.QUADS, format);
		//$$ return mesh;
        //#endif
    //#if MC<=12105
	//$$ }
//$$
	//$$ // Clears a texture slot after a draw, so a later vanilla draw doesn't pick up our texture.
	//$$ private static void unbind(int slot) {
    //#endif
        //#if MC==12105
		//$$ RenderSystem.setShaderTexture(slot, (GpuTexture) null);
        //#endif
        //#if MC<=12104
		//$$ RenderSystem.setShaderTexture(slot, 0);
        //#endif
//#if MC<=12105
	//$$ }
//$$ }
//#endif
