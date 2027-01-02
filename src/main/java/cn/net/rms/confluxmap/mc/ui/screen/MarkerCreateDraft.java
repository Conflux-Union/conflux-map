package cn.net.rms.confluxmap.mc.ui.screen;

/**
 * Shared-field carry rules for the unified location creation modal: switching between the
 * Waypoint and Travel Node tabs keeps the name and coordinates the player already typed.
 */
final class MarkerCreateDraft {
    private MarkerCreateDraft() {
    }

    /** Tab captions follow the existing config/list tab convention: the active tab is bracketed. */
    static String tabLabel(final String localizedLabel, final boolean selected) {
        return selected ? "[" + localizedLabel + "]" : localizedLabel;
    }

    /** Waypoint name carried into the Travel Node tab, or the travel draft's existing/default name. */
    static String nameToTravel(
        final String waypointName,
        final String currentTravelName,
        final String defaultTravelName
    ) {
        if (waypointName != null && !waypointName.isBlank()) {
            return waypointName;
        }
        if (currentTravelName != null && !currentTravelName.isBlank()) {
            return currentTravelName;
        }
        return defaultTravelName;
    }

    /** Travel name carried back to the Waypoint tab unless it is only the auto-filled type label. */
    static String nameToWaypoint(
        final String travelName,
        final String currentWaypointName,
        final String autoTravelName
    ) {
        final String waypointName = currentWaypointName == null ? "" : currentWaypointName;
        if (travelName == null || travelName.isBlank() || travelName.equals(autoTravelName)) {
            return waypointName;
        }
        return travelName;
    }

    private static final int WORLD_LIMIT = 30_000_000;

    /** Parses an integer block coordinate within the Minecraft world border, or returns null. */
    static Integer parseCoordinate(final String text) {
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
     * Carries a waypoint coordinate only when the player changed it from the last synced value,
     * converting valid decimal coordinates to floored block integers so the integer Travel Node
     * form accepts them immediately.
     */
    static String coordinateToTravel(
        final String waypointValue,
        final String lastWaypointValue,
        final String currentTravelValue
    ) {
        if (waypointValue == null || waypointValue.isBlank()) {
            return currentTravelValue;
        }
        final String trimmed = waypointValue.strip();
        if (trimmed.equals(lastWaypointValue)) {
            return currentTravelValue;
        }
        final Integer exact = parseCoordinate(trimmed);
        if (exact != null) {
            return Integer.toString(exact);
        }
        try {
            final double parsed = Double.parseDouble(trimmed);
            if (!Double.isFinite(parsed)) {
                return currentTravelValue;
            }
            final double floored = Math.floor(parsed);
            if (floored < -WORLD_LIMIT || floored > WORLD_LIMIT) {
                return currentTravelValue;
            }
            return Integer.toString((int) floored);
        } catch (final NumberFormatException invalid) {
            return currentTravelValue;
        }
    }

    /**
     * Carries a travel-node coordinate back only when it changed from the last synced value and
     * is a finite number the waypoint form accepts.
     */
    static String coordinateToWaypoint(
        final String travelValue,
        final String lastTravelValue,
        final String currentWaypointValue
    ) {
        if (travelValue == null || travelValue.isBlank()) {
            return currentWaypointValue;
        }
        final String trimmed = travelValue.strip();
        if (trimmed.equals(lastTravelValue)) {
            return currentWaypointValue;
        }
        return isFiniteNumber(trimmed) ? trimmed : currentWaypointValue;
    }

    static boolean isFiniteNumber(final String value) {
        if (value == null) {
            return false;
        }
        try {
            return Double.isFinite(Double.parseDouble(value.trim()));
        } catch (final NumberFormatException invalid) {
            return false;
        }
    }
}
