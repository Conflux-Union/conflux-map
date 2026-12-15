package cn.net.rms.confluxmap.mc.input;

import cn.net.rms.confluxmap.compat.Keys;

/** One user action shared by the vanilla and optional MaliLib keybind backends. */
public enum KeybindAction {
    TURN_LEFT("turn_left", "turnLeft", Keys.Q, "Q"),
    TURN_RIGHT("turn_right", "turnRight", Keys.E, "E"),
    TOGGLE_MINIMAP("toggle_minimap", "toggleMinimap", Keys.H, "H"),
    CYCLE_ZOOM("zoom_in", "zoomIn", Keys.RIGHT_BRACKET, "RIGHT_BRACKET"),
    OPEN_MAP("open_map", "openMap", Keys.M, "M"),
    CYCLE_LAYER("cycle_layer", "cycleLayer", Keys.Y, "Y"),
    OPEN_WAYPOINTS("waypoints", "openWaypoints", Keys.U, "U"),
    TEMPORARY_WAYPOINT("temporary_waypoint", "temporaryWaypoint", Keys.UNKNOWN, ""),
    NEW_WAYPOINT("new_waypoint", "newWaypoint", Keys.B, "B"),
    TOGGLE_LOCAL_WAYPOINTS("toggle_local_waypoints", "toggleLocalWaypoints", Keys.J, "J"),
    OPEN_CONFIG("open_config", "openConfig", Keys.COMMA, "COMMA"),
    CYCLE_PREDICTION("cycle_prediction", "cyclePrediction", Keys.P, "P"),
    RELOAD_PREDICTION("reload_prediction", "reloadPrediction", Keys.F9, "F9"),
    MAP_UP("map_up", "mapUp", Keys.W, "W"),
    MAP_DOWN("map_down", "mapDown", Keys.S, "S"),
    MAP_LEFT("map_left", "mapLeft", Keys.A, "A"),
    MAP_RIGHT("map_right", "mapRight", Keys.D, "D"),
    MAP_ZOOM_OUT("map_zoom_out", "mapZoomOut", Keys.SPACE, "SPACE"),
    MAP_ZOOM_IN("map_zoom_in", "mapZoomIn", Keys.LEFT_SHIFT, "LEFT_SHIFT"),
    MAP_DIMENSION("map_dimension", "mapDimension", Keys.R, "R");

    public boolean mapOnly() {
        return switch (this) {
            case MAP_UP, MAP_DOWN, MAP_LEFT, MAP_RIGHT, MAP_ZOOM_OUT, MAP_ZOOM_IN, MAP_DIMENSION,
                TURN_LEFT, TURN_RIGHT -> true;
            default -> false;
        };
    }

    private final String translationSuffix;
    private final String configName;
    private final int vanillaDefaultKey;
    private final String maliLibDefaultKeys;

    KeybindAction(
        final String translationSuffix,
        final String configName,
        final int vanillaDefaultKey,
        final String maliLibDefaultKeys
    ) {
        this.translationSuffix = translationSuffix;
        this.configName = configName;
        this.vanillaDefaultKey = vanillaDefaultKey;
        this.maliLibDefaultKeys = maliLibDefaultKeys;
    }

    boolean acceptsShortcut(boolean inGame, boolean activeMap) {
        return activeMap || (inGame && !mapOnly());
    }

    public String translationKey() {
        return "key.confluxmap." + translationSuffix;
    }

    String configName() {
        return configName;
    }

    int vanillaDefaultKey() {
        return vanillaDefaultKey;
    }

    String maliLibDefaultKeys() {
        return maliLibDefaultKeys;
    }
}
