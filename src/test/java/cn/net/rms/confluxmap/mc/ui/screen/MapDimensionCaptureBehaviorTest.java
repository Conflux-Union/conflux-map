package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import org.junit.jupiter.api.Test;

final class MapDimensionCaptureBehaviorTest {
    @Test
    void cancellingCaptureLeavesTheSavedBindingUntouched() throws Exception {
        final Field unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        final sun.misc.Unsafe unsafe = (sun.misc.Unsafe) unsafeField.get(null);
        final ConfigScreen screen = (ConfigScreen) unsafe.allocateInstance(ConfigScreen.class);
        final Field capturing = ConfigScreen.class.getDeclaredField("capturingMapDimensionKey");
        capturing.setAccessible(true);
        capturing.setBoolean(screen, true);

        assertTrue(screen.capturingMapDimensionKey());
        screen.cancelMapDimensionKeyCapture();
        assertFalse(screen.capturingMapDimensionKey());
    }
}
