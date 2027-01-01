package cn.net.rms.confluxmap.mc.ui.screen;

import static cn.net.rms.confluxmap.mc.input.KeybindAction.*;

import cn.net.rms.confluxmap.compat.Keys;
import cn.net.rms.confluxmap.mc.input.KeybindAction;
import java.util.EnumMap;
import java.util.function.Predicate;

/** Held keys belong to one fullscreen view, never to the gameplay input loop. */
final class MapKeyboard {
    private static final double PIXELS_PER_SECOND = 240;
    private static final double ZOOM_STEPS_PER_SECOND = 6;
    private static final long SHIFT_GRACE_NS = 150_000_000L;
    private final EnumMap<KeybindAction, Integer> held = new EnumMap<>(KeybindAction.class);
    private boolean dimensionHeld;
    private int dimensionKey = Keys.UNKNOWN;
    private long lastFrame;
    private long shiftStart;
    private boolean shiftSuppressed;

    static int nextIndex(final int current, final int count, final boolean reverse) {
        if (count <= 0) return -1;
        if (current < 0) return reverse ? count - 1 : 0;
        return Math.floorMod(current + (reverse ? -1 : 1), count);
    }

    /** Whether any directional pan key is currently held. */
    boolean panHeld() {
        return held.containsKey(MAP_UP) || held.containsKey(MAP_DOWN)
            || held.containsKey(MAP_LEFT) || held.containsKey(MAP_RIGHT);
    }

    boolean press(final KeybindAction action, final int key, final long now) {
        if (action == MAP_DIMENSION) {
            if (dimensionHeld) return false;
            dimensionHeld = true;
            dimensionKey = key;
            return true;
        }
        if (action == MAP_ZOOM_IN && isShift(key) && shiftSuppressed) {
            return false;
        }
        if (held.putIfAbsent(action, key) != null) return false;
        if (action == MAP_ZOOM_IN && isShift(key)) shiftStart = now;
        if (held.size() == 1) lastFrame = now;
        return true;
    }

    void cancelShift(final boolean shiftHeld) {
        final Integer zoomKey = held.get(MAP_ZOOM_IN);
        final boolean zoomUsesShift = zoomKey != null && isShift(zoomKey);
        if (zoomUsesShift) {
            held.remove(MAP_ZOOM_IN);
        }
        if (shiftHeld || zoomUsesShift) {
            shiftSuppressed = true;
        }
    }

    void cancelMatching(final Predicate<KeybindAction> matches) {
        final Integer zoomKey = held.get(MAP_ZOOM_IN);
        if (zoomKey != null && isShift(zoomKey) && matches.test(MAP_ZOOM_IN)) {
            shiftSuppressed = true;
        }
        held.keySet().removeIf(matches);
    }

    boolean release(final int key, final Predicate<KeybindAction> chordContainsKey) {
        boolean changed = false;
        if (isShift(key)) {
            shiftSuppressed = false;
        }
        if (dimensionHeld && (dimensionKey == key || chordContainsKey.test(MAP_DIMENSION))) {
            dimensionHeld = false;
            dimensionKey = Keys.UNKNOWN;
            changed = true;
        }
        if (held.entrySet().removeIf(entry -> entry.getValue() == key || chordContainsKey.test(entry.getKey()))) {
            changed = true;
        }
        return changed;
    }

    /** Stops active motion during temporary UI popups while preserving Shift suppression until release. */
    void clearMotion() {
        held.clear();
        dimensionHeld = false;
        dimensionKey = Keys.UNKNOWN;
    }

    void reset() {
        clearMotion();
        shiftSuppressed = false;
    }

    record Motion(double x, double z, double zoomSteps) {}

    Motion advance(final long now) {
        if (held.isEmpty()) return null;
        final double seconds = Math.max(0.0, Math.min(0.05, (now - lastFrame) * 1e-9));
        lastFrame = now;
        final int dx = down(MAP_RIGHT, now) - down(MAP_LEFT, now);
        final int dz = down(MAP_DOWN, now) - down(MAP_UP, now);
        final int zoom = down(MAP_ZOOM_OUT, now) - down(MAP_ZOOM_IN, now);
        if (dx == 0 && dz == 0 && zoom == 0) return null;
        final double distance = seconds * PIXELS_PER_SECOND / Math.max(1, Math.hypot(dx, dz));
        return new Motion(dx * distance, dz * distance, zoom * seconds * ZOOM_STEPS_PER_SECOND);
    }

    private int down(final KeybindAction action, final long now) {
        final Integer key = held.get(action);
        if (key == null) return 0;
        // Leave time to recognize Shift+Tab before zooming.
        if (action == MAP_ZOOM_IN && isShift(key) && now - shiftStart < SHIFT_GRACE_NS) return 0;
        return 1;
    }

    private static boolean isShift(final int key) {
        return key == Keys.LEFT_SHIFT || key == Keys.RIGHT_SHIFT;
    }
}
