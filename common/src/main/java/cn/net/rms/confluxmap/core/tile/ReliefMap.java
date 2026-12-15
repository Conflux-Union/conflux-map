package cn.net.rms.confluxmap.core.tile;

import cn.net.rms.confluxmap.core.store.ColumnStore;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import cn.net.rms.confluxmap.core.util.Argb;
import java.util.Arrays;
import java.util.Map;
import cn.net.rms.confluxmap.core.tile.ReliefGeometry.*;

/** North-up, orthographic surface raster. The same painter writes the colour and the hit column. */
public final class ReliefMap {
    // North-facing Projection.v / zAt in Diorama's default 50-degree style (see ReliefDaylight).
    public static final double Z_SCALE = Math.sin(ReliefDaylight.PITCH);
    static final double Y_SCALE = Math.cos(ReliefDaylight.PITCH);
    private static final int EMPTY = Integer.MIN_VALUE;

    private ReliefMap() {
    }

    public record Camera(double x, double z, double referenceY, double scale, int width, int height) {
        public double screenX(double worldX) {
            return width * 0.5 + (worldX - x) / scale;
        }

        public double screenY(double worldZ, double elevation) {
            return height * 0.5 + ((worldZ - z) * Z_SCALE - (elevation - referenceY) * Y_SCALE) / scale;
        }

        public double worldX(double screenX) {
            return x + (screenX - width * 0.5) * scale;
        }

        public double worldZ(double screenY, double elevation) {
            return z + ((screenY - height * 0.5) * scale + (elevation - referenceY) * Y_SCALE) / Z_SCALE;
        }
    }

    public record Point(int x, int z, int faceY) {
        public Point(int x, int z) { this(x, z, EMPTY); }
        public boolean hasFaceY() { return faceY != EMPTY; }
    }

    public static final class Frame {
        public final Camera camera;
        public final int[] colors;
        private final int[] hitZ;
        private final int[] hitY;
        private final float[] localDepth;

        Frame(Camera camera) {
            this.camera = camera;
            colors = new int[camera.width * camera.height];
            hitZ = new int[colors.length];
            hitY = new int[colors.length];
            localDepth = new float[colors.length];
            Arrays.fill(hitZ, EMPTY);
            Arrays.fill(hitY, EMPTY);
        }

        public Point pick(double pixelX, double pixelY) {
            int x = (int) Math.floor(pixelX), y = (int) Math.floor(pixelY);
            if (x < 0 || y < 0 || x >= camera.width || y >= camera.height) return null;
            int z = hitZ[y * camera.width + x];
            return z == EMPTY ? null : new Point(sampleX(camera, x), z, hitY[y * camera.width + x]);
        }
    }

    private static int sampleX(Camera camera, int pixel) {
        return (int) Math.floor(camera.worldX(pixel + 0.5));
    }

    /** Paint the northern columns first. A southern column then covers anything hidden behind it. */
    public static Frame render(Camera camera, ColumnStore store, int minY, int maxY) {
        return render(camera, store, minY, maxY, Map.of());
    }

    public record Style(boolean fancy, boolean outlines, boolean roundedFog) {}

    public static Frame render(Camera camera, ColumnStore store, int minY, int maxY, Map<Long, Tile> detail) {
        return render(camera, store, minY, maxY, detail, new Style(true, true, false));
    }

