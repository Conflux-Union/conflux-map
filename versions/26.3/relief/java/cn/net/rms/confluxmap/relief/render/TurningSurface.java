package cn.net.rms.confluxmap.relief.render;

import cn.net.rms.confluxmap.core.store.ColumnStore;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import cn.net.rms.confluxmap.core.tile.ReliefMap;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.relief.MapStyle;
import cn.net.rms.confluxmap.relief.bake.TileBaker;
import cn.net.rms.confluxmap.relief.bake.TurningLight;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.BitSet;
import java.util.concurrent.ForkJoinPool;
import java.util.stream.IntStream;

/**
 * A rotating orthographic height field. Rotate world X/Z before pitching the camera, so
 * elevation always projects straight up. Only source columns survive a change of bearing.
 * Uses the same pitch and surface convention as Diorama (Dara Adedeji, MIT,
 * https://github.com/SunkenInTime/diorama) and TerrainPreview.
 */
public final class TurningSurface {
    // Limit the CPU pass and texture upload independently of framebuffer and GUI scale.
    private static final int MAX_EDGE = 960;
    // A separate bounded pool keeps the current frame independent of queued map bakes.
    private static final int WORKERS = Math.clamp(Runtime.getRuntime().availableProcessors() / 3, 1, 4);
    private static final ForkJoinPool RASTER = new ForkJoinPool(WORKERS);
    private static final int STRIP = 32;
    private static final long UNKNOWN = Long.MIN_VALUE;
    private static final double TILT = ReliefMap.Z_SCALE;
    private static final double RISE = Math.sqrt(1 - TILT * TILT);

    private ReliefMap.Camera camera;
    private double angle, cos, sin, ratio;
    private int size, width, height, stride, left, top, across, rows;
    private int[] colors, hitX, hitZ, hitY;
    private Page[] pages = new Page[0];
    private TurningLight light;
    private int bottom, ceiling;
    private long revision;

    // Lazily read only visited samples. A version change invalidates one region, including
    // previously empty columns. Keep pages in world space even when crossing a cardinal.
    private static final class Page {
        // Adjacent screen columns can visit the same sample. Publish the height and colour
        // atomically; duplicate first reads are benign and region versions are checked per frame.
        private static final VarHandle VALUES = MethodHandles.arrayElementVarHandle(long[].class);
        private static final VarHandle COLORS = MethodHandles.arrayElementVarHandle(int[].class);
        final RegionColumns region;
        int version;
        final int shift;
        final long[] samples;
        int[] lit;
        Page(RegionColumns region, int stride) {
            this.region = region;
            version = region.version();
            shift = Integer.numberOfTrailingZeros(stride);
            samples = new long[(256 / stride) * (256 / stride)];
        }

        int index(int x, int z) {
            return ((z & 255) >> shift) * (256 >> shift) + ((x & 255) >> shift);
        }

        long sample(int x, int z, int stride) {
            int index = index(x,z);
            long value = (long)VALUES.getOpaque(samples,index);
            if (value == 0) {
                value = region.reliefSampleAt((x & 255) + stride / 2, (z & 255) + stride / 2);
                VALUES.setOpaque(samples,index,value == 0 ? UNKNOWN : value);
            }
            return value == UNKNOWN ? 0 : value;
        }

        int daylight(TurningLight light, int x, int z, int h, int color, float[] rgb) {
            int index = index(x,z);
            // Opaque pixels are never zero. As with samples, two strips may compute the same
            // value on first use. Each worker has its own scratch buffer.
            int result = (int)COLORS.getOpaque(lit,index);
            if (result == 0) {
                result = light.top(x,h,z,color,rgb);
                COLORS.setOpaque(lit,index,result);
            }
            return result;
        }

        // A change in a neighbour only affects the strip facing that neighbour.
        void invalidateLight(int dx, int dz) {
            if (lit == null) {
                lit = new int[samples.length];
                return;
            }
            int width = RegionColumns.SIZE >> shift;
            int reach = Math.ceilDiv((int)TileBaker.SHADOW_DISTANCE,1 << shift);
            int x0 = dx > 0 ? width - reach : 0, x1 = dx < 0 ? reach : width;
            int z0 = dz > 0 ? width - reach : 0, z1 = dz < 0 ? reach : width;
            for (int z = z0; z < z1; z++) Arrays.fill(lit,z*width+x0,z*width+x1,0);
        }
    }

    public long revision() { return revision; }
    public int size() { return size; }
    public int[] pixels() { return colors; }
    public float fractionX() { return (float)(camera.width() * ratio / size); }
    public float fractionY() { return (float)(camera.height() * ratio / size); }
    public int minRegionX() { return left; }
    public int minRegionZ() { return top; }
    public int maxRegionX() { return left + across - 1; }
    public int maxRegionZ() { return top + rows - 1; }

    public boolean update(ReliefMap.Camera next, double radians, ColumnStore store, int minY, int maxY) {
        return update(next, radians, store, minY, maxY, false);
    }

