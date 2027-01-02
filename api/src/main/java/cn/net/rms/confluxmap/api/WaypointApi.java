package cn.net.rms.confluxmap.api;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Read and write access to the current world's waypoints. Reads return immutable
 * snapshots from any thread; writes marshal to the client main thread and report their
 * outcome through the returned future.
 */
@ApiStatus.Experimental
public interface WaypointApi {
    /** All waypoints of the current world, in insertion order. Empty between sessions. */
    List<ApiWaypoint> list();

    /** Returns the waypoint with {@code id}, or empty if {@code id} is {@code null} or absent. */
    Optional<ApiWaypoint> get(@Nullable UUID id);

    /** Set (group) names; the default set is named {@code ""} (empty string). */
    List<String> sets();

    /**
     * Creates a waypoint. Missing position/dimension fields default to the player's current
     * viewpoint; passing {@code null} completes with {@link WaypointMutation.Result#INVALID}.
     */
    CompletableFuture<WaypointMutation> add(@Nullable WaypointEdit waypoint);

    /**
     * Applies every non-null field of {@code changes}; null fields keep the stored value.
     * Passing {@code null} for either argument completes with {@link WaypointMutation.Result#INVALID}.
     */
    CompletableFuture<WaypointMutation> update(@Nullable UUID id, @Nullable WaypointEdit changes);

    /**
     * Removes the waypoint with {@code id}. Passing {@code null} completes with
     * {@link WaypointMutation.Result#INVALID}.
     */
    CompletableFuture<WaypointMutation> remove(@Nullable UUID id);

    /** One saved location. Coordinates are raw local coordinates in {@code dimensionId}. */
    record ApiWaypoint(
        UUID id,
        String name,
        String dimensionId,
        double x,
        double y,
        double z,
        int colorArgb,
        String setName,
        boolean visible,
        boolean crossDimensionVisible,
        WaypointType type,
        String iconItemId,
        String markerLabel,
        long createdAtEpochMs
    ) {
        public ApiWaypoint {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(dimensionId, "dimensionId");
            Objects.requireNonNull(setName, "setName");
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(iconItemId, "iconItemId");
            Objects.requireNonNull(markerLabel, "markerLabel");
        }
    }

    /** Marker style of a waypoint; death waypoints get the mod's death-point visuals. */
    enum WaypointType { NORMAL, DEATH }

    /**
     * Outcome of one mutation. {@code waypoint} is non-null when the result is
     * {@link Result#APPLIED} (the created/updated/removed entry) or {@link Result#NO_CHANGE},
     * and {@code null} otherwise.
     */
    record WaypointMutation(Result result, @Nullable ApiWaypoint waypoint) {
        public WaypointMutation {
            Objects.requireNonNull(result, "result");
        }

        public enum Result {
            APPLIED,
            NO_CHANGE,
            /** Missing name for {@code add}, or a null/invalid argument. */
            INVALID,
            NOT_FOUND,
            /** No world session is active. */
            NO_SESSION,
            /** The store refuses writes (shared/managed view). */
            READ_ONLY
        }
    }

    /**
     * Mutable-field carrier for {@code add}/{@code update}. On {@code add}, {@code name}
     * is required and missing position/dimension fields fall back to the player's current
     * viewpoint and dimension. On {@code update}, {@code null} fields keep the stored
     * value. Build one with {@link #builder()}.
     */
    record WaypointEdit(
        @Nullable String name,
        @Nullable String dimensionId,
        @Nullable Double x,
        @Nullable Double y,
        @Nullable Double z,
        @Nullable Integer colorArgb,
        @Nullable String group,
        @Nullable Boolean visible,
        @Nullable Boolean crossDimensionVisible,
        @Nullable WaypointType type,
        @Nullable String iconItemId,
        @Nullable String markerLabel
    ) {
        public static Builder builder() {
            return new Builder();
        }

        /** Fluent builder; every unset field stays {@code null}. */
        public static final class Builder {
            private @Nullable String name;
            private @Nullable String dimensionId;
            private @Nullable Double x;
            private @Nullable Double y;
            private @Nullable Double z;
            private @Nullable Integer colorArgb;
            private @Nullable String group;
            private @Nullable Boolean visible;
            private @Nullable Boolean crossDimensionVisible;
            private @Nullable WaypointType type;
            private @Nullable String iconItemId;
            private @Nullable String markerLabel;

            public Builder name(@Nullable final String name) {
                this.name = name;
                return this;
            }

            public Builder dimensionId(@Nullable final String dimensionId) {
                this.dimensionId = dimensionId;
                return this;
            }

            public Builder position(final double x, final double y, final double z) {
                this.x = x;
                this.y = y;
                this.z = z;
                return this;
            }

            public Builder colorArgb(final int colorArgb) {
                this.colorArgb = colorArgb;
                return this;
            }

            public Builder group(@Nullable final String group) {
                this.group = group;
                return this;
            }

            public Builder visible(final boolean visible) {
                this.visible = visible;
                return this;
            }

            public Builder crossDimensionVisible(final boolean crossDimensionVisible) {
                this.crossDimensionVisible = crossDimensionVisible;
                return this;
            }

            public Builder type(@Nullable final WaypointType type) {
                this.type = type;
                return this;
            }

            public Builder iconItemId(@Nullable final String iconItemId) {
                this.iconItemId = iconItemId;
                return this;
            }

            public Builder markerLabel(@Nullable final String markerLabel) {
                this.markerLabel = markerLabel;
                return this;
            }

            public WaypointEdit build() {
                return new WaypointEdit(
                    name, dimensionId, x, y, z, colorArgb, group, visible,
                    crossDimensionVisible, type, iconItemId, markerLabel
                );
            }
        }
    }
}
