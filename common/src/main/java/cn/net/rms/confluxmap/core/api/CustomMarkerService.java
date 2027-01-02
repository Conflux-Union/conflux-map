package cn.net.rms.confluxmap.core.api;

import cn.net.rms.confluxmap.api.EventRegistration;
import cn.net.rms.confluxmap.api.MarkerApi;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.waypoint.Waypoint;
import cn.net.rms.confluxmap.core.waypoint.WaypointRenderEntry;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.logging.log4j.Logger;

/**
 * Owns the third-party marker providers and their latest sampled snapshot. Providers are
 * registered and unregistered from any thread, sampled strictly on the client main thread
 * by a periodic {@link #tick()}, and read from any thread through a single immutable
 * volatile {@link Snapshot} - the same copy-on-read shape as {@code EntityRadarScanner}.
 *
 * <p>Only one active provider is allowed per {@code ownerId}. For rendering, each
 * {@code ApiMarker} converts into a synthetic {@link WaypointRenderEntry} with a
 * name-based UUID keyed by {@code (ownerId, dimensionId, id)}, so different providers
 * never collide and both map surfaces can reuse the waypoint marker pipeline wholesale
 * without touching the real waypoint catalog.
 */
public final class CustomMarkerService implements MarkerApi {
    private static final int SAMPLE_INTERVAL_TICKS = 10;
    private static final String ID_PREFIX = "custom:";

    public record RenderMarker(WaypointRenderEntry entry, String ownerId, String iconKey) {
    }

    private record Provider(String ownerId, CustomMarkerProvider provider) {
    }

    private record MarkerKey(String ownerId, String dimensionId, String id) {
    }

    private record OwnedMarker(Provider provider, ApiMarker marker) {
        String ownerId() {
            return provider.ownerId();
        }
    }

    private record Snapshot(List<OwnedMarker> owned, List<ApiMarker> markers) {
        static final Snapshot EMPTY = new Snapshot(List.of(), List.of());

        static Snapshot of(final List<OwnedMarker> owned) {
            if (owned.isEmpty()) {
                return EMPTY;
            }
            final List<ApiMarker> markers = new ArrayList<>(owned.size());
            for (final OwnedMarker entry : owned) {
                markers.add(entry.marker());
            }
            return new Snapshot(List.copyOf(owned), List.copyOf(markers));
        }
    }

    private final Logger logger;
    private final Map<String, Provider> providersByOwner = new ConcurrentHashMap<>();
    private final List<Provider> providers = new CopyOnWriteArrayList<>();
    private final Object snapshotLock = new Object();
    private final AtomicBoolean resampleRequested = new AtomicBoolean(false);
    private volatile Snapshot current = Snapshot.EMPTY;
    private int tickCounter;

    public CustomMarkerService(final Logger logger) {
        this.logger = logger;
    }

    @Override
    public EventRegistration registerProvider(final String ownerId, final CustomMarkerProvider provider) {
        if (ownerId == null || ownerId.isBlank() || provider == null) {
            throw new IllegalArgumentException("ownerId and provider are required");
        }
        final Provider entry = new Provider(ownerId, provider);
        if (providersByOwner.putIfAbsent(ownerId, entry) != null) {
            throw new IllegalStateException("Marker provider already registered for ownerId: " + ownerId);
        }
        providers.add(entry);
        resampleRequested.set(true);
        return new Registration(() -> unregister(entry));
    }

    private void unregister(final Provider entry) {
        synchronized (snapshotLock) {
            if (!providersByOwner.remove(entry.ownerId(), entry)) {
                return;
            }
            providers.remove(entry);
            final Snapshot existing = current;
            if (!existing.owned().isEmpty()) {
                final List<OwnedMarker> remaining = new ArrayList<>(existing.owned().size());
                for (final OwnedMarker owned : existing.owned()) {
                    if (owned.provider() != entry) {
                        remaining.add(owned);
                    }
                }
                current = Snapshot.of(remaining);
            }
            resampleRequested.set(true);
        }
    }

    @Override
    public List<ApiMarker> markers() {
        return current.markers();
    }

