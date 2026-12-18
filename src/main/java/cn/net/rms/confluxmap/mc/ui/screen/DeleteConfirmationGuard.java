package cn.net.rms.confluxmap.mc.ui.screen;

/**
 * Two-step delete confirmation state shared by fullscreen and split-map location menus.
 * When armed via keyboard hotkey, OS key-repeat events for the same physical key are ignored
 * until that key is released; mouse clicks and a distinct second press confirm normally.
 */
final class DeleteConfirmationGuard {
    private static final int NO_KEY = Integer.MIN_VALUE;

    private boolean pending;
    private int heldArmingKey = NO_KEY;

    boolean isPending() {
        return pending;
    }

    /**
     * Records one delete attempt.
     *
     * @param keyCode the physical key code when triggered by a keyboard hotkey, or {@code null} for pointer clicks
     * @return {@code true} only when confirmation is complete and the caller should perform the delete
     */
    boolean tryConfirm(final Integer keyCode) {
        if (!pending) {
            pending = true;
            heldArmingKey = keyCode == null ? NO_KEY : keyCode;
            return false;
        }
        if (keyCode != null && keyCode == heldArmingKey) {
            // Same physical key is still held down (OS key repeat): do not confirm yet.
            return false;
        }
        reset();
        return true;
    }

    void onKeyReleased(final int keyCode) {
        if (heldArmingKey == keyCode) {
            heldArmingKey = NO_KEY;
        }
    }

    void reset() {
        pending = false;
        heldArmingKey = NO_KEY;
    }
}
