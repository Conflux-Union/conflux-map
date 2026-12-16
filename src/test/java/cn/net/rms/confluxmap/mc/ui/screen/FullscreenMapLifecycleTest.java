package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicInteger;
import cn.net.rms.confluxmap.compat.Texts;
import net.minecraft.client.gui.screen.Screen;
import java.lang.reflect.Field;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class FullscreenMapLifecycleTest {
    private sun.misc.Unsafe unsafe;

    @BeforeEach
    void setUp() throws Exception {
        final Field field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        field.setAccessible(true);
        unsafe = (sun.misc.Unsafe) field.get(null);
    }

    @AfterEach
    void tearDown() {
        MapChildLifecycle.validateScreen(null);
    }

    @Test
    void nestedChildAndVanillaKeybindRoundTripsKeepMapOwned() throws Exception {
        final Screen map = screen();
        final Screen settings = screen();
        final Screen keybinds = screen();
        final AtomicInteger released = new AtomicInteger();
        MapChildLifecycle.mapShown(map, released::incrementAndGet);

        MapChildLifecycle.prepareChild(map, settings);
        MapChildLifecycle.screenChanged(settings);
        MapChildLifecycle.validateScreen(settings);
        MapChildLifecycle.prepareChild(settings, keybinds);
        MapChildLifecycle.screenChanged(keybinds);
        MapChildLifecycle.validateScreen(keybinds);
        MapChildLifecycle.screenChanged(settings);
        MapChildLifecycle.validateScreen(settings);
        MapChildLifecycle.screenChanged(map);
        MapChildLifecycle.mapShown(map, released::incrementAndGet);
        MapChildLifecycle.validateScreen(map);

        assertEquals(0, released.get(), "normal nested returns must not release archive state");
    }

    @Test
    void unmarkedScreenSwitchReleasesMapImmediately() throws Exception {
        final Screen map = screen();
        final Screen child = screen();
        final Screen unmarked = screen();
        final AtomicInteger released = new AtomicInteger();
        MapChildLifecycle.mapShown(map, released::incrementAndGet);
        MapChildLifecycle.prepareChild(map, child);
        MapChildLifecycle.screenChanged(child);

        // An unrelated screen opened via MinecraftAccess.setScreen without explicit prepareChild
        // must release the map instead of being implicitly adopted.
        MapChildLifecycle.screenChanged(unmarked);
        MapChildLifecycle.validateScreen(unmarked);

        assertEquals(1, released.get(), "unmarked screen transition must release map once");
    }

    @Test
    void prepareChildFromUnownedParentDoesNotAdoptTarget() throws Exception {
        final Screen map = screen();
        final Screen unownedParent = screen();
        final Screen target = screen();
        final AtomicInteger released = new AtomicInteger();
        MapChildLifecycle.mapShown(map, released::incrementAndGet);

        MapChildLifecycle.prepareChild(unownedParent, target);
        MapChildLifecycle.screenChanged(target);

        assertEquals(1, released.get(), "only the active map or its owned children may adopt descendants");
    }

    @Test
    void externalReplacementAtAnyDepthReleasesExactlyOnce() throws Exception {
        final Screen map = screen();
        final Screen child = screen();
        final Screen grandchild = screen();
        final Screen external = screen();
        final AtomicInteger released = new AtomicInteger();
        MapChildLifecycle.mapShown(map, released::incrementAndGet);
        MapChildLifecycle.prepareChild(map, child);
        MapChildLifecycle.screenChanged(child);
        MapChildLifecycle.prepareChild(map, grandchild);
        MapChildLifecycle.screenChanged(grandchild);

        MapChildLifecycle.validateScreen(external);
        MapChildLifecycle.validateScreen(external);
        MapChildLifecycle.screenChanged(null);

        assertEquals(1, released.get());
    }

    @Test
    void directCloseAndSessionDisconnectDoNotDoubleRelease() throws Exception {
        final Screen map = screen();
        final AtomicInteger released = new AtomicInteger();
        MapChildLifecycle.mapShown(map, released::incrementAndGet);
        MapChildLifecycle.mapClosed(map);
        MapChildLifecycle.validateScreen(null);
        MapChildLifecycle.screenChanged(null);
        assertEquals(0, released.get(), "normal map close owns its own final release");

        MapChildLifecycle.mapShown(map, released::incrementAndGet);
        MapChildLifecycle.validateScreen(null);
        MapChildLifecycle.validateScreen(null);
        assertEquals(1, released.get(), "disconnect releases the map once");
    }

    private Screen screen() throws Exception {
        return (Screen) unsafe.allocateInstance(TestScreen.class);
    }

    private static final class TestScreen extends Screen {
        TestScreen(final net.minecraft.text.Text title) {
            super(title);
        }
    }
}
