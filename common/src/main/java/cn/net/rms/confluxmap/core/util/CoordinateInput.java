package cn.net.rms.confluxmap.core.util;

import java.util.OptionalInt;

/**
 * Parses block coordinates typed into the map's inline coordinate editor.
 *
 * <p>Accepts a single coordinate (used by waypoint and travel-node forms) and jump targets in
 * either {@code X Z} or {@code X Y Z} order, with commas, whitespace, or a mix of both as the
 * separator. Every value must be an integer inside the world border (±30,000,000).
 */
public final class CoordinateInput {
    public static final int WORLD_LIMIT = 30_000_000;
    private static final String SEPARATOR = "\\s*,\\s*|\\s+";

    private CoordinateInput() {
    }

    /** A horizontal jump target; {@code blockY} is present only when {@code X Y Z} was entered. */
    public record Target(int blockX, int blockZ, OptionalInt blockY) {
        public Target {
            if (blockY == null) {
                blockY = OptionalInt.empty();
            }
        }
    }

    /** One signed integer block coordinate, or null when malformed or outside the world border. */
    public static Integer parseCoordinate(final String text) {
        if (text == null) {
            return null;
        }
        try {
            final int block = Integer.parseInt(text.strip());
            return block >= -WORLD_LIMIT && block <= WORLD_LIMIT ? block : null;
        } catch (final NumberFormatException invalid) {
            return null;
        }
    }

    /**
     * Parses a two- or three-value jump target. Three values are read as {@code X Y Z}; the jump
     * itself re-centres on X and Z, and Y is retained for callers that show the parsed height.
     */
    public static Target parseTarget(final String text) {
        if (text == null) {
            return null;
        }
        final String trimmed = text.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        final String[] parts = trimmed.split(SEPARATOR, -1);
        if (parts.length != 2 && parts.length != 3) {
            return null;
        }
        final Integer x = parseCoordinate(parts[0]);
        final Integer z = parseCoordinate(parts[parts.length - 1]);
        final Integer y = parts.length == 3 ? parseCoordinate(parts[1]) : null;
        if (x == null || z == null || parts.length == 3 && y == null) {
            return null;
        }
        return new Target(x, z, y == null ? OptionalInt.empty() : OptionalInt.of(y));
    }

    /** Prefill shown when the inline editor opens at the current view center. */
    public static String formatTarget(final int blockX, final int blockZ) {
        return blockX + ", " + blockZ;
    }
}
