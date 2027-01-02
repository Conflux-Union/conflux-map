package cn.net.rms.confluxmap.core.api;

import cn.net.rms.confluxmap.api.PositionApi;
import cn.net.rms.confluxmap.core.model.DimensionId;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.LongSupplier;

/**
 * Owns push-based third-party dynamic position sources and interpolates consecutive
 * samples on read for both the minimap and the fullscreen map.
 */
public final class DynamicPositionService implements PositionApi {
    private static final String ID_PREFIX = "custom-pos:";
    /** Gaps wider than this snap to the latest sample rather than sliding slowly. */
    private static final long MAX_INTERPOLATION_GAP_MS = 5_000L;
    /** Jumps further than this (teleports) snap instead of streaking across the map. */
    private static final double MAX_INTERPOLATION_DISTANCE_SQ = 256.0 * 256.0;

    public record RenderPosition(
        UUID stableId,
        String ownerId,
        String label,
        DimensionId dimension,
        double x,
        double y,
        double z,
        Float yawDegrees,
        int colorArgb,
        String iconKey,
        String iconItemId,
        int priority
    ) {
    }

    private record Frame(
        Map<String, ApiPosition> previous,
        Map<String, ApiPosition> current,
        long previousAtMs,
        long currentAtMs,
        List<ApiPosition> ordered
    ) {
        static final Frame EMPTY = new Frame(Map.of(), Map.of(), 0L, 0L, List.of());
    }

    private final LongSupplier clockMs;
    private final Map<String, SourceImpl> sourcesByOwner = new ConcurrentHashMap<>();
    private final List<SourceImpl> sources = new CopyOnWriteArrayList<>();

    public DynamicPositionService() {
        this(System::currentTimeMillis);
    }

    public DynamicPositionService(final LongSupplier clockMs) {
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    }

    @Override
    public PositionSource registerSource(final String ownerId) {
        if (ownerId == null || ownerId.isBlank()) {
            throw new IllegalArgumentException("ownerId is required");
        }
        final SourceImpl source = new SourceImpl(ownerId);
        if (sourcesByOwner.putIfAbsent(ownerId, source) != null) {
            throw new IllegalStateException("Position source already registered for ownerId: " + ownerId);
        }
        sources.add(source);
        return source;
    }

    @Override
    public List<ApiPosition> positions() {
        final List<ApiPosition> out = new ArrayList<>();
        for (final SourceImpl source : sources) {
            out.addAll(source.frame.ordered());
        }
        out.sort(Comparator.comparingInt(ApiPosition::priority));
        return List.copyOf(out);
    }

    /**
     * Samples interpolated positions for one map surface and dimension at {@code nowMs}.
     * Higher priority entries appear last (drawn on top).
     */
    public List<RenderPosition> renderPositions(
        final DimensionId dimension,
        final boolean minimap,
        final long nowMs
    ) {
        final String dimId = dimension.toString();
        final List<RenderPosition> out = new ArrayList<>();
        for (final SourceImpl source : sources) {
            final Frame frame = source.frame;
            if (frame.ordered().isEmpty()) {
                continue;
            }
            for (final ApiPosition pos : frame.ordered()) {
                if (minimap ? !pos.showOnMinimap() : !pos.showOnFullscreen()) {
                    continue;
                }
                if (!dimId.equals(pos.dimensionId())) {
                    continue;
                }
                out.add(interpolate(source.ownerId, dimension, frame, pos, nowMs));
            }
        }
        out.sort(Comparator.comparingInt(RenderPosition::priority));
        return out;
    }

