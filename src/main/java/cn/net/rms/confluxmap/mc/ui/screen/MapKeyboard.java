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
    private long lastFrame;
    private long shiftStart;

    static int nextIndex(final int current, final int count, final boolean reverse) {
        if (current < 0) return reverse ? count - 1 : 0;
        return Math.floorMod(current + (reverse ? -1 : 1), count);
    }

    boolean press(final KeybindAction action, final int key, final long now) {
        if (held.putIfAbsent(action, key) != null) return false;
        if (key == Keys.LEFT_SHIFT || key == Keys.RIGHT_SHIFT) shiftStart = now;
        if (held.size() == 1) lastFrame = now;
        return true;
    }

    void cancelShift() {
        held.values().removeIf(key -> key == Keys.LEFT_SHIFT || key == Keys.RIGHT_SHIFT);
    }

    boolean release(final int key, final Predicate<KeybindAction> chordContainsKey) {
        return held.entrySet().removeIf(entry -> entry.getValue() == key || chordContainsKey.test(entry.getKey()));
    }

    void reset() {
        held.clear();
    }

    record Motion(double x, double z, double zoomSteps) {}

    Motion advance(final long now) {
        if (held.isEmpty()) return null;
        final double seconds = Math.min(0.05, (now - lastFrame) * 1e-9);
        lastFrame = now;
        final int dx = down(MAP_RIGHT, now) - down(MAP_LEFT, now);
        final int dz = down(MAP_DOWN, now) - down(MAP_UP, now);
        final int zoom = down(MAP_ZOOM_OUT, now) - down(MAP_ZOOM_IN, now);
        final double distance = seconds * PIXELS_PER_SECOND / Math.max(1, Math.hypot(dx, dz));
        return new Motion(dx * distance, dz * distance, zoom * seconds * ZOOM_STEPS_PER_SECOND);
    }

    private int down(final KeybindAction action, final long now) {
        final Integer key = held.get(action);
        if (key == null) return 0;
        // Leave time to recognize Shift+Tab before zooming.
        if ((key == Keys.LEFT_SHIFT || key == Keys.RIGHT_SHIFT) && now - shiftStart < SHIFT_GRACE_NS) return 0;
        return 1;
    }
}