    public static Frame render(Camera camera, ColumnStore store, int minY, int maxY, Map<Long, Tile> detail, Style style) {
        Frame frame = new Frame(camera);
        ReliefDaylight light = new ReliefDaylight(detail, style.fancy());
        int minZ = (int) Math.floor(camera.worldZ(0, minY)) - 1;
        int maxZ = (int) Math.ceil(camera.worldZ(camera.height, maxY + 1.0)) + 1;
        // Keep the full north/south silhouette even when multiple columns share one screen pixel.
        for (int px = 0; px < camera.width;) {
            if (Thread.currentThread().isInterrupted()) return null;
            int x = sampleX(camera, px);
            int endX = px + 1;
            while (endX < camera.width && sampleX(camera, endX) == x) endX++;
            long previous = 0;
            double shadowHeight = Double.NEGATIVE_INFINITY;
            RegionColumns region = null;
            Tile tile = null;
            for (int z = minZ; z <= maxZ; z++) {
                if (z == minZ || (z & 255) == 0) region = store.region(x >> 8, z >> 8);
                if (z == minZ || (z & 15) == 0) tile = detail.get(ReliefGeometry.key(x >> 4, z >> 4));
                shadowHeight -= 0.75;
                if (tile != null) {
                    Column column = tile.at(x, z);
                    for (Block block : column.blocks()) {
                        for (Face face : block.faces())
                            paint(frame, x, z, block, face, px, endX, light);
                    }
                    shadowHeight = Math.max(shadowHeight, column.highest());
                    previous = 0;
                    continue;
                }
                if (region == null) {
                    previous = 0;
                    shadowHeight = Double.NEGATIVE_INFINITY;
                    z = Math.min(maxZ, z | 15);
                    continue;
                }
                long sample = region.reliefSampleAt(x & 255, z & 255);
                // A low northern sun leaves a short directional shadow beyond each higher surface.
                if (sample != 0) {
                    int elevation = (int) (sample >> 32);
                    int top = edge(camera.screenY(z, elevation + 1.0));
                    int bottom = edge(camera.screenY(z + 1.0, elevation + 1.0));
                    if (previous != 0 && (int) (previous >> 32) > elevation) {
                        int wallTop = edge(camera.screenY(z, (int) (previous >> 32) + 1.0));
                        span(frame, px, endX, wallTop, top, Argb.scale((int) previous, 0.67f), z - 1);
                    }
                    float sun = (float) (1 - Math.min(0.28, Math.max(0, shadowHeight - elevation) * 0.065));
                    span(frame, px, endX, top, bottom, Argb.scale((int) sample, sun), z);
                    shadowHeight = Math.max(shadowHeight, elevation);
                } else {
                    shadowHeight = Double.NEGATIVE_INFINITY;
                }
                previous = sample;
            }
            px = endX;
        }
        if (!detail.isEmpty() && style.outlines()) outline(frame);
        if (style.roundedFog()) roundCoverage(frame);
        return frame;
    }

    /** Diorama ExportFog.roundOff, adapted to the projected coverage buffer. */
    private static void roundCoverage(Frame frame) {
        int width = frame.camera.width, height = frame.camera.height;
        int known = 0;
        for (int z : frame.hitZ) if (z != EMPTY) known++;
        if (known == 0 || known == frame.colors.length) return;
        float[] mask = new float[frame.colors.length], scratch = new float[mask.length];
        for (int i = 0; i < mask.length; i++) if (frame.hitZ[i] != EMPTY) mask[i] = 1;
        int radius = Math.max(1, (int)Math.round(2 / frame.camera.scale));
        for (int pass = 0; pass < 2; pass++) {
            blur(mask, scratch, width, height, 1, width, radius);
            blur(scratch, mask, height, width, width, 1, radius);
        }
        for (int i = 0; i < mask.length; i++) {
            if (mask[i] >= 0.85f || frame.hitZ[i] == EMPTY) continue;
            float t = Math.max(0, (mask[i] - 0.5f) / 0.35f);
            int alpha = Math.round((frame.colors[i] >>> 24) * t * t * (3 - 2 * t));
            frame.colors[i] = (frame.colors[i] & 0xffffff) | alpha << 24;
            if (alpha == 0) frame.hitZ[i] = EMPTY;
        }
    }

    private static void blur(float[] src, float[] dst, int length, int lines, int step, int stride, int radius) {
        for (int line = 0; line < lines; line++) {
            int base = line * stride;
            float sum = 0;
            for (int k = -radius; k <= radius; k++) sum += src[base + Math.max(0, Math.min(length-1,k))*step];
            for (int k = 0; k < length; k++) {
                dst[base + k*step] = sum / (2*radius + 1);
                sum += src[base + Math.min(length-1, k+radius+1)*step] - src[base + Math.max(0,k-radius)*step];
            }
        }
    }

    private static int edge(double screen) {
        return (int) Math.ceil(screen - 0.5);
    }

