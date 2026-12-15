package cn.net.rms.confluxmap.relief.render.gpu;

//#if MC>=12108
import com.mojang.blaze3d.systems.RenderSystem;
//#endif
//#if MC>=260102
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
//#endif
//#if MC>=12108 && MC<=12111
//$$ import net.minecraft.client.render.BufferBuilder;
//$$ import net.minecraft.client.util.BufferAllocator;
//$$ import net.minecraft.client.render.VertexFormats;
//$$ import net.minecraft.client.render.BuiltBuffer;
//#endif
//#if MC>=12108
import cn.net.rms.confluxmap.relief.render.DioramaPipelines;
import org.joml.Matrix4f;
//#endif
//#if MC>=260300
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
//#endif
//#if MC>=12108 && MC<=260200
//$$ import com.mojang.blaze3d.buffers.GpuBuffer;
//$$ import com.mojang.blaze3d.buffers.GpuBufferSlice;
//$$ import com.mojang.blaze3d.systems.RenderPass;
//#endif
//#if MC==260200
//$$ import com.mojang.blaze3d.PrimitiveTopology;
//#endif
//#if MC>=260200
import java.util.Optional;
//#endif
//#if MC>=12108 && MC<=260102
//$$ import com.mojang.blaze3d.vertex.VertexFormat;
//$$ import java.util.OptionalInt;
//$$ import org.joml.Vector3f;
//#endif
//#if MC>=12108
import org.joml.Vector4f;
//#endif
//#if MC>=260300
import java.util.OptionalDouble;
//#endif
import org.jspecify.annotations.Nullable;

/**
 * The fog drawn by fog.fsh into an offscreen texture at half the screen's resolution, for the map
 * to show scaled up: the fog costs a quarter of the pixels. The texture holds the fog's own
 * colour and cover, written rather than blended, so the map draws it like any texture. From
 * 1.21.6 the GUI draws later from render state, so this draws straight away into its own pass;
 * before, the canvas draws it in between its other draws. Render thread only.
 */
public final class FogLayer implements AutoCloseable {
	private @Nullable MapTexture target;
	private int size;
    //#if MC>=260102
	private final net.minecraft.client.renderer.ProjectionMatrixBuffer projection = new net.minecraft.client.renderer.ProjectionMatrixBuffer("diorama fog layer");
	private final net.minecraft.client.renderer.Projection ortho = new net.minecraft.client.renderer.Projection();
    //#endif
    //#if MC>=12108 && MC<=12111
	//$$ private final net.minecraft.client.render.ProjectionMatrix2 projection =
		//$$ new net.minecraft.client.render.ProjectionMatrix2("diorama fog layer", 1000, 11000, false);
    //#endif

	/** The texture {@link #render} last drew into, {@link #size} texels on a side. */
	public @Nullable MapTexture texture() {
		return this.target;
	}

	public int size() {
		return this.size;
	}

