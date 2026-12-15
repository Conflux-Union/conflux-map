//#if MC>=12108
package cn.net.rms.confluxmap.relief.render.gpu;

import cn.net.rms.confluxmap.relief.render.DioramaPipelines;
import cn.net.rms.confluxmap.relief.render.QuadElement;
import cn.net.rms.confluxmap.relief.render.QuadsElement;
//#endif
//#if MC>=260102
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.PlayerFaceExtractor;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.player.AbstractClientPlayer;
//#endif
//#if MC==260400
//$$ import net.minecraft.client.gui.GuiPipeline;
//$$ import net.minecraft.client.renderer.texture.TextureHandle;
//#endif
//#if MC>=260102 && MC<=260300
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.AbstractTexture;
//#endif
//#if MC>=260102
import net.minecraft.resources.Identifier;
//#endif
//#if MC>=12108 && MC<=12111
//$$ import net.minecraft.client.MinecraftClient;
//$$ import net.minecraft.client.gui.DrawContext;
//$$ import net.minecraft.client.gui.PlayerSkinDrawer;
//$$ import net.minecraft.client.gui.ScreenRect;
//$$ import net.minecraft.client.texture.TextureSetup;
//$$ import net.minecraft.client.network.AbstractClientPlayerEntity;
//$$ import net.minecraft.client.gl.RenderPipelines;
//$$ import net.minecraft.client.texture.AbstractTexture;
//$$ import net.minecraft.util.Identifier;
//#endif
//#if MC>=12108
import org.joml.Matrix3x2f;

// The MapCanvas from 1.21.6 on: every shape is a GUI element submitted to the frame's render state.
final class StateCanvas implements MapCanvas {
//#endif
    //#if MC==260400
	//$$ private static final GuiPipeline TILE = GuiPipeline.of(() -> DioramaPipelines.TILE);
    //#endif
    //#if MC>=12108 && MC<=12111
	//$$ private final DrawContext graphics;
    //#endif
//#if MC==260400
	//$$ private static final GuiPipeline TILE_NIGHT = GuiPipeline.of(() -> DioramaPipelines.TILE_NIGHT);
//$$
	//$$ private static final GuiPipeline FOG = GuiPipeline.of(() -> DioramaPipelines.FOG);
//$$
	//$$ private static final GuiPipeline BALANCED = GuiPipeline.of(() -> DioramaPipelines.BALANCED);
//#endif
    //#if MC>=260102
	private final GuiGraphicsExtractor graphics;

	StateCanvas(GuiGraphicsExtractor graphics) {
    //#endif
    //#if MC>=12108 && MC<=12111
	//$$ StateCanvas(DrawContext graphics) {
    //#endif
    //#if MC>=12108
		this.graphics = graphics;
	}

	@Override
	public void quad(MapTexture texture, Sampling sampling, float[] corners, float[] uvs, int argb) {
    //#endif
        //#if MC>=260102
		this.graphics.guiRenderState.addGuiElement(QuadElement.of(
        //#endif
            //#if MC==260400
			//$$ sampling == Sampling.TILE_AREA ? TILE : GuiPipeline.TEXTURED,
            //#endif
        //#if MC>=12108 && MC<=12111
		//$$ this.graphics.state.addSimpleElement(QuadElement.of(
        //#endif
            //#if MC>=12108 && MC<=260300
			sampling == Sampling.TILE_AREA ? DioramaPipelines.TILE : RenderPipelines.GUI_TEXTURED,
            //#endif
            //#if MC>=12108
			((StateTexture) texture).single(sampling),
            //#endif
            //#if MC>=260102
			new Matrix3x2f(this.graphics.pose()),
            //#endif
            //#if MC>=12108 && MC<=12111
			//$$ new Matrix3x2f(this.graphics.getMatrices()),
            //#endif
            //#if MC>=12108
			corners,
			uvs,
			argb,
            //#endif
            //#if MC>=260102
			this.graphics.scissorStack.peek()
            //#endif
            //#if MC>=12108 && MC<=12111
			//$$ this.graphics.scissorStack.peekLast()
            //#endif
    //#if MC>=12108
		));
	}

