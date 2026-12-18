package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class DeleteConfirmationGuardTest {
    private static final int KEY_3 = '3';

    @Test
    void heldKeyRepeatDoesNotConfirmUntilKeyIsReleased() {
        final DeleteConfirmationGuard guard = new DeleteConfirmationGuard();

        assertFalse(guard.tryConfirm(KEY_3), "first press only arms confirmation");
        assertTrue(guard.isPending());

        assertFalse(guard.tryConfirm(KEY_3), "OS key repeat while held must not confirm delete");
        assertFalse(guard.tryConfirm(KEY_3), "subsequent key repeats must stay blocked");
        assertTrue(guard.isPending());

        guard.onKeyReleased(KEY_3);
        assertTrue(guard.isPending(), "releasing the key keeps confirmation armed without deleting");

        assertTrue(guard.tryConfirm(KEY_3), "a distinct second press after release confirms delete");
        assertFalse(guard.isPending());
    }

    @Test
    void mouseClickConfirmationDoesNotRequireKeyRelease() {
        final DeleteConfirmationGuard guard = new DeleteConfirmationGuard();

        assertFalse(guard.tryConfirm(null));
        assertTrue(guard.isPending());
        assertTrue(guard.tryConfirm(null));
        assertFalse(guard.isPending());

        assertFalse(guard.tryConfirm(KEY_3));
        assertTrue(guard.tryConfirm(null), "clicking the confirm button after arming by hotkey confirms");
        assertFalse(guard.isPending());
    }

    @Test
    void resetClearsPendingAndHeldKeyOnDismissOrFocusLoss() {
        final DeleteConfirmationGuard guard = new DeleteConfirmationGuard();

        assertFalse(guard.tryConfirm(KEY_3));
        assertTrue(guard.isPending());

        guard.reset();
        assertFalse(guard.isPending());
        assertFalse(guard.tryConfirm(KEY_3), "after reset, the next press must arm again instead of deleting");
        assertTrue(guard.isPending());
    }
}
