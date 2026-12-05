package cn.net.rms.confluxmap.relief.render.gpu;

import com.mojang.blaze3d.systems.RenderSystem;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.minecraft.client.gui.render.TextureSetup;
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

		this.texture = device.createTexture(label, usage, GpuFormat.RGBA8_UNORM, size, size, 1, levels);

		this.view = device.createTextureView(this.texture);
	}

	@Override
	public void write(int level, int x, int y, int edge, int[] abgr) {
		ByteBuffer buffer = MemoryUtil.memAlloc(edge * edge * 4).order(ByteOrder.LITTLE_ENDIAN);
		try {
			buffer.asIntBuffer().put(abgr, 0, edge * edge);

			RenderSystem.getDevice().createCommandEncoder().writeToTexture(this.texture, buffer, level, 0, x, y, edge, edge);

		} finally {
			MemoryUtil.memFree(buffer);
		}
	}

	// The texture as the only one of a draw, sampled the given way.
	TextureSetup single(Sampling sampling) {

		return TextureSetup.singleTexture(this.view, sampler(sampling));

	}

	// Two textures for one draw, each sampled its own way.
	static TextureSetup pair(StateTexture first, Sampling firstSampling, StateTexture second, Sampling secondSampling) {

		return TextureSetup.doubleTexture(first.view, sampler(firstSampling), second.view, sampler(secondSampling));

	}

	// Three textures for one draw, each sampled its own way.
	static TextureSetup triple(StateTexture first, Sampling firstSampling, StateTexture second, Sampling secondSampling, StateTexture third, Sampling thirdSampling) {

		return new TextureSetup(first.view, second.view, third.view, sampler(firstSampling), sampler(secondSampling), sampler(thirdSampling));

	}

	GpuTextureView view() {
		return this.view;
	}

	static GpuSampler samplerFor(Sampling sampling) {
		return sampler(sampling);
	}

	private static GpuSampler sampler(Sampling sampling) {
		return switch (sampling) {
			case TILE_SMOOTH, TILE_AREA, TILE_CRISP -> RenderSystem.getSamplerCache().getSampler(
				AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.LINEAR, sampling.crisp() ? FilterMode.NEAREST : FilterMode.LINEAR, true
			);
			case CLAMP_LINEAR -> RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
			case CLAMP_CRISP -> RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
			case REPEAT_LINEAR -> RenderSystem.getSamplerCache().getRepeat(FilterMode.LINEAR);
		};
	}

	@Override
	public void close() {
		this.view.close();
		this.texture.close();
	}
}