	@Override
	public void balanced(MapTexture surface, MapTexture detail, float[] corners, float[] uvs, int params) {
    //#endif
        //#if MC>=260102
        graphics.guiRenderState.addGuiElement(QuadElement.of(
        //#endif
            //#if MC==260400
            //$$ BALANCED,
            //#endif
        //#if MC>=12108 && MC<=12111
        //$$ graphics.state.addSimpleElement(QuadElement.of(
        //#endif
            //#if MC>=12108 && MC<=260300
            DioramaPipelines.BALANCED,
            //#endif
            //#if MC>=12108
            StateTexture.pair((StateTexture)surface, Sampling.CLAMP_CRISP, (StateTexture)detail, Sampling.TILE_SMOOTH),
            //#endif
            //#if MC>=260102
            new Matrix3x2f(graphics.pose()), corners, uvs, params, graphics.scissorStack.peek()
            //#endif
            //#if MC>=12108 && MC<=12111
            //$$ new Matrix3x2f(graphics.getMatrices()), corners, uvs, params, graphics.scissorStack.peekLast()
            //#endif
    //#if MC>=12108
        ));
    }

	@Override
	public void nightTile(MapTexture tile, Sampling sampling, MapTexture light, float[] corners, float[] uvs, int params) {
    //#endif
        //#if MC>=260102
		this.graphics.guiRenderState.addGuiElement(QuadElement.of(
        //#endif
            //#if MC==260400
			//$$ TILE_NIGHT,
            //#endif
        //#if MC>=12108 && MC<=12111
		//$$ this.graphics.state.addSimpleElement(QuadElement.of(
        //#endif
            //#if MC>=12108 && MC<=260300
			DioramaPipelines.TILE_NIGHT,
            //#endif
            //#if MC>=12108
			StateTexture.pair((StateTexture) tile, sampling, (StateTexture) light, Sampling.TILE_SMOOTH),
            //#endif
            //#if MC>=260102
			new Matrix3x2f(this.graphics.pose()),
            //#endif
            //#if MC>=12108 && MC<=12111
			//$$ new Matrix3x2f(this.graphics.getMatrices()),
            //#endif
            //#if MC>=12108
			corners,
			uvs,
			params,
            //#endif
            //#if MC>=260102
			this.graphics.scissorStack.peek()
            //#endif
            //#if MC>=12108 && MC<=12111
			//$$ this.graphics.scissorStack.peekLast()
            //#endif
    //#if MC>=12108
		));
	}

	@Override
	public void solid(float[] corners, int argb) {
    //#endif
        //#if MC>=260102
		this.graphics.guiRenderState.addGuiElement(QuadElement.of(
        //#endif
            //#if MC==260400
			//$$ GuiPipeline.DEFAULT,
            //#endif
        //#if MC>=12108 && MC<=12111
		//$$ this.graphics.state.addSimpleElement(QuadElement.of(
        //#endif
            //#if MC>=12108 && MC<=260300
			RenderPipelines.GUI,
            //#endif
            //#if MC>=260102
			TextureSetup.noTexture(),
			new Matrix3x2f(this.graphics.pose()),
            //#endif
            //#if MC>=12108 && MC<=12111
			//$$ TextureSetup.empty(),
			//$$ new Matrix3x2f(this.graphics.getMatrices()),
            //#endif
            //#if MC>=12108
			corners,
			null,
			argb,
            //#endif
            //#if MC>=260102
			this.graphics.scissorStack.peek()
            //#endif
            //#if MC>=12108 && MC<=12111
			//$$ this.graphics.scissorStack.peekLast()
            //#endif
    //#if MC>=12108
		));
	}

	@Override
	public void blit(Identifier texture, int x, int y, int u, int v, int w, int h, int texW, int texH, int argb) {
    //#endif
        //#if MC==260400
		//$$ this.graphics.blit(GuiPipeline.TEXTURED, texture, x, y, u, v, w, h, w, h, texW, texH, argb);
        //#endif
        //#if MC>=260102 && MC<=260300
		this.graphics.blit(RenderPipelines.GUI_TEXTURED, texture, x, y, u, v, w, h, w, h, texW, texH, argb);
        //#endif
        //#if MC>=12108 && MC<=12111
		//$$ this.graphics.drawTexture(RenderPipelines.GUI_TEXTURED, texture, x, y, u, v, w, h, w, h, texW, texH, argb);
        //#endif
    //#if MC>=12108
	}

