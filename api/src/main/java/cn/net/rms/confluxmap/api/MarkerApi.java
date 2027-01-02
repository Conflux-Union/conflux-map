package cn.net.rms.confluxmap.api;

import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * Registration of third-party map markers. A provider is polled on the client main
 * thread roughly every half second; whatever it returns replaces its previous markers
 * on the minimap and the fullscreen map. Providers must answer quickly and must not
 * throw - a failing provider is skipped for that sampling round and logged by the mod.
 */
@ApiStatus.Experimental
public interface MarkerApi {
    /**
     * Registers a provider under {@code ownerId} (your mod id, or a sub-namespace such as
     * {@code "mymod:claims"}). Each marker's render identity is keyed by
     * {@code (ownerId, dimensionId, id)}, so different providers never collide even when
     * they emit the same marker id in the same dimension.
     *
     * <p>Only one active provider may be registered per {@code ownerId} at a time;
     * registering a duplicate active {@code ownerId} throws {@link IllegalStateException}.
     * Closing the returned handle unregisters the provider, removes its markers, and
     * releases {@code ownerId} for re-registration.
     *
     * @throws IllegalArgumentException if {@code ownerId} is {@code null} or blank, or
     *                                  {@code provider} is {@code null}
     * @throws IllegalStateException    if an active provider is already registered for
     *                                  {@code ownerId}
     */
    EventRegistration registerProvider(String ownerId, CustomMarkerProvider provider);

    /** Current merged immutable snapshot of every registered provider; safe from any thread. */
    List<ApiMarker> markers();

    /** Source of data-driven markers. */
    @FunctionalInterface
    interface CustomMarkerProvider {
        Collection<ApiMarker> markers();
    }

    /**
     * One marker on the map surfaces. Rendered with the mod's waypoint marker visuals:
     * when {@code iconKey} resolves to an image registered via {@link IconApi} under the
     * same {@code ownerId}, that image is drawn; otherwise a plate in {@code colorArgb}
     * with the item icon of {@code iconItemId} when set (else the first character of
     * {@code label}, or {@code "?"} when {@code label} is null or blank), drawn on top
     * of waypoints.
     *
     * @param id          stable non-null identifier of the marker within its provider;
     *                    blank ids are skipped during sampling
     * @param dimensionId non-null dimension resource id such as
     *                    {@code "minecraft:overworld"}; blank dimension ids are skipped
     *                    during sampling
     * @param label       optional display label; {@code null} or blank renders as {@code "?"}
     * @param iconItemId  optional item resource id such as {@code "minecraft:redstone"};
     *                    {@code null} or blank falls back to the first character of
     *                    {@code label} (or {@code "?"})
     * @param priority    markers with higher priority draw above lower ones
     * @param iconKey     optional key registered via {@link IconApi} under the same
     *                    {@code ownerId}; takes precedence over {@code iconItemId} when present
     */
    record ApiMarker(
        String id,
        String dimensionId,
        double x,
        double y,
        double z,
        @Nullable String label,
        int colorArgb,
        @Nullable String iconItemId,
        boolean showOnMinimap,
        boolean showOnFullscreen,
        int priority,
        @Nullable String iconKey
    ) {
        public ApiMarker {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(dimensionId, "dimensionId");
        }

        /** Backwards-compatible constructor for markers without a custom image icon key. */
        public ApiMarker(
            final String id,
            final String dimensionId,
            final double x,
            final double y,
            final double z,
            @Nullable final String label,
            final int colorArgb,
            @Nullable final String iconItemId,
            final boolean showOnMinimap,
            final boolean showOnFullscreen,
            final int priority
        ) {
            this(
                id, dimensionId, x, y, z, label, colorArgb, iconItemId,
                showOnMinimap, showOnFullscreen, priority, null
            );
        }
    }
}
