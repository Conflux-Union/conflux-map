package cn.net.rms.confluxmap.api;

import cn.net.rms.confluxmap.core.api.ConfluxMapApiImpl;
import java.util.Objects;

/**
 * Mod-internal bridge into package-private {@link ApiHolder}. Lives in {@code :common},
 * never in the published {@code :api} artifact; guarded by caller checks so third-party
 * code cannot install a replacement instance or forge mutable event payloads.
 */
@ApiStatus.Internal
public final class ConfluxMapApiBridge {
    private static final StackWalker STACK_WALKER = StackWalker.getInstance(
        StackWalker.Option.RETAIN_CLASS_REFERENCE
    );

    private ConfluxMapApiBridge() {
    }

    public static Runnable install(final ConfluxMapApiImpl api) {
        requireCoreCaller(STACK_WALKER.getCallerClass());
        return ApiHolder.install(Objects.requireNonNull(api, "api"));
    }

    public static ConfluxMapEvents.WaypointListOpening newWaypointListOpening(
        final boolean openedFromHotkey,
        final boolean sharedWaypointsEnabled
    ) {
        requireCoreCaller(STACK_WALKER.getCallerClass());
        return ApiHolder.newWaypointListOpening(openedFromHotkey, sharedWaypointsEnabled);
    }

    public static ConfluxMapEvents.TeleportLandingResolve newTeleportLandingResolve(
        final int blockX,
        final int blockZ,
        final String dimensionId,
        final boolean voidColumn
    ) {
        requireCoreCaller(STACK_WALKER.getCallerClass());
        return ApiHolder.newTeleportLandingResolve(blockX, blockZ, dimensionId, voidColumn);
    }

    private static void requireCoreCaller(final Class<?> caller) {
        if (caller != ConfluxMapApiImpl.class) {
            throw new SecurityException("ConfluxMapApiBridge is internal to ConfluxMapApiImpl");
        }
    }
}