	@Override
	public void solids(float[] xyz, int[] colors, int quads) {
    //#endif
        //#if MC>=260102
		this.graphics.guiRenderState.addGuiElement(QuadsElement.of(
        //#endif
            //#if MC==260400
			//$$ GuiPipeline.DEFAULT, TextureSetup.noTexture(), xyz, null, colors, quads, this.graphics.scissorStack.peek()
            //#endif
            //#if MC>=260102 && MC<=260300
			RenderPipelines.GUI, TextureSetup.noTexture(), xyz, null, colors, quads, this.graphics.scissorStack.peek()
            //#endif
        //#if MC>=12108 && MC<=12111
		//$$ this.graphics.state.addSimpleElement(QuadsElement.of(
			//$$ RenderPipelines.GUI, TextureSetup.empty(), xyz, null, colors, quads, this.graphics.scissorStack.peekLast()
        //#endif
    //#if MC>=12108
		));
	}

	@Override
	public void blits(Identifier texture, float[] xyz, float[] uvs, int[] colors, int quads) {
		// Set up the way the GUI's own blit sets up a game texture.
    //#endif
        //#if MC==260400
		//$$ TextureHandle gameTexture = Minecraft.getInstance().getTextureManager().getTexture(texture);
		//$$ TextureSetup textures = TextureSetup.singleTexture(gameTexture.textureView(), gameTexture.sampler());
        //#endif
        //#if MC>=260102 && MC<=260300
		AbstractTexture gameTexture = Minecraft.getInstance().getTextureManager().getTexture(texture);
		TextureSetup textures = TextureSetup.singleTexture(gameTexture.getTextureView(), gameTexture.getSampler());
        //#endif
        //#if MC>=260102
		this.graphics.guiRenderState.addGuiElement(QuadsElement.of(
        //#endif
            //#if MC==260400
			//$$ GuiPipeline.TEXTURED, textures, xyz, uvs, colors, quads, this.graphics.scissorStack.peek()
            //#endif
            //#if MC>=260102 && MC<=260300
			RenderPipelines.GUI_TEXTURED, textures, xyz, uvs, colors, quads, this.graphics.scissorStack.peek()
            //#endif
        //#if MC>=12108 && MC<=12111
		//$$ AbstractTexture gameTexture = MinecraftClient.getInstance().getTextureManager().getTexture(texture);
        //#endif
        //#if MC==12111
		//$$ TextureSetup textures = TextureSetup.of(gameTexture.getGlTextureView(), gameTexture.getSampler());
        //#endif
        //#if MC>=12108 && MC<=12109
		//$$ TextureSetup textures = TextureSetup.withoutGlTexture(gameTexture.getGlTextureView());
        //#endif
        //#if MC>=12108 && MC<=12111
		//$$ this.graphics.state.addSimpleElement(QuadsElement.of(
			//$$ RenderPipelines.GUI_TEXTURED, textures, xyz, uvs, colors, quads, this.graphics.scissorStack.peekLast()
        //#endif
    //#if MC>=12108
		));
	}

	@Override
	public void rects(MapTexture texture, Sampling sampling, float[] xyz, float[] uvs, int[] colors, int quads) {
    //#endif
        //#if MC>=260102
		this.graphics.guiRenderState.addGuiElement(QuadsElement.of(
        //#endif
            //#if MC==260400
			//$$ GuiPipeline.TEXTURED, ((StateTexture) texture).single(sampling), xyz, uvs, colors, quads, this.graphics.scissorStack.peek()
            //#endif
            //#if MC>=260102 && MC<=260300
			RenderPipelines.GUI_TEXTURED, ((StateTexture) texture).single(sampling), xyz, uvs, colors, quads, this.graphics.scissorStack.peek()
            //#endif
        //#if MC>=12108 && MC<=12111
		//$$ this.graphics.state.addSimpleElement(QuadsElement.of(
			//$$ RenderPipelines.GUI_TEXTURED, ((StateTexture) texture).single(sampling), xyz, uvs, colors, quads, this.graphics.scissorStack.peekLast()
        //#endif
    //#if MC>=12108
		));
	}

