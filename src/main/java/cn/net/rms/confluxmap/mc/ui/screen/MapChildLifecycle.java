package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.compat.MinecraftAccess;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;

/**
 * One lifecycle owner for every screen opened from or below a fullscreen map. The map stays
 * attached while a tracked child (or a nested child) is open, and is released exactly once if
 * an external screen switch or disconnect replaces the whole subtree without returning to it.
 */
final class MapChildLifecycle {
    private static final Object LOCK = new Object();
    private static final Set<FullscreenMapScreen> ACTIVE =
        Collections.newSetFromMap(new WeakHashMap<>());
    private static final Map<Screen, FullscreenMapScreen> OWNERS = new WeakHashMap<>();
    private static Screen lastScreen;
    private static boolean installed;

    private MapChildLifecycle() {
    }

    static void install() {
        if (installed) {
            return;
        }
        installed = true;
        MinecraftAccess.setScreenObserver(MapChildLifecycle::onScreenSet);
        ClientTickEvents.END_CLIENT_TICK.register(MapChildLifecycle::watch);
    }

    /** The map became visible (first open, resize, or return from a child). */
    static void mapShown(final FullscreenMapScreen map) {
        install();
        synchronized (LOCK) {
            ACTIVE.add(map);
            OWNERS.remove(map);
            lastScreen = map;
        }
    }

    /** A child was opened directly through {@link FullscreenMapScreen#openChildScreen}. */
    static void prepareChild(final FullscreenMapScreen map, final Screen child) {
        install();
        synchronized (LOCK) {
            ACTIVE.add(map);
            OWNERS.put(child, map);
        }
    }

    /** Normal close or external cleanup: stop watching this map. */
    static void mapClosed(final FullscreenMapScreen map) {
        synchronized (LOCK) {
            ACTIVE.remove(map);
            OWNERS.entrySet().removeIf(entry -> entry.getValue() == map);
            if (lastScreen == map || OWNERS.get(lastScreen) == map) {
                lastScreen = null;
            }
        }
    }

    private static void onScreenSet(final Screen target) {
        FullscreenMapScreen release = null;
        synchronized (LOCK) {
            final Screen previous = lastScreen;
            final FullscreenMapScreen owner = previous instanceof FullscreenMapScreen map
                ? map
                : previous == null ? null : OWNERS.get(previous);
            if (target instanceof FullscreenMapScreen next) {
                if (owner != null && owner != next && ACTIVE.remove(owner)) {
                    OWNERS.entrySet().removeIf(entry -> entry.getValue() == owner);
                    release = owner;
                }
                OWNERS.remove(next);
            } else if (owner != null && ACTIVE.contains(owner)) {
                if (target != null && isMapDescendant(target)) {
                    OWNERS.put(target, owner);
                } else if (target != null || previous != null) {
                    // A non-Conflux screen (other mod / vanilla) or closing to the world replaces
                    // the whole map subtree without returning to the map.
                    ACTIVE.remove(owner);
                    OWNERS.entrySet().removeIf(entry -> entry.getValue() == owner);
                    release = owner;
                }
            }
            lastScreen = target;
        }
        if (release != null) {
            release.releaseFromExternalClose();
        }
    }

    private static boolean isMapDescendant(final Screen screen) {
        return screen instanceof ConfluxScreen;
    }

    private static void watch(final MinecraftClient client) {
        if (!installed) {
            return;
        }
        final Screen current = MinecraftAccess.screen(client);
        final List<FullscreenMapScreen> release = new ArrayList<>();
        synchronized (LOCK) {
            if (ACTIVE.isEmpty()) {
                lastScreen = current;
                return;
            }
            for (final FullscreenMapScreen map : new ArrayList<>(ACTIVE)) {
                if (current == map) {
                    lastScreen = map;
                    continue;
                }
                if (current != null && OWNERS.get(current) == map) {
                    lastScreen = current;
                    continue;
                }
                ACTIVE.remove(map);
                OWNERS.entrySet().removeIf(entry -> entry.getValue() == map);
                release.add(map);
            }
            if (!release.isEmpty()) {
                lastScreen = current;
            } else if (current != null && (lastScreen == mapOwnerOf(current) || OWNERS.containsKey(current))) {
                lastScreen = current;
            }
        }
        for (final FullscreenMapScreen map : release) {
            map.releaseFromExternalClose();
        }
    }

    private static FullscreenMapScreen mapOwnerOf(final Screen screen) {
        return screen == null ? null : OWNERS.get(screen);
    }
}
