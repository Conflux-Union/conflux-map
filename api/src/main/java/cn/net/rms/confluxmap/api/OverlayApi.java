package cn.net.rms.confluxmap.api;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * Push-based polygon area overlays (such as claim boundaries or region zones).
 *
 * <p>Polygons support arbitrary interior holes, translucent fill colors, and configurable
 * border strokes. Triangulation and bounding boxes are precomputed when
 * {@link OverlayLayer#publish(Collection)} is called so map rendering stays batched and
 * responsive with hundreds of complex polygons, including terrain-draped display in 2.5D
 * view.
 */
@ApiStatus.Experimental
public interface OverlayApi {
    /**
     * Registers a push-based polygon overlay layer under {@code ownerId}. Only one active
     * layer may be registered per {@code ownerId} at a time; closing the returned
     * {@link OverlayLayer} removes all of its polygons and releases {@code ownerId}.
     *
     * @throws IllegalArgumentException if {@code ownerId} is {@code null} or blank
     * @throws IllegalStateException    if an active layer is already registered for
     *                                  {@code ownerId}
     */
    OverlayLayer registerLayer(String ownerId);

    /** Current merged immutable snapshot of all published polygons; safe from any thread. */
    List<ApiPolygon> polygons();

    /** Push handle for one {@code ownerId}. All methods are thread-safe. */
    interface OverlayLayer extends EventRegistration {
        /**
         * Replaces all polygons in this layer. Passing {@code null} or an empty collection
         * clears the layer. Polygons with blank {@code id} or {@code dimensionId} or fewer
         * than 3 finite outer-ring vertices are skipped; duplicate {@code (dimensionId, id)}
         * entries within the same batch deduplicate last-wins.
         *
         * @throws IllegalStateException if this layer has already been closed
         */
        void publish(@Nullable Collection<ApiPolygon> polygons);

        /** Removes all polygons in this layer without closing it. */
        void clear();

        @Override
        void close();
    }

    /** One 2D world-space vertex in block coordinates {@code (x, z)}. */
    record Point2D(double x, double z) {
    }

    /**
     * One polygon area overlay with optional interior holes.
     *
     * @param id               non-null stable identifier within its layer; blank ids are skipped
     * @param dimensionId      non-null dimension resource id; blank ids are skipped
     * @param outerRing        non-null outer boundary ring (at least 3 vertices)
     * @param holes            optional list of interior hole rings (each with at least 3 vertices);
     *                         {@code null} or empty means no holes
     * @param fillColorArgb    ARGB fill color (alpha {@code 0} disables fill)
     * @param strokeColorArgb  ARGB border color (alpha {@code 0} disables stroke)
     * @param strokeWidthPx    border width in GUI pixels (clamped to {@code [0.5, 16.0]})
     * @param label            optional label drawn near the polygon center, or {@code null}
     * @param showOnMinimap    whether to draw on the minimap HUD
     * @param showOnFullscreen whether to draw on the fullscreen map
     * @param priority         higher priority draws above lower priority
     */
    record ApiPolygon(
        String id,
        String dimensionId,
        List<Point2D> outerRing,
        @Nullable List<List<Point2D>> holes,
        int fillColorArgb,
        int strokeColorArgb,
        float strokeWidthPx,
        @Nullable String label,
        boolean showOnMinimap,
        boolean showOnFullscreen,
        int priority
    ) {
        public ApiPolygon {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(dimensionId, "dimensionId");
            Objects.requireNonNull(outerRing, "outerRing");
            outerRing = List.copyOf(outerRing);
            if (holes == null || holes.isEmpty()) {
                holes = List.of();
            } else {
                final List<List<Point2D>> copied = new ArrayList<>(holes.size());
                for (final List<Point2D> hole : holes) {
                    copied.add(List.copyOf(Objects.requireNonNull(hole, "hole")));
                }
                holes = List.copyOf(copied);
            }
        }
    }
}