    public boolean update(ReliefMap.Camera next, double radians, ColumnStore store, int minY, int maxY, boolean lighting) {
        int edge = Math.min(MAX_EDGE, Math.max(next.width(), next.height()));
        if (edge <= 0 || next.width() <= 0 || next.height() <= 0 || store == null) return false;
        ratio = edge / (double)Math.max(next.width(), next.height());
        double scale = next.scale() / ratio;
        int step = Integer.highestOneBit(Math.clamp((int)Math.round(scale), 1, 256));
        // All possible X/Z under the screen, including the full height displacement. Keeping
        // this footprint independent of yaw avoids churn in the tile loader while dragging.
        double far = Math.max(Math.abs(next.worldZ(0,minY) - next.z()),
            Math.abs(next.worldZ(next.height(),maxY + 1.0) - next.z()));
        double radius = Math.hypot(next.width() * next.scale() * .5, far) + 2 * step;
        MapStyle style = MapStyle.get();
        boolean relight = lighting ? light == null || !light.matches(style,step) : light != null;
        if (relight) light = lighting ? new TurningLight(style,step,this::heightAt) : null;
        if (lighting) radius += Math.max(step, TileBaker.SHADOW_DISTANCE);
        boolean changed = refresh(store, next, radius, step, relight);
        if (!changed && next.equals(camera) && angle == radians && bottom == minY && ceiling == maxY) return false;
        camera = next;
        angle = radians;
        bottom = minY;
        ceiling = maxY;
        cos = Math.cos(angle);
        sin = Math.sin(angle);
        width = Math.min(edge, (int)Math.ceil(camera.width() * ratio));
        height = Math.min(edge, (int)Math.ceil(camera.height() * ratio));
        if (size != edge) {
            size = edge;
            colors = new int[size * size];
            hitX = new int[colors.length];
            hitZ = new int[colors.length];
            hitY = new int[colors.length];
        } else {
            Arrays.fill(colors, 0);
        }
        double start = camera.worldZ(0,minY) - camera.z() - step;
        double end = camera.worldZ(camera.height(),maxY + 1.0) - camera.z() + step;
        if (WORKERS == 1 || width <= STRIP) {
            renderColumns(0,width,start,end,scale);
        } else {
            // No queue of old angles: all strips must finish before publishing one matching
            // colour / pick buffer. Only the render thread uploads the finished texture.
            RASTER.submit(() -> IntStream.range(0,Math.ceilDiv(width,STRIP)).parallel().forEach(strip ->
                renderColumns(strip*STRIP,Math.min(width,(strip+1)*STRIP),start,end,scale))).join();
        }
        revision++;
        return true;
    }

    private void renderColumns(int from, int to, double start, double end, double scale) {
        float[] rgb = light == null ? null : new float[3];
        for (int i = from; i < to; i++) {
            double u = (i + .5 - camera.width() * ratio * .5) * scale;
            trace(i, camera.x() + cos * u, camera.z() - sin * u, start, end, scale, rgb);
        }
    }

    private Page pageAt(int x, int z) {
        return pages[((z >> 8)-top)*across + (x >> 8)-left];
    }

    private int heightAt(int x, int z) {
        Page p = pageAt(x,z);
        long sample = p == null ? 0 : p.sample(x,z,stride);
        return sample == 0 ? Integer.MIN_VALUE : (int)(sample >> 32);
    }

    private boolean refresh(ColumnStore store, ReliefMap.Camera next, double radius, int step, boolean relight) {
        int x0 = (int)Math.floor(next.x() - radius) >> 8;
        int z0 = (int)Math.floor(next.z() - radius) >> 8;
        int w = ((int)Math.floor(next.x() + radius) >> 8) - x0 + 1;
        int h = ((int)Math.floor(next.z() + radius) >> 8) - z0 + 1;
        boolean moved = x0 != left || z0 != top || across != w || rows != h || stride != step;
        Page[] current = moved ? new Page[w * h] : pages;
        boolean changed = moved || relight;
        BitSet dirty = null;
        for (int z = z0; z < z0+h; z++) for (int x = x0; x < x0+w; x++) {
            Page p = stride == step && x >= left && x < left + across && z >= top && z < top + rows
                ? pages[(z-top)*across + x-left] : null;
            RegionColumns region = store.region(x,z);
            if (p == null ? region != null : p.region != region || p.version != region.version()) {
                if (p != null && p.region == region) {
                    p.version = region.version();
                    Arrays.fill(p.samples,0);
                } else {
                    p = region == null ? null : new Page(region, step);
                }
                changed = true;
                if (light != null && !relight) {
                    if (dirty == null) dirty = new BitSet(current.length);
                    dirty.set((z-z0)*w + x-x0);
                }
            }
            current[(z-z0)*w + x-x0] = p;
        }
        if (relight) {
            for (Page p : current) if (p != null) {
                if (light == null) p.lit = null;
                else p.invalidateLight(0,0);
            }
        } else if (dirty != null) {
            // Shadow and local sky samples reach at most one region away, even at coarse zoom.
            for (int i = dirty.nextSetBit(0); i >= 0; i = dirty.nextSetBit(i+1)) {
                int x = i % w, z = i / w;
                for (int j = Math.max(0,z-1); j <= Math.min(h-1,z+1); j++) {
                    for (int k = Math.max(0,x-1); k <= Math.min(w-1,x+1); k++) {
                        Page p = current[j*w+k];
                        if (p != null) p.invalidateLight(x-k,z-j);
                    }
                }
            }
        }
        pages = current;
        stride = step;
        left = x0;
        top = z0;
        across = w;
        rows = h;
        return changed;
    }

