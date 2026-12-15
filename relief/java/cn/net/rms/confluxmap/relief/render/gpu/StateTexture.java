//#if MC>=12108
package cn.net.rms.confluxmap.relief.render.gpu;

import com.mojang.blaze3d.systems.RenderSystem;
//#endif
//#if MC>=260300
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
//#endif
//#if MC==260200
//$$ import com.mojang.blaze3d.GpuFormat;
//#endif
//#if MC==260102
//$$ import com.mojang.blaze3d.platform.NativeImage;
//#endif
//#if MC>=12108 && MC<=12111
//$$ import net.minecraft.client.texture.NativeImage;
//#endif
//#if MC>=12108 && MC<=260200
//$$ import com.mojang.blaze3d.systems.GpuDevice;
//$$ import com.mojang.blaze3d.textures.AddressMode;
//$$ import com.mojang.blaze3d.textures.FilterMode;
//#endif
//#if MC>=260102 && MC<=260200
//$$ import com.mojang.blaze3d.textures.GpuSampler;
//#endif
//#if MC==12111
//$$ import net.minecraft.client.gl.GpuSampler;
//#endif
//#if MC>=12108 && MC<=260200
//$$ import com.mojang.blaze3d.textures.GpuTexture;
//$$ import com.mojang.blaze3d.textures.GpuTextureView;
//#endif
//#if MC>=12108 && MC<=260102
//$$ import com.mojang.blaze3d.textures.TextureFormat;
//#endif
//#if MC>=12108
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
//#endif
//#if MC>=260102
import net.minecraft.client.gui.render.TextureSetup;
//#endif
//#if MC>=12108 && MC<=12111
//$$ import net.minecraft.client.texture.TextureSetup;
//#endif
//#if MC>=12108
import org.lwjgl.system.MemoryUtil;

// A MapTexture as a GpuTexture and a view of it, drawn through GUI render state (1.21.6 on).
final class StateTexture implements MapTexture {
	private final GpuTexture texture;
	private final GpuTextureView view;

	StateTexture(String label, int size, int levels) {
		this(label, size, levels, false);
	}

	/** {@code target}: also drawn into, as a render pass's colour (FogLayer). */
	StateTexture(String label, int size, int levels, boolean target) {
		GpuDevice device = RenderSystem.getDevice();
		int usage = GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST | (target ? GpuTexture.USAGE_RENDER_ATTACHMENT : 0);
//#endif
        //#if MC>=260200
		this.texture = device.createTexture(label, usage, GpuFormat.RGBA8_UNORM, size, size, 1, levels);
        //#endif
        //#if MC>=12108 && MC<=260102
		//$$ this.texture = device.createTexture(label, usage, TextureFormat.RGBA8, size, size, 1, levels);
        //#endif
    //#if MC>=12108
		this.view = device.createTextureView(this.texture);
	}

	@Override
	public void write(int level, int x, int y, int edge, int[] abgr) {
		ByteBuffer buffer = MemoryUtil.memAlloc(edge * edge * 4).order(ByteOrder.LITTLE_ENDIAN);
		try {
			buffer.asIntBuffer().put(abgr, 0, edge * edge);
    //#endif
            //#if MC>=260200
			RenderSystem.getDevice().createCommandEncoder().writeToTexture(this.texture, buffer, level, 0, x, y, edge, edge);
            //#endif
            //#if MC>=12109 && MC<=260102
			//$$ RenderSystem.getDevice().createCommandEncoder().writeToTexture(this.texture, buffer, NativeImage.Format.RGBA, level, 0, x, y, edge, edge);
            //#endif
            //#if MC==12108
			//$$ RenderSystem.getDevice().createCommandEncoder().writeToTexture(this.texture, buffer.asIntBuffer(), NativeImage.Format.RGBA, level, 0, x, y, edge, edge);
            //#endif
    //#if MC>=12108
		} finally {
			MemoryUtil.memFree(buffer);
		}
	}