	@Override
	public void solidsKept(float[] xyz, int[] colors, int quads) {
    //#endif
        //#if MC>=260102
		this.graphics.guiRenderState.addGuiElement(QuadsElement.kept(
        //#endif
            //#if MC==260400
			//$$ GuiPipeline.DEFAULT, TextureSetup.noTexture(), xyz, null, colors, quads, this.graphics.scissorStack.peek()
            //#endif
            //#if MC>=260102 && MC<=260300
			RenderPipelines.GUI, TextureSetup.noTexture(), xyz, null, colors, quads, this.graphics.scissorStack.peek()
            //#endif
        //#if MC>=12108 && MC<=12111
		//$$ this.graphics.state.addSimpleElement(QuadsElement.kept(
			//$$ RenderPipelines.GUI, TextureSetup.empty(), xyz, null, colors, quads, this.graphics.scissorStack.peekLast()
        //#endif
    //#if MC>=12108
		));
	}

	@Override
	public void rectsKept(MapTexture texture, Sampling sampling, float[] xyz, float[] uvs, int[] colors, int quads) {
    //#endif
        //#if MC>=260102
		this.graphics.guiRenderState.addGuiElement(QuadsElement.kept(
        //#endif
            //#if MC==260400
			//$$ GuiPipeline.TEXTURED, ((StateTexture) texture).single(sampling), xyz, uvs, colors, quads, this.graphics.scissorStack.peek()
            //#endif
            //#if MC>=260102 && MC<=260300
			RenderPipelines.GUI_TEXTURED, ((StateTexture) texture).single(sampling), xyz, uvs, colors, quads, this.graphics.scissorStack.peek()
            //#endif
        //#if MC>=12108 && MC<=12111
		//$$ this.graphics.state.addSimpleElement(QuadsElement.kept(
			//$$ RenderPipelines.GUI_TEXTURED, ((StateTexture) texture).single(sampling), xyz, uvs, colors, quads, this.graphics.scissorStack.peekLast()
        //#endif
    //#if MC>=12108
		));
	}

	@Override
    //#endif
    //#if MC>=260102
	public void playerFace(AbstractClientPlayer player, int x, int y, int size, int argb) {
		PlayerFaceExtractor.extractRenderState(this.graphics, player.getSkin(), x, y, size, argb);
    //#endif
    //#if MC>=12108 && MC<=12111
	//$$ public void playerFace(AbstractClientPlayerEntity player, int x, int y, int size, int argb) {
    //#endif
        //#if MC>=12109 && MC<=12111
		//$$ PlayerSkinDrawer.draw(this.graphics, player.getSkin(), x, y, size, argb);
        //#endif
        //#if MC==12108
		//$$ PlayerSkinDrawer.draw(this.graphics, player.getSkinTextures(), x, y, size, argb);
        //#endif
    //#if MC>=12108
	}

	@Override
	public void fog(MapTexture mask, MapTexture noise, MapTexture detail, float[] corners, float[] uvs, int x, int y, int width, int height, int params) {
		// Cut to the view and to the scissor on top, which is on the screen already: the view's
		// rectangle is put on the screen through the pose first, as vanilla does with what it draws,
		// so an addon that moves its pose keeps its fog where its view is.
    //#endif
        //#if MC>=260102
		Matrix3x2f pose = new Matrix3x2f(this.graphics.pose());
		ScreenRectangle clip = new ScreenRectangle(x, y, width, height).transformMaxBounds(pose);
		ScreenRectangle scissor = this.graphics.scissorStack.peek();
        //#endif
        //#if MC>=12108 && MC<=12111
		//$$ Matrix3x2f pose = new Matrix3x2f(this.graphics.getMatrices());
		//$$ ScreenRect clip = new ScreenRect(x, y, width, height).transformEachVertex(pose);
		//$$ ScreenRect scissor = this.graphics.scissorStack.peekLast();
        //#endif
        //#if MC>=12108
		if (scissor != null) {
			clip = clip.intersection(scissor);
			if (clip == null) {
				return;
			}
		}
        //#endif
        //#if MC>=260102
		this.graphics.guiRenderState.addGuiElement(QuadElement.of(
        //#endif
            //#if MC==260400
			//$$ FOG,
            //#endif
        //#if MC>=12108 && MC<=12111
		//$$ this.graphics.state.addSimpleElement(QuadElement.of(
        //#endif
            //#if MC>=12108 && MC<=260300
			DioramaPipelines.FOG,
            //#endif
//#if MC>=12108
			StateTexture.triple((StateTexture) mask, Sampling.CLAMP_LINEAR, (StateTexture) noise, Sampling.REPEAT_LINEAR, (StateTexture) detail, Sampling.CLAMP_LINEAR),
			pose,
			corners,
			uvs,
			params,
			clip
		));
	}
}
//#endif
