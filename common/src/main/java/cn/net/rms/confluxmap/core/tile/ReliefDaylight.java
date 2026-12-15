package cn.net.rms.confluxmap.core.tile;

import cn.net.rms.confluxmap.core.tile.ReliefGeometry.Tile;
import java.util.Map;

/**
 * Daylight pass adapted from Diorama by Dara Adedeji (MIT).
 * Upstream commit 06f49d38c57a32531b15d2a8ca944658e3593224:
 * dev/diorama/{Projection,MapStyle}.java and bake/{TileBaker,Lighting}.java.
 * See THIRD_PARTY_NOTICES.md and META-INF/licenses/diorama.txt.
 * Reads Conflux's immutable solid-column snapshots. Sky visibility is sampled at the face
 * center. Sunlight and contact shade are interpolated from four points on the model face.
 */
final class ReliefDaylight {
    static final double PITCH = Math.toRadians(50);
    static final int SHADOW_DISTANCE = 40;
    static final float SIDE = 0.82F;
    static final double SUN_AZIMUTH_X = -0.878;
    static final double SUN_AZIMUTH_Z = 0.479;
    private record Style(double sunElevation, float ambient, float sunStrength, float skyOcclusion,
                         float cornerOcclusion, float heightShade, float exposure,
                         float[] sunTint, float[] shadowTint) implements TurningSurface.Style {}

    static final TurningSurface.Style DEFAULT = new Style(38, 0.34F, 0.62F, 0.85F, 1.5F, 0.22F, 1.16F,
        new float[]{1.14F, 1.0F, 0.8F}, new float[]{0.74F, 0.86F, 1.18F});
    private static final double SUN_ELEVATION = Math.toRadians(DEFAULT.sunElevation());
    private static final double SUN_X = Math.cos(SUN_ELEVATION) * SUN_AZIMUTH_X;
    private static final double SUN_Z = Math.cos(SUN_ELEVATION) * SUN_AZIMUTH_Z;
    private static final double SUN_Y = Math.sin(SUN_ELEVATION);
    private static final double[][] SUN_JITTER = {{0.03, 0, -0.02}, {-0.02, 0, 0.03},
        {0.02, 0, 0.02}, {-0.03, 0, -0.03}};
    public static final double[][] SKY_RAYS;
    public static final double[] SKY_WEIGHTS;
    /** How far sky occlusion looks for something overhead, in blocks. */
    public static final int SKY_REACH = 12;

    static {
        int ring = 6;
        SKY_RAYS = new double[ring * 2 + 1][];
        SKY_WEIGHTS = new double[ring * 2 + 1];
        double[] elevations = {Math.toRadians(25), Math.toRadians(55)};
        for (int r = 0; r < 2; r++) {
            for (int i = 0; i < ring; i++) {
                double azimuth = (i + r * 0.5) * 2 * Math.PI / ring;
                double e = elevations[r];
                SKY_RAYS[r * ring + i] = new double[] {Math.cos(e) * Math.cos(azimuth), Math.sin(e), Math.cos(e) * Math.sin(azimuth)};
                SKY_WEIGHTS[r * ring + i] = Math.sin(e);
            }
        }
        SKY_RAYS[ring * 2] = new double[] {0, 1, 0};
        SKY_WEIGHTS[ring * 2] = 1.5;
    }
    private static final float[] AO_LEVELS = {0.6F, 0.74F, 0.87F, 1.0F};

    static final float[] SRGB_TO_LINEAR = new float[256];
    private static final int[] LINEAR_TO_SRGB = new int[4096];

