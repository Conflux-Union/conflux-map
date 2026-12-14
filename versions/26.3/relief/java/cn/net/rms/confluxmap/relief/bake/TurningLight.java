package cn.net.rms.confluxmap.relief.bake;

import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.relief.MapStyle;
import java.util.function.IntBinaryOperator;

/**
 * World-space daylight for Conflux's rotating height field. Uses the Lighting and TileBaker
 * colour pipeline from Diorama by Dara Adedeji (MIT, https://github.com/SunkenInTime/diorama).
 * Heights come from the same observed columns as the terrain, including across region edges.
 */
public final class TurningLight {
    private final MapStyle style;
    private final MapStyle grade;
    private final Lighting light;
    private final IntBinaryOperator height;
    private final int step;
    private final int[] dz, rise;
    private final float east, west, north, south;

    public TurningLight(MapStyle style, int step, IntBinaryOperator height) {
        this.style = style;
        // ColumnStore supplies biome-tinted map pixels. Applying the block-texture saturation
        // boost again clips the blue of water and turns tinted grass yellow.
        grade = style.withGrade(1, style.exposure(), style.sunTint(), style.shadowTint());
        this.step = step;
        this.height = height;
        light = new Lighting(style);
        // The Diorama sun is to the southwest. Step along its dominant (west) axis,
        // testing the ray height where it enters each column, up to the tile shadow range.
        int length = (int)Math.round(-light.sunX * TileBaker.SHADOW_DISTANCE / step);
        dz = new int[length];
        rise = new int[length];
        for (int i = 0; i < length; i++) {
            dz[i] = step * (int)Math.round((i+1) * light.sunZ / -light.sunX);
            rise[i] = (int)Math.floor((i+.5) * step * light.sunY / -light.sunX);
        }
        east = sideFactor(light.sunX);
        west = sideFactor(-light.sunX);
        south = sideFactor(light.sunZ);
        north = sideFactor(-light.sunZ);
    }

    public boolean matches(MapStyle current, int stride) { return style == current && step == stride; }

    private float sideFactor(double normalSun) {
        // Convert the linear ratio to an sRGB multiplier for the already graded top colour.
        double direct = Math.max(0, normalSun) / light.sunY;
        return (float)Math.sqrt(TileBaker.SIDE * (style.ambient() + style.sunStrength() * direct)
            / (style.ambient() + style.sunStrength()));
    }

    public int side(int top, boolean xFace, int sx, int sz) {
        return Argb.scale(top, xFace ? (sx > 0 ? east : west) : (sz > 0 ? south : north));
    }

    private boolean shadow(int x, int y, int z) {
        for (int i = 0; i < dz.length; i++) {
            if (height.applyAsInt(x - (i+1)*step, z + dz[i]) > y + rise[i]) return true;
        }
        return false;
    }

    private float occlusion(int x, int y, int z) {
        int h = height.applyAsInt(x,z);
        if (h <= y) return 0;
        // Fraction of the local sky hidden in this direction. A tall wall tends to 1.
        return (h-y) / (float)(h-y+step);
    }

    public int top(int x, int y, int z, int argb, float[] rgb) {
        float blocked = (occlusion(x-step,y,z) + occlusion(x+step,y,z)
            + occlusion(x,y,z-step) + occlusion(x,y,z+step)) * .25f;
        // Match the darkest of the four Diorama corner occlusion levels.
        light.surface(1, shadow(x,y,z), 1 - .4f*blocked, 1 - blocked, 0, 1, y, rgb);
        return TileBaker.abgr(grade, TileBaker.SRGB_TO_LINEAR[Argb.red(argb)] * rgb[0],
            TileBaker.SRGB_TO_LINEAR[Argb.green(argb)] * rgb[1],
            TileBaker.SRGB_TO_LINEAR[Argb.blue(argb)] * rgb[2], 255);
    }
}
