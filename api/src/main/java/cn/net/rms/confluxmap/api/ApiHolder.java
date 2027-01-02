package cn.net.rms.confluxmap.api;

import java.util.Objects;
import java.util.Optional;

/**
 * Package-private holder backing {@link ConfluxMapApi#instance()} and factory for
 * mod-created mutable event payloads.
 */
final class ApiHolder {
    private static volatile ConfluxMapApi instance;

    private ApiHolder() {
    }

    static Optional<ConfluxMapApi> get() {
        return Optional.ofNullable(instance);
    }

    static Runnable install(final ConfluxMapApi api) {
        Objects.requireNonNull(api, "api");
        synchronized (ApiHolder.class) {
            if (instance != null) {
                throw new IllegalStateException("ConfluxMapApi is already installed");
            }
            instance = api;
        }
        return () -> {
            synchronized (ApiHolder.class) {
                if (instance == api) {
                    instance = null;
                }
            }
        };
    }

    static ConfluxMapEvents.WaypointListOpening newWaypointListOpening(
        final boolean openedFromHotkey,
        final boolean sharedWaypointsEnabled
    ) {
        return new ConfluxMapEvents.WaypointListOpening(openedFromHotkey, sharedWaypointsEnabled);
    }

    static ConfluxMapEvents.TeleportLandingResolve newTeleportLandingResolve(
        final int blockX,
        final int blockZ,
        final String dimensionId,
        final boolean voidColumn
    ) {
        return new ConfluxMapEvents.TeleportLandingResolve(blockX, blockZ, dimensionId, voidColumn);
    }
}
