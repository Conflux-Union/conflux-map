package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.oblique.CardinalYaw;
import cn.net.rms.confluxmap.core.oblique.FreeOrbitCamera;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Remembers the {@link FullscreenMapScreen}'s zoom in each dimension for the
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

    private final Map<DimensionId, Double> scalePerDimension = new HashMap<>();
    private WorldIdentity currentWorld;
    private boolean obliqueMode;
    private CardinalYaw obliqueYaw = CardinalYaw.NORTH;
    private boolean hasSavedOrbit;
    private double orbitYawDeg;
    private double orbitPitchDeg = FreeOrbitCamera.DEFAULT_PITCH_DEG;

    public boolean obliqueMode() {
        return obliqueMode;
    }

    public void rememberObliqueMode(final boolean obliqueMode) {
        this.obliqueMode = obliqueMode;
    }

    public CardinalYaw obliqueYaw() {
        return obliqueYaw;
    }

    public void rememberObliqueYaw(final CardinalYaw obliqueYaw) {
        this.obliqueYaw = obliqueYaw == null ? CardinalYaw.NORTH : obliqueYaw;
    }

    public boolean hasSavedOrbit() {
        return hasSavedOrbit;
    }

    public double orbitYawDeg() {
        return orbitYawDeg;
    }

    public double orbitPitchDeg() {
        return orbitPitchDeg;
    }

    public void rememberOrbit(final double yawDeg, final double pitchDeg) {
        this.orbitYawDeg = FreeOrbitCamera.normalizeYawDeg(yawDeg);
        this.orbitPitchDeg = FreeOrbitCamera.clampPitchDeg(pitchDeg);
        this.hasSavedOrbit = true;
    }

    public void clearSavedOrbit() {
        this.hasSavedOrbit = false;
        this.orbitYawDeg = 0.0;
        this.orbitPitchDeg = FreeOrbitCamera.DEFAULT_PITCH_DEG;
    }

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

    /** Session listener: keep zoom levels and 2.5D mode across dimensions, but never across world identities. */
    public void onSessionChanged(final SessionGuard.Session session) {
        if (!session.active()) {
            scalePerDimension.clear();
            currentWorld = null;
            obliqueMode = false;
            obliqueYaw = CardinalYaw.NORTH;
            clearSavedOrbit();
            return;
        }
        if (!Objects.equals(currentWorld, session.world())) {
            scalePerDimension.clear();
            currentWorld = session.world();
            obliqueMode = false;
            obliqueYaw = CardinalYaw.NORTH;
            clearSavedOrbit();
        }
    }
}
