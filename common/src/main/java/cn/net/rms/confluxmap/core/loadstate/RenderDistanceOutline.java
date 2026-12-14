package cn.net.rms.confluxmap.core.loadstate;

/** Half-widths of vanilla render rows in chunks, without the extra loading ring. */
public final class RenderDistanceOutline {
    private final int[] widths;

    public RenderDistanceOutline(final int radius, final boolean rounded) {
        if (radius < 1 || radius > 256) throw new IllegalArgumentException("Invalid render distance");
        widths = new int[radius + 1];
        int extent = radius;
        for (int row = 0; row <= radius; row++) {
            final int dz = Math.max(0, row - 1);
            while (rounded && (extent - 1) * (extent - 1) + dz * dz >= radius * radius) {
                extent--;
            }
            widths[row] = extent;
        }
    }

    public int radius() {
        return widths.length - 1;
    }

    public int extent(final int offset) {
        return widths[Math.abs(offset)];
    }
}