	/**
	 * Draws the fog over the {@code width} x {@code height} texels at the layer's top left, as
	 * fog.fsh does over a view from mask point (u0, v0) to (u1, v1) with these parameters. False if
	 * it couldn't; then the caller draws the fog directly.
	 */
	public boolean render(MapCanvas canvas, MapTexture mask, MapTexture noise, MapTexture detail, int width, int height, float u0, float v0, float u1, float v1, int params) {
		// In steps of 256, so dragging the window's edge seldom makes a new texture.
		int need = (Math.max(width, height) + 255) / 256 * 256;
		if (need > MAX_SIZE) {
			return false;
		}
		if (this.target == null || this.size != need) {
			if (this.target != null) {
				this.target.close();
			}
			this.target = MapTexture.createTarget("diorama fog layer", need);
			this.size = need;
		}
        //#if MC>=12108
		var device = RenderSystem.getDevice();
        //#endif
        //#if MC>=260102
		try (ByteBufferBuilder bytes = ByteBufferBuilder.exactlySized(DefaultVertexFormat.POSITION_TEX_COLOR.getVertexSize() * 4)) {
        //#endif
        //#if MC>=260200
		BufferBuilder mesh = new BufferBuilder(bytes, PrimitiveTopology.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
        //#endif
        //#if MC==260102
		//$$ BufferBuilder mesh = new BufferBuilder(bytes, VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
        //#endif
        //#if MC>=12109 && MC<=12111
		//$$ try (BufferAllocator bytes = BufferAllocator.fixedSized(VertexFormats.POSITION_TEXTURE_COLOR.getVertexSize() * 4)) {
        //#endif
        //#if MC==12108
		//$$ try (BufferAllocator bytes = BufferAllocator.method_72201(VertexFormats.POSITION_TEXTURE_COLOR.getVertexSize() * 4)) {
        //#endif
        //#if MC>=12108 && MC<=12111
		//$$ BufferBuilder mesh = new BufferBuilder(bytes, VertexFormat.DrawMode.QUADS, VertexFormats.POSITION_TEXTURE_COLOR);
        //#endif
        //#if MC>=12108
		quad(mesh, width, height, u0, v0, u1, v1, params);
        //#endif
        //#if MC>=260102
		try (MeshData data = mesh.buildOrThrow()) {
			GpuBuffer vertices = device.createBuffer(() -> "diorama fog layer quad", GpuBuffer.USAGE_VERTEX, data.vertexBuffer());
        //#endif
        //#if MC>=12108 && MC<=12111
		//$$ try (BuiltBuffer data = mesh.end()) {
			//$$ GpuBuffer vertices = device.createBuffer(() -> "diorama fog layer quad", GpuBuffer.USAGE_VERTEX, data.getBuffer());
        //#endif
            //#if MC>=12108
			try {
            //#endif
                //#if MC>=260200
				RenderSystem.AutoStorageIndexBuffer indices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
                //#endif
                //#if MC==260102
				//$$ RenderSystem.AutoStorageIndexBuffer indices = RenderSystem.getSequentialBuffer(VertexFormat.Mode.QUADS);
                //#endif
                //#if MC>=260102
				GpuBuffer indexBuffer = indices.getBuffer(6);
                //#endif
                //#if MC>=12108 && MC<=12111
				//$$ RenderSystem.ShapeIndexBuffer indices = RenderSystem.getSequentialBuffer(VertexFormat.DrawMode.QUADS);
				//$$ GpuBuffer indexBuffer = indices.getIndexBuffer(6);
                //#endif
                //#if MC>=12108
				// The GUI's own ortho, y up: the quad's top edge (v0) lands in the texture's first
				// row, where the map reads v 0.
                //#endif
                //#if MC>=260102
				this.ortho.setupOrtho(1000, 11000, this.size, this.size, false);
				GpuBufferSlice projectionSlice = this.projection.getBuffer(this.ortho);
                //#endif
                //#if MC>=12108 && MC<=12111
				//$$ GpuBufferSlice projectionSlice = this.projection.set(this.size, this.size);
                //#endif
                //#if MC>=12108
				Matrix4f modelView = new Matrix4f().setTranslation(0, 0, -11000);
                //#endif
                //#if MC>=260200
				GpuBufferSlice transforms = RenderSystem.getDynamicUniforms().writeTransform(modelView);
                //#endif
                //#if MC==260102
				//$$ GpuBufferSlice transforms = RenderSystem.getDynamicUniforms().writeTransform(modelView, new Vector4f(1, 1, 1, 1), new Vector3f(), new Matrix4f());
                //#endif
                //#if MC==12111
				//$$ GpuBufferSlice transforms = RenderSystem.getDynamicUniforms().write(modelView, new Vector4f(1, 1, 1, 1), new Vector3f(), new Matrix4f());
                //#endif
                //#if MC>=12108 && MC<=12109
				//$$ GpuBufferSlice transforms = RenderSystem.getDynamicUniforms().write(modelView, new Vector4f(1, 1, 1, 1), new Vector3f(), new Matrix4f(), 0);
                //#endif
                //#if MC>=12108
				StateTexture into = (StateTexture) this.target;
                //#endif
                //#if MC>=260200
				try (RenderPass pass = device.createCommandEncoder().createRenderPass(
                //#endif
                    //#if MC==260400
					//$$ () -> "diorama fog layer", net.minecraft.client.renderer.RenderPassLayouts.COLOR_ONLY, into.view(), Optional.of(new Vector4f(0, 0, 0, 0)), null, OptionalDouble.empty())) {
					//$$ pass.setPipeline(RenderSystem.getCompiledPipeline(DioramaPipelines.FOG_LAYER, pass.activeSubpass()));
                    //#endif
                    //#if MC==260300
					() -> "diorama fog layer", into.view(), Optional.of(new Vector4f(0, 0, 0, 0)), null, OptionalDouble.empty())) {
					pass.setPipeline(RenderSystem.getCompiledPipeline(DioramaPipelines.FOG_LAYER));
                    //#endif
                    //#if MC==260200
					//$$ com.mojang.blaze3d.systems.RenderPassDescriptor.create(() -> "diorama fog layer")
						//$$ .withColorAttachment(into.view(), Optional.of(new Vector4f(0, 0, 0, 0)))
						//$$ .withRenderArea(new RenderPass.RenderArea(0, 0, this.size, this.size)))) {
                    //#endif
                //#if MC>=12108 && MC<=260102
				//$$ try (RenderPass pass = device.createCommandEncoder().createRenderPass(() -> "diorama fog layer", into.view(), OptionalInt.of(0))) {
                //#endif
                    //#if MC>=12108 && MC<=260200
					//$$ pass.setPipeline(DioramaPipelines.FOG_LAYER);
                    //#endif
                    //#if MC>=12108
					pass.setUniform("Projection", projectionSlice);
					var globals = RenderSystem.getGlobalSettingsUniform();
					if (globals != null) {
						pass.setUniform("Globals", globals);
					}
					pass.setUniform("DynamicTransforms", transforms);
					bind(pass, "Sampler0", (StateTexture) mask, Sampling.CLAMP_LINEAR);
					bind(pass, "Sampler1", (StateTexture) noise, Sampling.REPEAT_LINEAR);
					bind(pass, "Sampler2", (StateTexture) detail, Sampling.CLAMP_LINEAR);
                    //#endif
                    //#if MC>=260200
					pass.setVertexBuffer(0, vertices.slice());
                    //#endif
                    //#if MC>=12108 && MC<=260102
					//$$ pass.setVertexBuffer(0, vertices);
                    //#endif
                    //#if MC>=260102
					pass.setIndexBuffer(indexBuffer, indices.type());
                    //#endif
                    //#if MC>=260200
					pass.drawIndexed(6, 1, 0, 0, 0);
                    //#endif
                    //#if MC>=12108 && MC<=12111
					//$$ pass.setIndexBuffer(indexBuffer, indices.getIndexType());
                    //#endif
                    //#if MC>=12108 && MC<=260102
					//$$ pass.drawIndexed(0, 0, 6, 1);
                    //#endif
    //#if MC>=12108
				}
			} finally {
				vertices.close();
			}
		}
		}
		return true;
	}

	/** The quad over the layer's texels, counter-clockwise in its y-up projection so it faces the camera. */
	private static void quad(BufferBuilder mesh, int width, int height, float u0, float v0, float u1, float v1, int params) {
    //#endif
        //#if MC>=260102
		mesh.addVertex(0, 0, 0).setUv(u0, v0).setColor(params);
		mesh.addVertex(width, 0, 0).setUv(u1, v0).setColor(params);
		mesh.addVertex(width, height, 0).setUv(u1, v1).setColor(params);
		mesh.addVertex(0, height, 0).setUv(u0, v1).setColor(params);
        //#endif
        //#if MC>=12108 && MC<=12111
		//$$ mesh.vertex(0, 0, 0).texture(u0, v0).color(params);
		//$$ mesh.vertex(width, 0, 0).texture(u1, v0).color(params);
		//$$ mesh.vertex(width, height, 0).texture(u1, v1).color(params);
		//$$ mesh.vertex(0, height, 0).texture(u0, v1).color(params);
        //#endif
    //#if MC>=12108
	}

	private static void bind(RenderPass pass, String name, StateTexture texture, Sampling sampling) {
    //#endif
        //#if MC>=260300
		pass.setUniform(name, texture.view(), StateTexture.samplerFor(sampling));
        //#endif
        //#if MC>=12111 && MC<=260200
		//$$ pass.bindTexture(name, texture.view(), StateTexture.samplerFor(sampling));
        //#endif
        //#if MC>=12108 && MC<=12109
		//$$ texture.sampleWith(sampling);
		//$$ pass.bindSampler(name, texture.view());
        //#endif
        //#if MC<=12105
		//$$ return ((ImmediateCanvas) canvas).fogLayer(this.target, this.size, mask, noise, detail, width, height, u0, v0, u1, v1, params);
        //#endif
	}

	/** The largest layer: half of a screen 8K wide. */
	private static final int MAX_SIZE = 4096;

	@Override
	public void close() {
		if (this.target != null) {
			this.target.close();
			this.target = null;
		}
        //#if MC>=12108
		this.projection.close();
        //#endif
	}
}