	// The texture as the only one of a draw, sampled the given way.
	TextureSetup single(Sampling sampling) {
    //#endif
        //#if MC>=260102
		return TextureSetup.singleTexture(this.view, sampler(sampling));
        //#endif
        //#if MC==12111
		//$$ return TextureSetup.of(this.view, sampler(sampling));
        //#endif
        //#if MC>=12108 && MC<=12109
		//$$ this.sampleWith(sampling);
		//$$ return TextureSetup.withoutGlTexture(this.view);
        //#endif
    //#if MC>=12108
	}

	// Two textures for one draw, each sampled its own way.
	static TextureSetup pair(StateTexture first, Sampling firstSampling, StateTexture second, Sampling secondSampling) {
    //#endif
        //#if MC>=260102
		return TextureSetup.doubleTexture(first.view, sampler(firstSampling), second.view, sampler(secondSampling));
        //#endif
        //#if MC==12111
		//$$ return TextureSetup.of(first.view, sampler(firstSampling), second.view, sampler(secondSampling));
        //#endif
        //#if MC>=12108 && MC<=12109
		//$$ first.sampleWith(firstSampling);
		//$$ second.sampleWith(secondSampling);
		//$$ return TextureSetup.of(first.view, second.view);
        //#endif
    //#if MC>=12108
	}

	// Three textures for one draw, each sampled its own way.
	static TextureSetup triple(StateTexture first, Sampling firstSampling, StateTexture second, Sampling secondSampling, StateTexture third, Sampling thirdSampling) {
    //#endif
        //#if MC>=12111
		return new TextureSetup(first.view, second.view, third.view, sampler(firstSampling), sampler(secondSampling), sampler(thirdSampling));
        //#endif
        //#if MC>=12108 && MC<=12109
		//$$ first.sampleWith(firstSampling);
		//$$ second.sampleWith(secondSampling);
		//$$ third.sampleWith(thirdSampling);
		//$$ return new TextureSetup(first.view, second.view, third.view);
        //#endif
    //#if MC>=12108
	}

	GpuTextureView view() {
		return this.view;
	}

    //#endif
    //#if MC>=12111
	static GpuSampler samplerFor(Sampling sampling) {
		return sampler(sampling);
	}

	private static GpuSampler sampler(Sampling sampling) {
		return switch (sampling) {
    //#endif
            //#if MC>=260102
			case TILE_SMOOTH, TILE_AREA, TILE_CRISP -> RenderSystem.getSamplerCache().getSampler(
            //#endif
            //#if MC==12111
			//$$ case TILE_SMOOTH, TILE_AREA, TILE_CRISP -> RenderSystem.getSamplerCache().get(
            //#endif
            //#if MC>=12111
				AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.LINEAR, sampling.crisp() ? FilterMode.NEAREST : FilterMode.LINEAR, true
			);
            //#endif
            //#if MC>=260102
			case CLAMP_LINEAR -> RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
			case CLAMP_CRISP -> RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
			case REPEAT_LINEAR -> RenderSystem.getSamplerCache().getRepeat(FilterMode.LINEAR);
            //#endif
            //#if MC==12111
			//$$ case CLAMP_LINEAR -> RenderSystem.getSamplerCache().get(FilterMode.LINEAR);
			//$$ case CLAMP_CRISP -> RenderSystem.getSamplerCache().get(FilterMode.NEAREST);
			//$$ case REPEAT_LINEAR -> RenderSystem.getSamplerCache().getRepeated(FilterMode.LINEAR);
            //#endif
        //#if MC>=12111
		};
        //#endif
    //#if MC>=12108 && MC<=12109
	//$$ // Before 1.21.11 a texture carried its own sampling state instead of each draw choosing a
	//$$ // sampler. Render state draws at the end of the frame, so the last setting in a frame wins;
	//$$ // each texture is only ever drawn one way per frame.
	//$$ void sampleWith(Sampling sampling) {
		//$$ this.texture.setAddressMode(sampling.repeats() ? AddressMode.REPEAT : AddressMode.CLAMP_TO_EDGE);
		//$$ this.texture.setTextureFilter(FilterMode.LINEAR, sampling.crisp() ? FilterMode.NEAREST : FilterMode.LINEAR, sampling.mipmapped());
    //#endif
//#if MC>=12108
	}

	@Override
	public void close() {
		this.view.close();
		this.texture.close();
	}
}
//#endif
