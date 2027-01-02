package cn.net.rms.confluxmap.api;

import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * Push-based dynamic position sources (such as remote players synced from a web map).
 *
 * <p>Unlike {@link MarkerApi}, which polls providers on a fixed tick interval, a
 * {@link PositionSource} lets an integration push position batches from any thread as
 * soon as updates arrive. Consecutive updates for the same {@code (ownerId, id)} within
 * the same dimension are linearly interpolated between frames on both the minimap and
 * the fullscreen map.
 */
@ApiStatus.Experimental
public interface PositionApi {
    /**
     * Registers a push-based position source under {@code ownerId}. Only one active
     * source may be registered per {@code ownerId} at a time; closing the returned
     * {@link PositionSource} removes all of its positions and releases {@code ownerId}.
     *
     * @throws IllegalArgumentException if {@code ownerId} is {@code null} or blank
     * @throws IllegalStateException    if an active source is already registered for
     *                                  {@code ownerId}
     */
    PositionSource registerSource(String ownerId);

    /** Current latest (uninterpolated) immutable snapshot across all sources; safe from any thread. */
    List<ApiPosition> positions();

    /** Push handle for one {@code ownerId}. All methods are thread-safe. */
    interface PositionSource extends EventRegistration {
        /**
         * Replaces this source's current batch of positions. Passing {@code null} or an
         * empty collection clears the current batch. Entries with blank {@code id} or
         * {@code dimensionId} or non-finite coordinates are skipped; duplicate {@code id}s
         * within the same batch deduplicate last-wins.
         *
         * @throws IllegalStateException if this source has already been closed
         */
        void publish(@Nullable Collection<ApiPosition> positions);

        /** Removes all positions currently published by this source without closing it. */
        void clear();

        @Override
        void close();
    }

    /**
     * One moving position pushed by a third-party source.
     *
     * @param id               non-null stable identifier within its source; blank ids are skipped
     * @param dimensionId      non-null dimension resource id; blank ids are skipped
     * @param x                world X coordinate
     * @param y                world Y coordinate
     * @param z                world Z coordinate
     * @param label            optional display name; {@code null} or blank renders as {@code "?"}
     * @param yawDegrees       optional facing angle in degrees (stored and interpolated,
     *                         currently reserved for future directional rendering), or {@code null}
     * @param colorArgb        marker plate/accent color in ARGB
     * @param iconKey          optional key registered via {@link IconApi} under the same {@code ownerId}
     * @param iconItemId       optional fallback item resource id when {@code iconKey} is unset or absent
     * @param showOnMinimap    whether to draw on the minimap HUD
     * @param showOnFullscreen whether to draw on the fullscreen map
     * @param priority         higher priority draws above lower priority
     */
    record ApiPosition(
        String id,
        String dimensionId,
        double x,
        double y,
        double z,
        @Nullable String label,
        @Nullable Float yawDegrees,
        int colorArgb,
        @Nullable String iconKey,
        @Nullable String iconItemId,
        boolean showOnMinimap,
        boolean showOnFullscreen,
        int priority
    ) {
        public ApiPosition {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(dimensionId, "dimensionId");
        }
    }
}
