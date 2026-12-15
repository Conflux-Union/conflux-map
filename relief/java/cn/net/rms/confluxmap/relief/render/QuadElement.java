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
import org.joml.Matrix3x2f;
import org.jspecify.annotations.Nullable;

// A GUI quad with float corners, optional UVs and one colour, as GUI render state (1.21.6 on).
// Vanilla GUI draws take whole-pixel positions; the map pans smoothly, so it needs this.
// corners: x0 y0 x1 y1 x2 y2 x3 y3, counter-clockwise from the top left; more quads follow in
// the same element, which draws as one (the round minimap's clipped shapes).
// uvs: u0 v0 u1 v1 u2 v2 u3 v3, matching the corners, or null for untextured pipelines.
public record QuadElement(
//#endif
    //#if MC==260400
	//$$ GuiPipeline pipeline,
    //#endif
    //#if MC>=12108 && MC<=260300
	RenderPipeline pipeline,
    //#endif
    //#if MC>=12108
	TextureSetup textureSetup,
	Matrix3x2f pose,
	float[] corners,
	float @Nullable [] uvs,
	int color,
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
	public static QuadElement of(
    //#endif
        //#if MC==260400
		//$$ GuiPipeline pipeline, TextureSetup textures, Matrix3x2f pose, float[] corners, float @Nullable [] uvs, int color,
        //#endif
        //#if MC>=12108 && MC<=260300
		RenderPipeline pipeline, TextureSetup textures, Matrix3x2f pose, float[] corners, float @Nullable [] uvs, int color,
        //#endif
        //#if MC>=260102
		@Nullable ScreenRectangle scissor
        //#endif
        //#if MC>=12108 && MC<=12111
		//$$ @Nullable ScreenRect scissor
        //#endif
    //#if MC>=12108
	) {
		float minX = Float.MAX_VALUE;
		float minY = Float.MAX_VALUE;
		float maxX = -Float.MAX_VALUE;
		float maxY = -Float.MAX_VALUE;
		for (int i = 0; i < corners.length; i += 2) {
			minX = Math.min(minX, corners[i]);
			maxX = Math.max(maxX, corners[i]);
			minY = Math.min(minY, corners[i + 1]);
			maxY = Math.max(maxY, corners[i + 1]);
		}
		int x0 = (int) Math.floor(minX);
		int y0 = (int) Math.floor(minY);
    //#endif
        //#if MC>=260102
		ScreenRectangle bounds = new ScreenRectangle(x0, y0, (int) Math.ceil(maxX) - x0, (int) Math.ceil(maxY) - y0).transformMaxBounds(pose);
        //#endif
        //#if MC>=12108 && MC<=12111
		//$$ ScreenRect bounds = new ScreenRect(x0, y0, (int) Math.ceil(maxX) - x0, (int) Math.ceil(maxY) - y0).transformEachVertex(pose);
        //#endif
    //#if MC>=12108
		if (scissor != null) {
			bounds = scissor.intersection(bounds);
		}
		return new QuadElement(pipeline, textures, pose, corners, uvs, color, scissor, bounds);
	}

	public static QuadElement rect(
    //#endif
        //#if MC==260400
		//$$ GuiPipeline pipeline, TextureSetup textures, Matrix3x2f pose, float x0, float y0, float x1, float y1,
        //#endif
        //#if MC>=12108 && MC<=260300
		RenderPipeline pipeline, TextureSetup textures, Matrix3x2f pose, float x0, float y0, float x1, float y1,
        //#endif
        //#if MC>=260102
		float u0, float v0, float u1, float v1, int color, @Nullable ScreenRectangle scissor
        //#endif
        //#if MC>=12108 && MC<=12111
		//$$ float u0, float v0, float u1, float v1, int color, @Nullable ScreenRect scissor
        //#endif
    //#if MC>=12108
	) {
		return of(
			pipeline, textures, pose,
			new float[] {x0, y0, x0, y1, x1, y1, x1, y0},
			new float[] {u0, v0, u0, v1, u1, v1, u1, v0},
			color, scissor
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
		for (int i = 0; i < this.corners.length / 2; i++) {
        //#endif
            //#if MC>=260102
			this.vertex(consumer.addVertexWith2DPose(this.pose, this.corners[i * 2], this.corners[i * 2 + 1]), i);
            //#endif
            //#if MC>=12109 && MC<=12111
			//$$ this.vertex(consumer.vertex(this.pose, this.corners[i * 2], this.corners[i * 2 + 1]), i);
            //#endif
            //#if MC==12108
			//$$ this.vertex(consumer.vertex(this.pose, this.corners[i * 2], this.corners[i * 2 + 1], z), i);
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
		vertex.setColor(this.color);
        //#endif
        //#if MC>=12108 && MC<=12111
		//$$ vertex.color(this.color);
        //#endif
//#if MC>=12108
	}
}
//#endif
