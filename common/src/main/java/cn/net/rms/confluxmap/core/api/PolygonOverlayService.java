package cn.net.rms.confluxmap.core.api;

import cn.net.rms.confluxmap.api.OverlayApi;
import cn.net.rms.confluxmap.core.model.DimensionId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Owns push-based third-party polygon overlay layers. Each polygon's triangulation
 * (including interior holes), ring polylines, AABB, and label anchor are precomputed at
 * {@link OverlayLayer#publish(Collection)} time so rendering only projects and batches
 * visible polygons.
 */
public final class PolygonOverlayService implements OverlayApi {
    private static final float MIN_STROKE_PX = 0.5f;
    private static final float MAX_STROKE_PX = 16.0f;

    public record CompiledPolygon(
        String ownerId,
        String id,
        String dimensionId,
        double[] verticesXZ,
        int[] triangleIndices,
        double[][] ringsXZ,
        double minX,
        double minZ,
        double maxX,
        double maxZ,
        double labelX,
        double labelZ,
        int fillColorArgb,
        int strokeColorArgb,
        float strokeWidthPx,
        String label,
        boolean showOnMinimap,
        boolean showOnFullscreen,
        int priority
    ) {
        public boolean hasFill() {
            return (fillColorArgb >>> 24) != 0 && triangleIndices.length >= 3;
        }

        public boolean hasStroke() {
            return (strokeColorArgb >>> 24) != 0 && ringsXZ.length > 0;
        }
    }

    private record PolygonKey(String dimensionId, String id) {
    }

    private record LayerSnapshot(List<ApiPolygon> apiPolygons, List<CompiledPolygon> compiled) {
        static final LayerSnapshot EMPTY = new LayerSnapshot(List.of(), List.of());
    }

    private final Map<String, LayerImpl> layersByOwner = new ConcurrentHashMap<>();
    private final List<LayerImpl> layers = new CopyOnWriteArrayList<>();

    @Override
    public OverlayLayer registerLayer(final String ownerId) {
        if (ownerId == null || ownerId.isBlank()) {
            throw new IllegalArgumentException("ownerId is required");
        }
        final LayerImpl layer = new LayerImpl(ownerId);
        if (layersByOwner.putIfAbsent(ownerId, layer) != null) {
            throw new IllegalStateException("Overlay layer already registered for ownerId: " + ownerId);
        }
        layers.add(layer);
        return layer;
    }

    @Override
    public List<ApiPolygon> polygons() {
        final List<ApiPolygon> out = new ArrayList<>();
        for (final LayerImpl layer : layers) {
            out.addAll(layer.snapshot.apiPolygons());
        }
        out.sort(Comparator.comparingInt(ApiPolygon::priority));
        return List.copyOf(out);
    }

    /**
     * Returns pre-triangulated polygons for one map surface and dimension, ordered by
     * ascending priority (higher priority drawn on top).
     */
    public List<CompiledPolygon> renderPolygons(final DimensionId dimension, final boolean minimap) {
        final String dimId = dimension.toString();
        final List<CompiledPolygon> out = new ArrayList<>();
        for (final LayerImpl layer : layers) {
            for (final CompiledPolygon polygon : layer.snapshot.compiled()) {
                if (minimap ? !polygon.showOnMinimap() : !polygon.showOnFullscreen()) {
                    continue;
                }
                if (!dimId.equals(polygon.dimensionId())) {
                    continue;
                }
                out.add(polygon);
            }
        }
        out.sort(Comparator.comparingInt(CompiledPolygon::priority));
        return out;
    }

    private static float clampStrokeWidth(final float width) {
        if (!Float.isFinite(width)) {
            return 1.5f;
        }
        return Math.max(MIN_STROKE_PX, Math.min(MAX_STROKE_PX, width));
    }

    private final class LayerImpl implements OverlayLayer {
        private final String ownerId;
        private final Object lock = new Object();
        private volatile LayerSnapshot snapshot = LayerSnapshot.EMPTY;
        private boolean closed;

        private LayerImpl(final String ownerId) {
            this.ownerId = ownerId;
        }

        @Override
        public void publish(final Collection<ApiPolygon> polygons) {
            // Precompute triangulation outside the lock so concurrent reads never stall,
            // then commit atomically under lock if still open.
            final Map<PolygonKey, ApiPolygon> deduped = new LinkedHashMap<>();
            if (polygons != null) {
                for (final ApiPolygon polygon : polygons) {
                    if (polygon == null
                        || polygon.id().isBlank()
                        || polygon.dimensionId().isBlank()
                        || polygon.outerRing().size() < 3) {
                        continue;
                    }
                    deduped.put(new PolygonKey(polygon.dimensionId(), polygon.id()), polygon);
                }
            }
            final List<ApiPolygon> acceptedApi = new ArrayList<>(deduped.size());
            final List<CompiledPolygon> compiled = new ArrayList<>(deduped.size());
            for (final ApiPolygon polygon : deduped.values()) {
                final PolygonTriangulator.Triangulation tri = PolygonTriangulator.triangulate(
                    polygon.outerRing(), polygon.holes()
                );
                if (tri == null) {
                    continue;
                }
                acceptedApi.add(polygon);
                compiled.add(new CompiledPolygon(
                    ownerId,
                    polygon.id(),
                    polygon.dimensionId(),
                    tri.verticesXZ(),
                    tri.triangleIndices(),
                    tri.ringsXZ(),
                    tri.minX(),
                    tri.minZ(),
                    tri.maxX(),
                    tri.maxZ(),
                    tri.labelX(),
                    tri.labelZ(),
                    polygon.fillColorArgb(),
                    polygon.strokeColorArgb(),
                    clampStrokeWidth(polygon.strokeWidthPx()),
                    polygon.label() == null ? "" : polygon.label().trim(),
                    polygon.showOnMinimap(),
                    polygon.showOnFullscreen(),
                    polygon.priority()
                ));
            }
            final LayerSnapshot next = compiled.isEmpty()
                ? LayerSnapshot.EMPTY
                : new LayerSnapshot(List.copyOf(acceptedApi), List.copyOf(compiled));

            synchronized (lock) {
                if (closed) {
                    throw new IllegalStateException("Overlay layer is closed for ownerId: " + ownerId);
                }
                snapshot = next;
            }
        }

        @Override
        public void clear() {
            synchronized (lock) {
                if (!closed) {
                    snapshot = LayerSnapshot.EMPTY;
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
                snapshot = LayerSnapshot.EMPTY;
            }
            if (layersByOwner.remove(ownerId, this)) {
                layers.remove(this);
            }
        }
    }
}
