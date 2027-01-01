package cn.net.rms.confluxmap.core.navigation;

import java.util.List;
import java.util.Objects;

/**
 * Magnetic waypoint snapping for the fullscreen map's keyboard pan.
 *
 * <p>The navigator works purely in screen and world coordinates: callers feed the visible
 * waypoint candidates projected for the frame and the keyboard pan shift applied this frame,
 * then receive the locked waypoint plus the screen-space camera pull that glides it onto the
 * center crosshair. No Minecraft or screen types are referenced, so the candidate selection,
 * hysteresis and break-free rules stay deterministic and unit-testable.
 *
 * <p>Rules:
 * <ul>
 *   <li>Snapping only starts during an actual keyboard pan, and never while Shift is held.</li>
 *   <li>The nearest candidate inside {@link #ACQUIRE_RADIUS_PX} of the center locks; hysteresis
 *       keeps that lock until the target leaves {@link #RELEASE_RADIUS_PX}.</li>
 *   <li>While locked, the camera eases toward the waypoint with an exponential pull, except
 *       while the user is actively panning away from it. Without that pull resistance, holding
 *       WASD smoothly carries the view past the waypoint and releases the lock.</li>
 *   <li>Holding Shift releases immediately and blocks acquisition until Shift is let go.</li>
 * </ul>
 *
 * @param <K> stable waypoint identifier used to retain a lock across frames
 */
public final class WaypointSnapNavigator<K> {
    /** Screen distance from the center crosshair within which a waypoint can be picked up. */
    public static final double ACQUIRE_RADIUS_PX = 24.0;
    /** Screen distance at which an already locked waypoint lets go. */
    public static final double RELEASE_RADIUS_PX = 36.0;
    /** Exponential approach rate of the magnetic pull, per second. */
    public static final double PULL_RATE_PER_SECOND = 12.0;
    /** A frame longer than this is treated as a fresh start rather than a huge pull step. */
    static final double MAX_FRAME_SECONDS = 0.05;
    /** Gaps longer than this mean the next update resumes rather than continues a frame. */
    static final long RESUME_GAP_NANOS = 250_000_000L;
    /** Once this close, the pull lands exactly on the waypoint instead of asymptotically. */
    static final double SETTLE_EPSILON_PX = 0.25;

    /** One visible waypoint candidate for the current frame. */
    public record Candidate<K>(
        K key,
        double screenX,
        double screenY,
        double worldX,
        double worldZ
    ) {
        public Candidate {
            Objects.requireNonNull(key, "key");
            requireFinite(screenX, "screenX");
            requireFinite(screenY, "screenY");
            requireFinite(worldX, "worldX");
            requireFinite(worldZ, "worldZ");
        }
    }

    /**
     * One navigation frame.
     *
     * <p>{@code cameraPanScreenX}/{@code cameraPanScreenY} are the screen-space camera shift
     * already applied this frame by the keyboard pan (positive moves the viewport right/down).
     * Candidate positions are projected after that pan, matching what the frame will render.
     */
    public record Input<K>(
        long nowNanos,
        List<Candidate<K>> candidates,
        double centerScreenX,
        double centerScreenY,
        double cameraPanScreenX,
        double cameraPanScreenY,
        boolean keyboardPanning,
        boolean shiftHeld
    ) {
        public Input {
            Objects.requireNonNull(candidates, "candidates");
            requireFinite(centerScreenX, "centerScreenX");
            requireFinite(centerScreenY, "centerScreenY");
            requireFinite(cameraPanScreenX, "cameraPanScreenX");
            requireFinite(cameraPanScreenY, "cameraPanScreenY");
        }
    }

    /**
     * The locked waypoint and the pull the camera should apply this frame.
     *
     * <p>{@code pullScreenX}/{@code pullScreenY} are camera-center screen deltas: adding the
     * equivalent world delta ({@code projection.screenPanToWorldDelta}) moves the target toward
     * the crosshair without overshooting.
     */
    public record Snap<K>(
        K key,
        double screenX,
        double screenY,
        double worldX,
        double worldZ,
        double distancePx,
        double pullScreenX,
        double pullScreenY
    ) {
    }

    private K lockedKey;
    private long lastUpdateNanos;
    private boolean clockStarted;

    /** Whether a waypoint is currently locked. */
    public boolean snapped() {
        return lockedKey != null;
    }

