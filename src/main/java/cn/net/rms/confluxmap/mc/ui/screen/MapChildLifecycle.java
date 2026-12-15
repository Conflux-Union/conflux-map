package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.compat.MinecraftAccess;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;

/**
 * Owns the single active fullscreen-map navigation chain. Child screens remain owned until the
 * map finally releases; an external screen switch releases the map exactly once.
 */
final class MapChildLifecycle {
    private static final Set<Screen> OWNED_SCREENS =
        Collections.newSetFromMap(new WeakHashMap<>());
    private static Screen activeMap;
    private static Runnable releaseMap;
    private static Screen lastScreen;
    private static boolean installed;

    private MapChildLifecycle() {
    }

    static void install() {
        if (installed) {
            return;
        }
        installed = true;
        MinecraftAccess.setScreenObserver(MapChildLifecycle::screenChanged);
        ClientTickEvents.END_CLIENT_TICK.register(MapChildLifecycle::watch);
    }

    /** The map became visible. A different map releases the previous one first. */
    static void mapShown(final Screen map, final Runnable release) {
        install();
        final Runnable previous = activeMap != null && activeMap != map ? clearActive() : null;
        activeMap = map;
        releaseMap = release;
        OWNED_SCREENS.clear();
        lastScreen = map;
        if (previous != null) {
            previous.run();
        }
    }

    /** Registers a child before the screen switch observer sees it. */
    static void prepareChild(final Screen map, final Screen child) {
        install();
        if (activeMap == map) {
            OWNED_SCREENS.add(child);
            lastScreen = child;
        }
    }

    /** Normal close or final external cleanup; clears ownership once the map is really gone. */
    static void mapClosed(final Screen map) {
        if (activeMap != map) {
            return;
        }
        activeMap = null;
        releaseMap = null;
        OWNED_SCREENS.clear();
        lastScreen = null;
    }

    static void screenChanged(final Screen target) {
        final Runnable release;
        if (activeMap == null) {
            lastScreen = target;
            return;
        }
        if (target == activeMap) {
            lastScreen = target;
            return;
        }
        if (target == null) {
            release = clearActive();
            lastScreen = null;
        } else if (target instanceof FullscreenMapScreen && target != activeMap) {
            release = clearActive();
            lastScreen = target;
        } else {
            OWNED_SCREENS.add(target);
            lastScreen = target;
            return;
        }
        if (release != null) {
            release.run();
        }
    }

    private static void watch(final MinecraftClient client) {
        validateScreen(MinecraftAccess.screen(client));
    }

    /** Tick/direct-screen fallback: any unowned current screen releases the map. */
    static void validateScreen(final Screen current) {
        if (activeMap == null) {
            lastScreen = current;
            return;
        }
        if (current == activeMap || current != null && OWNED_SCREENS.contains(current)) {
            lastScreen = current;
            return;
        }
        final Runnable release = clearActive();
        lastScreen = current;
        if (release != null) {
            release.run();
        }
    }

    private static Runnable clearActive() {
        final Runnable release = releaseMap;
        activeMap = null;
        releaseMap = null;
        OWNED_SCREENS.clear();
        return release;
    }
}