    private static void paint(Frame frame, int x, int z, Block block, Face face, int left, int right,
                              ReliefDaylight daylight) {
        if (face.inverse == 0) return;
        Camera camera = frame.camera;
        double originY = camera.screenY(z, block.y());
        int top = Math.max(0, edge(originY + face.vMin / camera.scale));
        int bottom = Math.min(camera.height, edge(originY + face.vMax / camera.scale));
        left = Math.max(left, edge(camera.screenX(x + face.xMin)));
        right = Math.min(right, edge(camera.screenX(x + face.xMax)));
        if (top >= bottom || left >= right) return;
        daylight.face(x, block.y(), z, face, block.emission());
        int resolution = Math.max(1, (int) Math.round(1 / camera.scale));
        var a = face.a;
        var b = face.b;
        var d = face.d;
        for (int py = top; py < bottom; py++) {
            double h = (py + 0.5 - originY) * camera.scale - a.ordinate();
            for (int px = left; px < right; px++) {
                double w = camera.worldX(px + 0.5) - x - a.x();
                double s = (w * (d.ordinate() - a.ordinate()) - h * (d.x() - a.x())) * face.inverse;
                double t = (h * (b.x() - a.x()) - w * (b.ordinate() - a.ordinate())) * face.inverse;
                if (s < 0 || s > 1 || t < 0 || t > 1) continue;
                int p = py * camera.width + px;
                float depth = (float) (a.z() + s * (b.z() - a.z()) + t * (d.z() - a.z()));
                if (frame.hitZ[p] == z && frame.hitY[p] != EMPTY && frame.localDepth[p] > depth + 1e-5) continue;
                int texel = face.texture.sample(a.u() + s * (b.u() - a.u()) + t * (d.u() - a.u()),
                    a.v() + s * (b.v() - a.v()) + t * (d.v() - a.v()), resolution);
                if ((texel >>> 24) < 32) continue;
                if (face.tinted) texel = Argb.multiply(texel, block.tint());
                int color = daylight.color(texel, s, t);
                if (face.water) {
                    double path = frame.hitY[p] == EMPTY ? Double.POSITIVE_INFINITY :
                        Math.max(0, (z - frame.hitZ[p] + depth - frame.localDepth[p]) / Y_SCALE);
                    color = ReliefDaylight.water(frame.colors[p], color, path);
                }
                frame.colors[p] = (color >>> 24) == 255 ? color : Argb.over(color, frame.colors[p]);
                frame.hitZ[p] = z;
                frame.hitY[p] = block.y();
                frame.localDepth[p] = depth;
            }
        }
    }

    /** Diorama TileBaker's four-neighbour depth outline, expressed in our north-up hit buffer. */
    private static void outline(Frame frame) {
        int width = frame.camera.width;
        double edge = Math.max(1.5 * Y_SCALE, frame.camera.scale / Z_SCALE + 0.01);
        for (int y = 1; y < frame.camera.height - 1; y++) {
            for (int x = 1; x < width - 1; x++) {
                int p = y * width + x;
                if (frame.hitY[p] == EMPTY) continue;
                if (nearer(frame, p, p-1, edge) || nearer(frame, p, p+1, edge)
                    || nearer(frame, p, p-width, edge) || nearer(frame, p, p+width, edge))
                    frame.colors[p] = Argb.scale(frame.colors[p], 1 - 0.38F);
            }
        }
    }

    private static boolean nearer(Frame frame, int p, int other, double edge) {
        return frame.hitY[other] != EMPTY && frame.hitZ[other] - frame.hitZ[p]
            + frame.localDepth[other] - frame.localDepth[p] > edge;
    }

    private static void span(Frame frame, int left, int right, int top, int bottom, int color, int z) {
        int width = frame.camera.width;
        for (int y = Math.max(0, top), end = Math.min(frame.camera.height, bottom); y < end; y++) {
            int offset = y * width;
            Arrays.fill(frame.colors, offset + left, offset + right, color);
            Arrays.fill(frame.hitZ, offset + left, offset + right, z);
            Arrays.fill(frame.hitY, offset + left, offset + right, EMPTY);
        }
    }
}