    /** Identifier of the locked waypoint, or {@code null} when nothing is snapped. */
    public K snappedKey() {
        return lockedKey;
    }

    /** Releases the current lock and resets the pull clock. */
    public void cancel() {
        lockedKey = null;
        clockStarted = false;
    }

    /**
     * Advances the snap state for one frame and returns the locked waypoint, or {@code null}
     * when nothing is snapped.
     */
    public Snap<K> update(final Input<K> input) {
        Objects.requireNonNull(input, "input");
        final long elapsed = input.nowNanos() - lastUpdateNanos;
        final boolean resuming = !clockStarted || elapsed < 0 || elapsed > RESUME_GAP_NANOS;
        lastUpdateNanos = input.nowNanos();
        clockStarted = true;
        final double dt = resuming ? 0.0 : Math.min(MAX_FRAME_SECONDS, elapsed * 1e-9);

        if (lockedKey != null) {
            return updateLocked(input, dt);
        }
        if (!input.keyboardPanning() || input.shiftHeld()) {
            return null;
        }
        // Only an actual pan can pick a target up; cancelled opposite keys or a zoom-only
        // frame leave the crosshair inert.
        if (input.cameraPanScreenX() == 0.0 && input.cameraPanScreenY() == 0.0) {
            return null;
        }

        Candidate<K> best = null;
        double bestDistance = 0.0;
        for (final Candidate<K> candidate : input.candidates()) {
            final double offsetX = candidate.screenX() - input.centerScreenX();
            final double offsetY = candidate.screenY() - input.centerScreenY();
            final double distance = Math.hypot(offsetX, offsetY);
            if (distance > ACQUIRE_RADIUS_PX) {
                continue;
            }
            // Do not latch onto a waypoint the user is actively panning away from.
            if (offsetX * input.cameraPanScreenX() + offsetY * input.cameraPanScreenY() < 0.0) {
                continue;
            }
            if (best == null || distance < bestDistance) {
                best = candidate;
                bestDistance = distance;
            }
        }
        if (best == null) {
            return null;
        }
        lockedKey = best.key();
        return pullSnap(best, input, dt, true);
    }

    private Snap<K> updateLocked(final Input<K> input, final double dt) {
        if (input.shiftHeld()) {
            lockedKey = null;
            return null;
        }
        final Candidate<K> locked = find(input.candidates(), lockedKey);
        if (locked == null) {
            lockedKey = null;
            return null;
        }
        final double offsetX = locked.screenX() - input.centerScreenX();
        final double offsetY = locked.screenY() - input.centerScreenY();
        final double distance = Math.hypot(offsetX, offsetY);
        if (distance > RELEASE_RADIUS_PX) {
            lockedKey = null;
            return null;
        }
        final boolean outward = input.keyboardPanning()
            && offsetX * input.cameraPanScreenX() + offsetY * input.cameraPanScreenY() < 0.0;
        return pullSnap(locked, input, dt, !outward);
    }

    private Snap<K> pullSnap(
        final Candidate<K> locked,
        final Input<K> input,
        final double dt,
        final boolean pullAllowed
    ) {
        final double offsetX = locked.screenX() - input.centerScreenX();
        final double offsetY = locked.screenY() - input.centerScreenY();
        final double distance = Math.hypot(offsetX, offsetY);
        double pullX = 0.0;
        double pullY = 0.0;
        if (pullAllowed) {
            final double factor = pullFactor(distance, dt);
            pullX = offsetX * factor;
            pullY = offsetY * factor;
        }
        return new Snap<>(
            locked.key(),
            locked.screenX(),
            locked.screenY(),
            locked.worldX(),
            locked.worldZ(),
            distance,
            pullX,
            pullY
        );
    }

    private static double pullFactor(final double distance, final double dt) {
        if (distance <= SETTLE_EPSILON_PX) {
            return 1.0;
        }
        if (dt <= 0.0) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, 1.0 - Math.exp(-PULL_RATE_PER_SECOND * dt)));
    }

    private static <K> Candidate<K> find(final List<Candidate<K>> candidates, final K key) {
        for (final Candidate<K> candidate : candidates) {
            if (candidate.key().equals(key)) {
                return candidate;
            }
        }
        return null;
    }

    private static void requireFinite(final double value, final String name) {
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException(name + " must be finite");
        }
    }
}