    // Walk the exact X/Z grid crossings of one screen column, far to near. Adjacent
    // intervals share a boundary; their height difference is the exposed vertical face.
    private void trace(int column, double ox, double oz, double d, double end, double scale, float[] rgb) {
        int x = (int)Math.floor((ox + sin*d) / stride) * stride;
        int z = (int)Math.floor((oz + cos*d) / stride) * stride;
        int sx = sin < 0 ? -stride : stride, sz = cos < 0 ? -stride : stride;
        double tx = sin == 0 ? Double.POSITIVE_INFINITY : (x + Math.max(0,sx) - ox) / sin;
        double tz = cos == 0 ? Double.POSITIVE_INFINITY : (z + Math.max(0,sz) - oz) / cos;
        double dx = stride / Math.abs(sin), dz = stride / Math.abs(cos);
        double middle = camera.height() * ratio * .5;
        int prevX = 0, prevZ = 0, prevH = 0, prevColor = 0, prevEnd = 0;
        while (d < end) {
            double next = Math.min(tx,tz);
            Page p = pageAt(x,z);
            long sample = p == null ? 0 : p.sample(x,z,stride);
            if (sample != 0) {
                int h = (int)(sample >> 32);
                double rise = (h + 1 - camera.referenceY()) * RISE;
                int back = (int)Math.round(middle + (d*TILT - rise) / scale);
                int front = (int)Math.round(middle + (next*TILT - rise) / scale);
                if (prevColor != 0 && prevEnd < back && back > 0 && prevEnd < height) {
                    // A cliff can enter the frame even though its top was culled above it.
                    if (light != null && prevEnd < 0) {
                        Page prev = pageAt(prevX,prevZ);
                        prevColor = prev.daylight(light,prevX,prevZ,prevH,(int)prev.sample(prevX,prevZ,stride),rgb);
                    }
                    int side = light == null ? Argb.scale(prevColor, x != prevX ? .56f : .72f)
                        : light.side(prevColor, x != prevX, sx, sz);
                    span(column,prevEnd,back,prevX,prevZ,prevH,side);
                }
                int color = Argb.toAbgr((int)sample);
                if (light != null) {
                    if (front >= 0 && back < height)
                        color = p.daylight(light,x,z,h,(int)sample,rgb);
                } else if (prevColor != 0 && prevH != h)
                    color = Argb.scale(color, prevH < h ? 1.10f : .84f);
                span(column,back,front,x,z,h,color);
                prevX = x;
                prevZ = z;
                prevH = h;
                prevColor = color;
                prevEnd = front;
            } else {
                prevColor = 0;
            }
            d = next;
            if (tx <= next) { x += sx; tx += dx; }
            if (tz <= next) { z += sz; tz += dz; }
        }
    }

    private void span(int column, int start, int stop, int x, int z, int h, int color) {
        int limit = Math.min(height,stop);
        for (int y = Math.max(0,start); y < limit; y++) {
            int i = y*size + column;
            colors[i] = color;
            hitX[i] = x + stride / 2;
            hitZ[i] = z + stride / 2;
            hitY[i] = h;
        }
    }

    private int index(double x, double y) {
        return Math.clamp((int)(y*ratio),0,height-1)*size + Math.clamp((int)(x*ratio),0,width-1);
    }

    boolean covered(double x, double y) { return colors[index(x,y)] != 0; }

    public int worldX(double x, double y) {
        int i = index(x,y);
        if (colors[i] != 0) return hitX[i];
        double u = (x - camera.width()*.5) * camera.scale();
        double depth = (y - camera.height()*.5) * camera.scale() / TILT;
        return (int)Math.floor(camera.x() + cos*u + sin*depth);
    }

    public int worldZ(double x, double y) {
        int i = index(x,y);
        if (colors[i] != 0) return hitZ[i];
        double u = (x - camera.width()*.5) * camera.scale();
        double depth = (y - camera.height()*.5) * camera.scale() / TILT;
        return (int)Math.floor(camera.z() - sin*u + cos*depth);
    }

    public ReliefMap.Point pick(double x, double y) {
        int i = index(x,y);
        return colors[i] == 0 ? new ReliefMap.Point(worldX(x,y),worldZ(x,y))
            : new ReliefMap.Point(hitX[i],hitZ[i],hitY[i]);
    }
}
