package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import java.lang.reflect.Field;
import org.junit.jupiter.api.Test;

final class MapDimensionCaptureBehaviorTest {
    @Test
    void cancellingCaptureLeavesTheSavedBindingUntouched() throws Exception {
        final Field unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        final sun.misc.Unsafe unsafe = (sun.misc.Unsafe) unsafeField.get(null);
        final ConfigScreen screen = (ConfigScreen) unsafe.allocateInstance(ConfigScreen.class);
        final ConfluxConfig config = new ConfluxConfig();
        config.mapDimensionKey = "scancode.66";
        final Field configField = ConfigScreen.class.getDeclaredField("config");
        configField.setAccessible(true);
        configField.set(screen, config);
        final Field capturing = ConfigScreen.class.getDeclaredField("capturingMapDimensionKey");
        capturing.setAccessible(true);
        capturing.setBoolean(screen, true);

        assertTrue(screen.capturingMapDimensionKey());
        screen.cancelMapDimensionKeyCapture();
        assertFalse(screen.capturingMapDimensionKey());
        assertEquals("scancode.66", config.mapDimensionKey);
    }
}
