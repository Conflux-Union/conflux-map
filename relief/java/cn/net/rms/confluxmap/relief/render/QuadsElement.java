//#if MC>=12108
package cn.net.rms.confluxmap.relief.render;

//#endif
//#if MC>=260102
import com.mojang.blaze3d.vertex.VertexConsumer;
//#endif
//#if MC==260400
//$$ import net.minecraft.client.gui.GuiPipeline;
//#endif
//#if MC==260300
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
//#endif
//#if MC>=12108 && MC<=12111
//$$ import net.minecraft.client.render.VertexConsumer;
//#endif
//#if MC>=12108 && MC<=260200
//$$ import com.mojang.blaze3d.pipeline.RenderPipeline;
//#endif
//#if MC>=12108
import java.util.Arrays;
//#endif
//#if MC>=260102
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
//#endif
//#if MC>=12108 && MC<=12111
//$$ import net.minecraft.client.gui.ScreenRect;
//$$ import net.minecraft.client.texture.TextureSetup;
//$$ import net.minecraft.client.gui.render.state.SimpleGuiElementRenderState;
//#endif
//#if MC>=12108
import org.jspecify.annotations.Nullable;

// Many GUI quads as one piece of GUI render state (1.21.6 on), so they draw in one go: corners
// already in GUI coordinates, x y z per corner (z unused), four corners per quad, one colour per
// quad, optional UVs. For the radar's icons (IconBatch); one element per icon piece made the GUI's
// layering search through every earlier piece, and drew each piece on its own.
public record QuadsElement(
//#endif
    //#if MC==260400
	//$$ GuiPipeline pipeline,
    //#endif
    //#if MC>=12108 && MC<=260300
	RenderPipeline pipeline,
    //#endif
    //#if MC>=12108
	TextureSetup textureSetup,
	float[] xyz,
	float @Nullable [] uvs,
	int[] colors,
	int quads,
    //#endif
//#if MC>=260102
	@Nullable ScreenRectangle scissorArea,
	@Nullable ScreenRectangle bounds
) implements GuiElementRenderState {
//#endif
//#if MC>=12108 && MC<=12111
	//$$ @Nullable ScreenRect scissorArea,
	//$$ @Nullable ScreenRect bounds
//$$ ) implements SimpleGuiElementRenderState {
//#endif
    //#if MC>=12108
	public static QuadsElement of(
    //#endif
        //#if MC==260400
		//$$ GuiPipeline pipeline, TextureSetup textures, float[] xyz, float @Nullable [] uvs, int[] colors, int quads, @Nullable ScreenRectangle scissor
        //#endif
        //#if MC>=260102 && MC<=260300
		RenderPipeline pipeline, TextureSetup textures, float[] xyz, float @Nullable [] uvs, int[] colors, int quads, @Nullable ScreenRectangle scissor
        //#endif
        //#if MC>=12108 && MC<=12111
		//$$ RenderPipeline pipeline, TextureSetup textures, float[] xyz, float @Nullable [] uvs, int[] colors, int quads, @Nullable ScreenRect scissor
        //#endif
    //#if MC>=12108
	) {
		return make(pipeline, textures, xyz, uvs, colors, quads, scissor, true);
	}

	/**
	 * {@link #of}, holding on to the arrays instead of copying them: for a caller that leaves them
	 * alone until the frame has been drawn, so that drawing many quads a frame copies nothing.
	 */
	public static QuadsElement kept(
    //#endif
        //#if MC==260400
		//$$ GuiPipeline pipeline, TextureSetup textures, float[] xyz, float @Nullable [] uvs, int[] colors, int quads, @Nullable ScreenRectangle scissor
        //#endif
        //#if MC>=260102 && MC<=260300
		RenderPipeline pipeline, TextureSetup textures, float[] xyz, float @Nullable [] uvs, int[] colors, int quads, @Nullable ScreenRectangle scissor
        //#endif
        //#if MC>=12108 && MC<=12111
		//$$ RenderPipeline pipeline, TextureSetup textures, float[] xyz, float @Nullable [] uvs, int[] colors, int quads, @Nullable ScreenRect scissor
        //#endif
    //#if MC>=12108
	) {
		return make(pipeline, textures, xyz, uvs, colors, quads, scissor, false);
	}

	private static QuadsElement make(
    //#endif
        //#if MC==260400
		//$$ GuiPipeline pipeline, TextureSetup textures, float[] xyz, float @Nullable [] uvs, int[] colors, int quads, @Nullable ScreenRectangle scissor, boolean copy
        //#endif
        //#if MC>=260102 && MC<=260300
		RenderPipeline pipeline, TextureSetup textures, float[] xyz, float @Nullable [] uvs, int[] colors, int quads, @Nullable ScreenRectangle scissor, boolean copy
        //#endif
        //#if MC>=12108 && MC<=12111
		//$$ RenderPipeline pipeline, TextureSetup textures, float[] xyz, float @Nullable [] uvs, int[] colors, int quads, @Nullable ScreenRect scissor, boolean copy
        //#endif
    //#if MC>=12108
	) {
		float minX = Float.MAX_VALUE;
		float minY = Float.MAX_VALUE;
		float maxX = -Float.MAX_VALUE;
		float maxY = -Float.MAX_VALUE;
		for (int i = 0; i < quads * 12; i += 3) {
			minX = Math.min(minX, xyz[i]);
			maxX = Math.max(maxX, xyz[i]);
			minY = Math.min(minY, xyz[i + 1]);
			maxY = Math.max(maxY, xyz[i + 1]);
		}
		int x0 = (int) Math.floor(minX);
		int y0 = (int) Math.floor(minY);
    //#endif
        //#if MC>=260102
		ScreenRectangle bounds = new ScreenRectangle(x0, y0, (int) Math.ceil(maxX) - x0, (int) Math.ceil(maxY) - y0);
        //#endif
        //#if MC>=12108 && MC<=12111
		//$$ ScreenRect bounds = new ScreenRect(x0, y0, (int) Math.ceil(maxX) - x0, (int) Math.ceil(maxY) - y0);
        //#endif
    //#if MC>=12108
		if (scissor != null) {
			bounds = scissor.intersection(bounds);
		}
		if (!copy) {
			return new QuadsElement(pipeline, textures, xyz, uvs, colors, quads, scissor, bounds);
		}
		return new QuadsElement(
			pipeline, textures, Arrays.copyOf(xyz, quads * 12), uvs == null ? null : Arrays.copyOf(uvs, quads * 8),
			Arrays.copyOf(colors, quads), quads, scissor, bounds
		);
	}

    //#endif
    //#if MC==12108
	//$$ // GUI elements were drawn at a depth the renderer handed in.
    //#endif
    //#if MC>=12108
	@Override
    //#endif
    //#if MC>=260102
	public void buildVertices(VertexConsumer consumer) {
    //#endif
    //#if MC>=12109 && MC<=12111
	//$$ public void setupVertices(VertexConsumer consumer) {
    //#endif
    //#if MC==12108
	//$$ public void setupVertices(VertexConsumer consumer, float z) {
    //#endif
        //#if MC>=12108
		for (int i = 0; i < this.quads * 4; i++) {
        //#endif
            //#if MC>=260102
			this.vertex(consumer.addVertex(this.xyz[i * 3], this.xyz[i * 3 + 1], 0), i);
            //#endif
            //#if MC>=12109 && MC<=12111
			//$$ this.vertex(consumer.vertex(this.xyz[i * 3], this.xyz[i * 3 + 1], 0), i);
            //#endif
            //#if MC==12108
			//$$ this.vertex(consumer.vertex(this.xyz[i * 3], this.xyz[i * 3 + 1], z), i);
            //#endif
    //#if MC>=12108
		}
	}

	private void vertex(VertexConsumer vertex, int i) {
		if (this.uvs != null) {
    //#endif
            //#if MC>=260102
			vertex.setUv(this.uvs[i * 2], this.uvs[i * 2 + 1]);
            //#endif
            //#if MC>=12108 && MC<=12111
			//$$ vertex.texture(this.uvs[i * 2], this.uvs[i * 2 + 1]);
            //#endif
        //#if MC>=12108
		}
        //#endif
        //#if MC>=260102
		vertex.setColor(this.colors[i / 4]);
        //#endif
        //#if MC>=12108 && MC<=12111
		//$$ vertex.color(this.colors[i / 4]);
        //#endif
//#if MC>=12108
	}
}
//#endif
