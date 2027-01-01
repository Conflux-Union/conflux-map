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

    /** Carries a waypoint coordinate only when the player changed it from the prefilled target. */
    static String coordinateToTravel(
        final String waypointValue,
        final String initialWaypointValue,
        final String currentTravelValue
    ) {
        if (waypointValue == null || waypointValue.isBlank()) {
            return currentTravelValue;
        }
        final String trimmed = waypointValue.strip();
        return trimmed.equals(initialWaypointValue) ? currentTravelValue : trimmed;
    }

    /**
     * Carries a travel-node coordinate back only when it changed and is a finite number the
     * waypoint form accepts.
     */
    static String coordinateToWaypoint(
        final String travelValue,
        final String initialTravelValue,
        final String currentWaypointValue
    ) {
        if (travelValue == null || travelValue.isBlank()) {
            return currentWaypointValue;
        }
        final String trimmed = travelValue.strip();
        if (trimmed.equals(initialTravelValue)) {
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
