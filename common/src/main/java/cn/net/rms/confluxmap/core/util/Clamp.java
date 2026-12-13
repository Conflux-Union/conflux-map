package cn.net.rms.confluxmap.core.util;

/**
 * Plain Java 16 numeric clamping shared across all supported Minecraft versions.
 *
 * <p>Minecraft 26.4 removed {@code Mth.clamp} in favor of JDK 21's {@code Math.clamp}, which is
 * unavailable on the Java 16/17 lines (1.17.1-1.20.1) and throws when {@code min > max}. Keeping
 * the clamp helpers here preserves identical non-throwing semantics on every version without
 * preprocessor branches.
 */
public final class Clamp {
    private Clamp() {
    }

    public static int clamp(final int value, final int min, final int max) {
        return Math.min(Math.max(value, min), max);
    }

    public static float clamp(final float value, final float min, final float max) {
        return value < min ? min : Math.min(value, max);
    }

    public static double clamp(final double value, final double min, final double max) {
        return value < min ? min : Math.min(value, max);
    }
}
