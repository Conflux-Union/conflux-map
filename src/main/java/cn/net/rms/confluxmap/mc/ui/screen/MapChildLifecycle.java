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
public final class MapChildLifecycle {
    private static final Set<Screen> OWNED_SCREENS =
        Collections.newSetFromMap(new WeakHashMap<>());
    private static Screen activeMap;
    private static Runnable releaseMap;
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
        if (previous != null) {
            previous.run();
        }
    }

    /** Explicitly marks a child screen as owned when opened from the active map or an owned child. */
    public static void prepareChild(final Screen parent, final Screen child) {
        install();
        if (parent != null && child != null && isOwned(parent) && child != activeMap) {
            OWNED_SCREENS.add(child);
        }
    }

    /** Marks {@code child} as owned by {@code parent}'s active map chain and switches to it. */
    public static void openChild(final MinecraftClient client, final Screen parent, final Screen child) {
        prepareChild(parent, child);
        MinecraftAccess.setScreen(client, child);
    }

    /** Normal close or final external cleanup; clears ownership once the map is really gone. */
    static void mapClosed(final Screen map) {
        if (activeMap != map) {
            return;
        }
        activeMap = null;
        releaseMap = null;
        OWNED_SCREENS.clear();
    }

    static void screenChanged(final Screen target) {
        validateScreen(target);
    }

    private static void watch(final MinecraftClient client) {
        validateScreen(MinecraftAccess.screen(client));
    }

    /** Tick/direct-screen fallback: any unowned current screen releases the map. */
    static void validateScreen(final Screen current) {
        if (activeMap == null) {
            return;
        }
        if (current != null && isOwned(current)) {
            return;
        }
        final Runnable release = clearActive();
        if (release != null) {
            release.run();
        }
    }

    private static boolean isOwned(final Screen screen) {
        return screen == activeMap || OWNED_SCREENS.contains(screen);
    }

    private static Runnable clearActive() {
        final Runnable release = releaseMap;
        activeMap = null;
        releaseMap = null;
        OWNED_SCREENS.clear();
        return release;
    }
}