    private static RenderPosition interpolate(
        final String ownerId,
        final DimensionId dimension,
        final Frame frame,
        final ApiPosition pos,
        final long nowMs
    ) {
        double x = pos.x();
        double y = pos.y();
        double z = pos.z();
        Float yaw = sanitizeYaw(pos.yawDegrees());

        final ApiPosition before = frame.previous().get(pos.id());
        final long interval = frame.currentAtMs() - frame.previousAtMs();
        if (before != null
            && before.dimensionId().equals(pos.dimensionId())
            && interval > 0L
            && interval <= MAX_INTERPOLATION_GAP_MS) {
            final double dx = pos.x() - before.x();
            final double dy = pos.y() - before.y();
            final double dz = pos.z() - before.z();
            if (dx * dx + dy * dy + dz * dz <= MAX_INTERPOLATION_DISTANCE_SQ) {
                final double alpha = clamp((nowMs - frame.currentAtMs()) / (double) interval);
                x = before.x() + dx * alpha;
                y = before.y() + dy * alpha;
                z = before.z() + dz * alpha;
                final Float prevYaw = sanitizeYaw(before.yawDegrees());
                if (yaw != null && prevYaw != null) {
                    yaw = lerpAngleDegrees(prevYaw, yaw, (float) alpha);
                }
            }
        }

        return new RenderPosition(
            stableId(ownerId, pos),
            ownerId,
            pos.label() == null || pos.label().isBlank() ? "?" : pos.label(),
            dimension,
            x,
            y,
            z,
            yaw,
            pos.colorArgb(),
            pos.iconKey() == null || pos.iconKey().isBlank() ? "" : pos.iconKey(),
            pos.iconItemId() == null || pos.iconItemId().isBlank() ? "" : pos.iconItemId(),
            pos.priority()
        );
    }

    private static Float sanitizeYaw(final Float yaw) {
        return yaw != null && Float.isFinite(yaw) ? yaw : null;
    }

    private static float lerpAngleDegrees(final float from, final float to, final float alpha) {
        float delta = (to - from) % 360f;
        if (delta > 180f) {
            delta -= 360f;
        } else if (delta < -180f) {
            delta += 360f;
        }
        return from + delta * alpha;
    }

    private static double clamp(final double value) {
        return Math.max(0.0, Math.min(1.0, value));
    }

    private static UUID stableId(final String ownerId, final ApiPosition pos) {
        return UUID.nameUUIDFromBytes(
            (ID_PREFIX + ownerId + "\0" + pos.dimensionId() + "\0" + pos.id())
                .getBytes(StandardCharsets.UTF_8)
        );
    }

    private final class SourceImpl implements PositionSource {
        private final String ownerId;
        private final Object lock = new Object();
        private volatile Frame frame = Frame.EMPTY;
        private boolean closed;

        private SourceImpl(final String ownerId) {
            this.ownerId = ownerId;
        }

        @Override
        public void publish(final Collection<ApiPosition> positions) {
            final long nowMs = clockMs.getAsLong();
            synchronized (lock) {
                if (closed) {
                    throw new IllegalStateException("Position source is closed for ownerId: " + ownerId);
                }
                if (positions == null || positions.isEmpty()) {
                    frame = new Frame(frame.current(), Map.of(), frame.currentAtMs(), nowMs, List.of());
                    return;
                }
                final Map<String, ApiPosition> next = new LinkedHashMap<>();
                for (final ApiPosition pos : positions) {
                    if (pos == null
                        || pos.id().isBlank()
                        || pos.dimensionId().isBlank()
                        || !Double.isFinite(pos.x())
                        || !Double.isFinite(pos.y())
                        || !Double.isFinite(pos.z())) {
                        continue;
                    }
                    next.put(pos.id(), pos);
                }
                final Map<String, ApiPosition> immutable = Map.copyOf(next);
                frame = new Frame(
                    frame.current(),
                    immutable,
                    frame.currentAtMs(),
                    nowMs,
                    List.copyOf(next.values())
                );
            }
        }

        @Override
        public void clear() {
            synchronized (lock) {
                if (!closed) {
                    frame = Frame.EMPTY;
                }
            }
        }

        @Override
        public void close() {
            synchronized (lock) {
                if (closed) {
                    return;
                }
                closed = true;
                frame = Frame.EMPTY;
            }
            if (sourcesByOwner.remove(ownerId, this)) {
                sources.remove(this);
            }
        }
    }
}
