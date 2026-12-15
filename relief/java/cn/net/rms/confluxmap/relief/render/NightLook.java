package cn.net.rms.confluxmap.relief.render;

import cn.net.rms.confluxmap.relief.bake.TileKey;
//#if MC>=260102
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.util.Mth;
//#endif
//#if MC<=12111
//$$ import net.minecraft.client.MinecraftClient;
//$$ import net.minecraft.client.world.ClientWorld;
//$$ import net.minecraft.util.math.MathHelper;
//#endif

/**
 * How dark the sky view is drawn: by day the tiles as baked, at night dimmed toward moonlight with
 * a warm glow where their block light is ({@code tile_night.fsh}; the numbers are shared with it).
 * Only the sky view of a dimension whose time moves gets dark: caves and the Nether are lit by
 * the game's own light already, and the End's sky never changes.
 */
public final class NightLook {
	/** Each colour channel at full night, before any block light: as {@code tile_night.fsh}'s MOON. */
	private static final float[] MOON = {0.27F, 0.33F, 0.49F};
	/** The glow block light adds, as {@code tile_night.fsh}'s WARM, GLOW and GLOW_CURVE. */
	private static final float[] WARM = {1.15F, 0.82F, 0.50F};
	private static final float GLOW = 1.35F;
	private static final float GLOW_CURVE = 0.9F;
	/** A sky this dark ({@code Level.getSkyDarken}, 0 at noon) counts as full night. */
	private static final int FULL_NIGHT = 11;
	/** Seconds the drawn darkness takes to catch up with the sky, so dusk doesn't step a level at a time. */
	private static final float EASE_SECONDS = 1.5F;

	private static float shown = -1;
	private static long shownAt;
    //#if MC>=260102
	private static ClientLevel shownFor;
    //#endif
    //#if MC<=12111
	//$$ private static ClientWorld shownFor;
    //#endif
	/** The setting {@link #flip} switched away from and the one it set, while nothing else has changed it since; null when there's none to go back to. */
	public static int dim(float night, int alpha) {
        //#if MC>=260102
		int r = Math.round(Mth.lerp(night, 1, MOON[0]) * 255);
		int g = Math.round(Mth.lerp(night, 1, MOON[1]) * 255);
		int b = Math.round(Mth.lerp(night, 1, MOON[2]) * 255);
        //#endif
        //#if MC<=12111
		//$$ int r = Math.round(MathHelper.lerp(night, 1, MOON[0]) * 255);
		//$$ int g = Math.round(MathHelper.lerp(night, 1, MOON[1]) * 255);
		//$$ int b = Math.round(MathHelper.lerp(night, 1, MOON[2]) * 255);
        //#endif
		return alpha << 24 | r << 16 | g << 8 | b;
	}

	/**
	 * An ABGR tile pixel this far into the night with block light {@code light} (0..1) on it, as
	 * {@code tile_night.fsh} draws it: for image exports.
	 */
	public static int light(int abgr, float light, float night) {
		float glow = (float) Math.pow(light, GLOW_CURVE) * GLOW * night;
        //#if MC>=260102
		int r = channel((abgr & 255) * (Mth.lerp(night, 1, MOON[0]) + WARM[0] * glow));
		int g = channel((abgr >> 8 & 255) * (Mth.lerp(night, 1, MOON[1]) + WARM[1] * glow));
		int b = channel((abgr >> 16 & 255) * (Mth.lerp(night, 1, MOON[2]) + WARM[2] * glow));
        //#endif
        //#if MC<=12111
		//$$ int r = channel((abgr & 255) * (MathHelper.lerp(night, 1, MOON[0]) + WARM[0] * glow));
		//$$ int g = channel((abgr >> 8 & 255) * (MathHelper.lerp(night, 1, MOON[1]) + WARM[1] * glow));
		//$$ int b = channel((abgr >> 16 & 255) * (MathHelper.lerp(night, 1, MOON[2]) + WARM[2] * glow));
        //#endif
		return abgr & 0xFF000000 | b << 16 | g << 8 | r;
	}

	/** An RGB colour (0..1 a channel) as the tiles darken this far into the night, in place. */
	public static float[] darken(float[] rgb, float night) {
        //#if MC>=260102
		return new float[] {rgb[0] * Mth.lerp(night, 1, MOON[0]), rgb[1] * Mth.lerp(night, 1, MOON[1]), rgb[2] * Mth.lerp(night, 1, MOON[2])};
        //#endif
        //#if MC<=12111
		//$$ return new float[] {rgb[0] * MathHelper.lerp(night, 1, MOON[0]), rgb[1] * MathHelper.lerp(night, 1, MOON[1]), rgb[2] * MathHelper.lerp(night, 1, MOON[2])};
        //#endif
	}

	private static int channel(float value) {
		return Math.min(255, Math.round(value));
	}

	/** An ARGB colour as the tiles darken this far into the night. */
	public static int darken(int argb, float night) {
        //#if MC>=260102
		int r = Math.round((argb >> 16 & 255) * Mth.lerp(night, 1, MOON[0]));
		int g = Math.round((argb >> 8 & 255) * Mth.lerp(night, 1, MOON[1]));
		int b = Math.round((argb & 255) * Mth.lerp(night, 1, MOON[2]));
        //#endif
        //#if MC<=12111
		//$$ int r = Math.round((argb >> 16 & 255) * MathHelper.lerp(night, 1, MOON[0]));
		//$$ int g = Math.round((argb >> 8 & 255) * MathHelper.lerp(night, 1, MOON[1]));
		//$$ int b = Math.round((argb & 255) * MathHelper.lerp(night, 1, MOON[2]));
        //#endif
		return argb & 0xFF000000 | r << 16 | g << 8 | b;
	}

	/** The vertex colour {@code tile_night.fsh} reads: the night in red, crisp in green, the opacity in alpha. */
	public static int params(float night, boolean crisp, int alpha) {
		return alpha << 24 | Math.round(night * 255) << 16 | (crisp ? 255 : 0) << 8;
	}

	/** The tint {@link #dim} gives for the night and opacity in {@link #params}, for drawing such a tile without its light. */
	public static int tintOf(int params) {
		return dim((params >> 16 & 255) / 255.0F, params >>> 24);
	}
}
