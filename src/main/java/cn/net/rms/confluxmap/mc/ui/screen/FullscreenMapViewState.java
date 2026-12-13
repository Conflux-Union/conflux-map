package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.core.loadstate.FullscreenDisplayMode;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Remembers the {@link FullscreenMapScreen}'s view and zoom in each dimension for the
 * lifetime of one play session. The center always comes from the current player
 * when a new map screen opens. Pure UI state (no disk persistence, no MC types) -
 * deliberately not core/ only because it's owned by the composition root alongside
 * the other mc/ services, not because it needs to be.
 *
 * <p>Dimension switches rotate the {@link SessionGuard.Session} token but keep the
 * world identity active, so they preserve these scales. A new world identity clears them
 * just like a real session end, via {@link #onSessionChanged}.
 */
public final class FullscreenMapViewState {
    /** Blocks-per-pixel scale, per the fullscreen map's continuous zoom (see FullscreenMapScreen). */
    public record View(double centerX, double centerZ, double scale) {
    }

    record Display(FullscreenDisplayMode flatMode, boolean relief, double reliefScale) {}

    private final Map<DimensionId, Double> scalePerDimension = new HashMap<>();
    private final Map<DimensionId, Display> displays = new HashMap<>();
    private WorldIdentity currentWorld;

    public View viewForOpening(
        final DimensionId dimension,
        final double playerX,
        final double playerZ,
        final double defaultScale
    ) {
        return new View(
            playerX,
            playerZ,
            scalePerDimension.getOrDefault(dimension, defaultScale)
        );
    }

    public void rememberScale(final DimensionId dimension, final double scale) {
        scalePerDimension.put(dimension, scale);
    }

    Display display(DimensionId dimension, FullscreenDisplayMode defaultMode, boolean defaultRelief) {
        return displays.getOrDefault(dimension, new Display(defaultMode, defaultRelief, 1.0));
    }

    void rememberDisplay(DimensionId dimension, Display display) {
        displays.put(dimension, display);
    }

    public boolean minimapRelief(DimensionId dimension, boolean follow, boolean independent, boolean defaultRelief) {
        if (!follow) return independent;
        Display display = displays.get(dimension);
        return display == null ? defaultRelief : display.relief();
    }

    /** Session listener: keep view choices across dimensions, never across world identities. */
    public void onSessionChanged(final SessionGuard.Session session) {
        if (!session.active() || !Objects.equals(currentWorld, session.world())) {
            scalePerDimension.clear();
            displays.clear();
            currentWorld = session.active() ? session.world() : null;
        }
    }
}