    static {
        for (int i = 0; i < 256; i++) {
            double v = i / 255.0;
            SRGB_TO_LINEAR[i] = (float) (v <= 0.04045 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4));
        }
        for (int i = 0; i < 4096; i++) {
            double v = i / 4095.0;
            double s = v <= 0.0031308 ? v * 12.92 : 1.055 * Math.pow(v, 1 / 2.4) - 0.055;
            LINEAR_TO_SRGB[i] = (int) Math.round(Math.max(0, Math.min(1, s)) * 255);
        }
    }


    private final Map<Long, Tile> tiles;
    private final boolean fancy;
    // Rays repeatedly cross nearby chunk boundaries. Cache by grid cell and tag each entry
    // with its full coordinates so a distant tile can never cast a local shadow.
    private static final int CACHE_SIDE = 16;
    private final long[] cachedKeys = new long[CACHE_SIDE * CACHE_SIDE];
    private final Tile[] cachedTiles = new Tile[cachedKeys.length];
    private int highest = Integer.MIN_VALUE;
    private final float[][] light = new float[4][3];

    ReliefDaylight(Map<Long, Tile> detail, boolean fancy) {
        this.tiles = detail;
        this.fancy = fancy;
        java.util.Arrays.fill(cachedKeys, Long.MIN_VALUE);
        for (var tile : detail.values())
            for (var column : tile.columns()) highest = Math.max(highest, column.highest());
    }

    private boolean occludes(int x, int y, int z) {
        int cx = x >> 4, cz = z >> 4;
        int slot = (cz & (CACHE_SIDE - 1)) * CACHE_SIDE + (cx & (CACHE_SIDE - 1));
        long key = ReliefGeometry.key(cx, cz);
        if (cachedKeys[slot] != key) {
            cachedTiles[slot] = tiles.get(key);
            cachedKeys[slot] = key;
        }
        Tile tile = cachedTiles[slot];
        return tile != null && tile.at(x, z).occludes(y);
    }

    // TileBaker.blocked, specialized to an upward ray in a loaded surface snapshot.
    private boolean blocked(double ox, double oy, double oz, double dx, double dy, double dz, double distance, int steps) {
        double ix = 1 / dx, iy = 1 / dy, iz = 1 / dz;
        int cx = (int) Math.floor(ox), cy = (int) Math.floor(oy), cz = (int) Math.floor(oz);
        if (cy > highest) return false;
        if (occludes(cx, cy, cz)) return true;
        int stepX = dx > 0 ? 1 : -1;
        int stepY = dy > 0 ? 1 : -1;
        int stepZ = dz > 0 ? 1 : -1;
        double tDeltaX = dx == 0 ? Double.MAX_VALUE : Math.abs(ix);
        double tDeltaY = dy == 0 ? Double.MAX_VALUE : Math.abs(iy);
        double tDeltaZ = dz == 0 ? Double.MAX_VALUE : Math.abs(iz);
        double tMaxX = dx == 0 ? Double.MAX_VALUE : (dx > 0 ? cx + 1 - ox : ox - cx) * tDeltaX;
        double tMaxY = dy == 0 ? Double.MAX_VALUE : (dy > 0 ? cy + 1 - oy : oy - cy) * tDeltaY;
        double tMaxZ = dz == 0 ? Double.MAX_VALUE : (dz > 0 ? cz + 1 - oz : oz - cz) * tDeltaZ;
        for (int i = 0; i < steps; i++) {
            if (Math.min(tMaxX, Math.min(tMaxY, tMaxZ)) > distance) {
                return false;
            }
            if (tMaxX < tMaxY && tMaxX < tMaxZ) {
                cx += stepX;
                tMaxX += tDeltaX;
            } else if (tMaxY < tMaxZ) {
                cy += stepY;
                tMaxY += tDeltaY;
            } else {
                cz += stepZ;
                tMaxZ += tDeltaZ;
            }
            if (cy > highest) {
                return false;
            }
            if (occludes(cx, cy, cz)) return true;
        }
        return false;
    }

    /** Smooth corner occlusion on a top face, from the eight blocks around the cell above it. */
    private float ambientOcclusionTop(int x, int y, int z, double fx, double fz) {
        boolean n = this.occludes(x, y, z - 1);
        boolean s = this.occludes(x, y, z + 1);
        boolean w = this.occludes(x - 1, y, z);
        boolean e = this.occludes(x + 1, y, z);
        float nw = corner(w, n, this.occludes(x - 1, y, z - 1));
        float ne = corner(e, n, this.occludes(x + 1, y, z - 1));
        float sw = corner(w, s, this.occludes(x - 1, y, z + 1));
        float se = corner(e, s, this.occludes(x + 1, y, z + 1));
        return bilinear(nw, ne, sw, se, fx, fz);
    }

    /** Same for a south face; {@code z} is the open layer in front of it, {@code fy} runs bottom to top. */
    private float ambientOcclusionSouth(int x, int y, int z, double fx, double fy) {
        boolean up = this.occludes(x, y + 1, z);
        boolean down = this.occludes(x, y - 1, z);
        boolean w = this.occludes(x - 1, y, z);
        boolean e = this.occludes(x + 1, y, z);
        float tw = corner(w, up, this.occludes(x - 1, y + 1, z));
        float te = corner(e, up, this.occludes(x + 1, y + 1, z));
        float bw = corner(w, down, this.occludes(x - 1, y - 1, z));
        float be = corner(e, down, this.occludes(x + 1, y - 1, z));
        return bilinear(tw, te, bw, be, fx, 1 - fy);
    }

    static float corner(boolean side1, boolean side2, boolean diagonal) {
        if (side1 && side2) {
            return AO_LEVELS[0];
        }
        return AO_LEVELS[3 - (side1 ? 1 : 0) - (side2 ? 1 : 0) - (diagonal ? 1 : 0)];
    }

    /** {@code a b} on the first row, {@code c d} on the second. */
    private static float bilinear(float a, float b, float c, float d, double fx, double fy) {
        float top = (float) (a + (b - a) * fx);
        float bottom = (float) (c + (d - c) * fx);
        return (float) (top + (bottom - top) * fy);
    }

    private static float luminance(float r, float g, float b) {
        return 0.2126F * r + 0.7152F * g + 0.0722F * b;
    }


    void face(int x, int y, int z, ReliefGeometry.Face face, int emissionLevel) {
        boolean side = face.side;
        double fx = (face.b.x() + face.d.x()) * 0.5;
        double fy = (face.b.y() + face.d.y()) * 0.5;
        double fz = (face.b.z() + face.d.z()) * 0.5;
        double ox = x + fx, oy = y + fy + (side ? 0 : 1e-4), oz = z + fz + (side ? 1e-4 : 0);
        double open = 0, total = 0;
        for (int i = 0; i < SKY_RAYS.length; i++) {
            double[] ray = SKY_RAYS[i];
            if (!blocked(ox, oy, oz, ray[0], ray[1], ray[2], SKY_REACH, 32)) open += SKY_WEIGHTS[i];
            total += SKY_WEIGHTS[i];
        }
        float sky = (float)(open / total);
        if (!fancy) {
            boolean shadow = blocked(ox, oy, oz, SUN_X, SUN_Y, SUN_Z, SHADOW_DISTANCE, 96);
            surface(DEFAULT, shadow ? 0 : side ? SUN_Z / SUN_Y : 1, 1, sky, emissionLevel / 15F, side ? SIDE : 1, oy, light[0]);
            for (int i = 1; i < 4; i++) System.arraycopy(light[0], 0, light[i], 0, 3);
            return;
        }
        for (int i = 0; i < 4; i++) {
            double s = (i & 1) == 0 ? 0.01 : 0.99;
            double t = (i & 2) == 0 ? 0.01 : 0.99;
            var a = face.a;
            fx = a.x() + s * (face.b.x() - a.x()) + t * (face.d.x() - a.x());
            fy = a.y() + s * (face.b.y() - a.y()) + t * (face.d.y() - a.y());
            fz = a.z() + s * (face.b.z() - a.z()) + t * (face.d.z() - a.z());
            // Adjacent faces must sample the same sun at their shared corners. Assigning
            // one jitter direction per corner leaves a comb along straight shadow edges.
            double direct = 0;
            for (var jitter : SUN_JITTER) {
                double sx = SUN_X + jitter[0], sz = SUN_Z + jitter[2];
                if (!blocked(x + fx, y + fy + (side ? 0 : 1e-4), z + fz + (side ? 1e-4 : 0),
                    sx, SUN_Y, sz, SHADOW_DISTANCE, 96)) direct += side ? sz / SUN_Y : 1;
            }
            float ao = side ? ambientOcclusionSouth(x, y, z+1, fx, fy) : ambientOcclusionTop(x, y+1, z, fx, fz);
            surface(DEFAULT, direct / SUN_JITTER.length, ao, sky, emissionLevel / 15F, side ? SIDE : 1, y + fy, light[i]);
        }
    }

    static void surface(TurningSurface.Style style, double lambert, float ao, float sky, float emission,
                        float facing, double y, float[] rgb) {
        float aoSun = Math.max(0, 1 - style.cornerOcclusion() * (1 - ao));
        float aoSky = Math.min(ao, aoSun);
        float direct = (float) (style.sunStrength() * lambert) * aoSun;
        // The surface map is a daytime view lit only by the sun and the sky, so it depends on
        // blocks alone and light updates never make its colours stale.
        float ambient = style.ambient() * aoSky;
        float occlusion = style.skyOcclusion();
        if (occlusion > 0) {
            // Less sky overhead, less ambient light: under trees, down in valleys and at the
            // foot of walls. This is what makes the levels of the world read apart.
            ambient *= 1 - occlusion * (1 - (0.15F + 0.85F * sky));
        }
        float[] skyTint = style.shadowTint();
        float[] sunTint = style.sunTint();
        float r = ambient * skyTint[0] + direct * sunTint[0];
        float g = ambient * skyTint[1] + direct * sunTint[1];
        float b = ambient * skyTint[2] + direct * sunTint[2];
        float heightShade = style.heightShade();
        if (heightShade != 0) {
            // High ground a little brighter, low ground darker, so hills and valleys still read
            // apart when zoomed out too far to see their shadows.
            float above = (float) Math.max(-1, Math.min(1, (y - 64) / 64));
            float f = 1 + heightShade * above;
            r *= f;
            g *= f;
            b *= f;
        }
        if (emission > 0) {
            float glow = 0.35F + emission * 0.85F;
            r = Math.max(r, glow);
            g = Math.max(g, glow);
            b = Math.max(b, glow);
        }
        rgb[0] = r * facing;
        rgb[1] = g * facing;
        rgb[2] = b * facing;
    }

    int color(int texel, double s, double t) {
        float r = SRGB_TO_LINEAR[texel >>> 16 & 255] * channel(0, s, t);
        float g = SRGB_TO_LINEAR[texel >>> 8 & 255] * channel(1, s, t);
        float b = SRGB_TO_LINEAR[texel & 255] * channel(2, s, t);
        return grade(1.35F, DEFAULT.exposure(), r, g, b, texel >>> 24);
    }

    static int grade(float saturation, float exposure, float r, float g, float b, int alpha) {
        float l = luminance(r, g, b);
        r = (l + (r - l) * saturation) * exposure;
        g = (l + (g - l) * saturation) * exposure;
        b = (l + (b - l) * saturation) * exposure;
        int ri = LINEAR_TO_SRGB[Math.min(4095, Math.max(0, (int) (r * 4095)))];
        int gi = LINEAR_TO_SRGB[Math.min(4095, Math.max(0, (int) (g * 4095)))];
        int bi = LINEAR_TO_SRGB[Math.min(4095, Math.max(0, (int) (b * 4095)))];
        return (alpha << 24) | (ri << 16) | (gi << 8) | bi;
    }

    private float channel(int c, double s, double t) {
        return bilinear(light[0][c], light[1][c], light[2][c], light[3][c], s, t);
    }

    /** Diorama TileBaker.mixWater, using the actual colour and distance of the rasterized floor. */
    static int water(int floor, int water, double depth) {
        float wr = SRGB_TO_LINEAR[water >>> 16 & 255];
        float wg = SRGB_TO_LINEAR[water >>> 8 & 255];
        float wb = SRGB_TO_LINEAR[water & 255];
        float peak = Math.max(1e-4F, Math.max(wr, Math.max(wg, wb)));
        float deep = (float) (0.3 + 0.7 * Math.exp(-depth / 18));
        float l = luminance(wr, wg, wb);
        return 0xff000000
            | waterChannel(floor >>> 16 & 255, wr, peak, deep, l, depth) << 16
            | waterChannel(floor >>> 8 & 255, wg, peak, deep, l, depth) << 8
            | waterChannel(floor & 255, wb, peak, deep, l, depth);
    }

    private static int waterChannel(int floor, float water, float peak, float deep, float l, double depth) {
        float transmission = (float) Math.exp(-depth * (0.45 * (1 - water / peak) + 0.16));
        float deepColor = Math.max(0, l + (water - l) * 1.2F) * deep;
        float linear = SRGB_TO_LINEAR[floor] * transmission + deepColor * (1 - transmission);
        return LINEAR_TO_SRGB[Math.min(4095, Math.max(0, (int) (linear * 4095)))];
    }

}