    /** Client main thread; samples every {@link #SAMPLE_INTERVAL_TICKS} ticks or on demand. */
    public void tick() {
        if (providers.isEmpty()) {
            resampleRequested.set(false);
            if (!current.owned().isEmpty()) {
                synchronized (snapshotLock) {
                    if (providers.isEmpty()) {
                        current = Snapshot.EMPTY;
                    }
                }
            }
            return;
        }
        if (++tickCounter < SAMPLE_INTERVAL_TICKS && !resampleRequested.getAndSet(false)) {
            return;
        }
        tickCounter = 0;
        resampleNow();
    }

    private void resampleNow() {
        final Map<MarkerKey, OwnedMarker> mergedByKey = new LinkedHashMap<>();
        for (final Provider entry : providers) {
            try {
                final Collection<ApiMarker> provided = entry.provider().markers();
                if (provided != null) {
                    for (final ApiMarker marker : provided) {
                        if (marker != null
                            && !marker.id().isBlank()
                            && !marker.dimensionId().isBlank()) {
                            final MarkerKey key = new MarkerKey(
                                entry.ownerId(), marker.dimensionId(), marker.id()
                            );
                            mergedByKey.put(key, new OwnedMarker(entry, marker));
                        }
                    }
                }
            } catch (final Throwable t) {
                logger.error("Conflux Map marker provider {} threw while sampling", entry.ownerId(), t);
            }
        }
        synchronized (snapshotLock) {
            final List<OwnedMarker> active = new ArrayList<>(mergedByKey.size());
            for (final OwnedMarker owned : mergedByKey.values()) {
                if (providersByOwner.get(owned.ownerId()) == owned.provider()) {
                    active.add(owned);
                }
            }
            active.sort(Comparator.comparingInt(e -> e.marker().priority()));
            current = Snapshot.of(active);
        }
    }

    /**
     * Render-thread conversion into the waypoint marker pipeline, filtered to one
     * surface and dimension. Priority order is preserved (higher priority last, on top).
     */
    public List<WaypointRenderEntry> renderEntries(final DimensionId dimension, final boolean minimap) {
        final List<RenderMarker> markers = renderMarkers(dimension, minimap);
        final List<WaypointRenderEntry> out = new ArrayList<>(markers.size());
        for (final RenderMarker marker : markers) {
            out.add(marker.entry());
        }
        return out;
    }

    /**
     * Render-thread marker entries preserving {@code ownerId} and optional {@code iconKey}
     * so map surfaces can resolve registered {@link cn.net.rms.confluxmap.api.IconApi}
     * textures before falling back to item icons or label initials.
     */
    public List<RenderMarker> renderMarkers(final DimensionId dimension, final boolean minimap) {
        final Snapshot snapshot = current;
        final List<RenderMarker> out = new ArrayList<>();
        for (final OwnedMarker entry : snapshot.owned()) {
            final ApiMarker marker = entry.marker();
            if (minimap ? !marker.showOnMinimap() : !marker.showOnFullscreen()) {
                continue;
            }
            if (!dimension.toString().equals(marker.dimensionId())) {
                continue;
            }
            final WaypointRenderEntry renderEntry = new WaypointRenderEntry(
                stableId(entry.ownerId(), marker),
                marker.label() == null || marker.label().isBlank() ? "?" : marker.label(),
                dimension,
                marker.x(),
                marker.y(),
                marker.z(),
                marker.colorArgb(),
                marker.iconItemId() == null || marker.iconItemId().isBlank() ? "" : marker.iconItemId(),
                "",
                Waypoint.Type.NORMAL,
                WaypointRenderEntry.Source.LOCAL,
                false
            );
            final String iconKey = marker.iconKey() == null || marker.iconKey().isBlank()
                ? "" : marker.iconKey();
            out.add(new RenderMarker(renderEntry, entry.ownerId(), iconKey));
        }
        return out;
    }

    private static UUID stableId(final String ownerId, final ApiMarker marker) {
        return UUID.nameUUIDFromBytes(
            (ID_PREFIX + ownerId + "\0" + marker.dimensionId() + "\0" + marker.id())
                .getBytes(StandardCharsets.UTF_8)
        );
    }
}
