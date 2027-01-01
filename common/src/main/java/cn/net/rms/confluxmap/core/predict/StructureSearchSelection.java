package cn.net.rms.confluxmap.core.predict;

import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Temporary structure markers selected through the structure search flow.
 *
 * <p>The selection is independent of the regular structure layer's show, per-type visibility
 * and zoom thresholds so searched results stay visible on the map. It is bound to the session
 * that produced it; reading it for another world or dimension, or without server permission,
 * clears it so stale markers never linger.
 */
public final class StructureSearchSelection {
    private SessionGuard.Session owner;
    private final Map<String, StructureIndex.Marker> markers = new LinkedHashMap<>();
    private StructureIndex.Marker focused;

    /** Replaces the selection with {@code results}; an empty list clears the markers. */
    public void show(
        final SessionGuard.Session session,
        final List<StructureIndex.Marker> results
    ) {
        Objects.requireNonNull(session, "session");
        markers.clear();
        focused = null;
        owner = session;
        if (results == null) {
            return;
        }
        for (final StructureIndex.Marker marker : results) {
            if (marker != null) {
                markers.putIfAbsent(key(marker), marker);
            }
        }
    }

    /**
     * Focuses one marker, adding it to the selection when a search has not listed it yet.
     * A marker from a different session than the selection's owner is rejected: the stale
     * selection is cleared instead of adopting the foreign session.
     */
    public void focus(
        final SessionGuard.Session session,
        final StructureIndex.Marker marker
    ) {
        if (session == null || marker == null) {
            return;
        }
        if (owner != null && !session.equals(owner)) {
            clear();
            return;
        }
        if (owner == null) {
            owner = session;
        }
        markers.putIfAbsent(key(marker), marker);
        focused = marker;
    }

    public void clear() {
        markers.clear();
        focused = null;
        owner = null;
    }

    public boolean isEmpty() {
        return markers.isEmpty();
    }

    public StructureIndex.Marker focused() {
        return focused;
    }

    /**
     * Returns the markers to draw for the current map session. A changed session or revoked
     * server permission clears the selection and yields no markers.
     */
    public List<StructureIndex.Marker> activeMarkers(
        final SessionGuard.Session session,
        final boolean allowed
    ) {
        if (!allowed || session == null || !session.equals(owner)) {
            clear();
            return List.of();
        }
        return List.copyOf(markers.values());
    }

    private static String key(final StructureIndex.Marker marker) {
        return marker.type().id() + ":" + marker.blockX() + ":" + marker.blockZ();
    }
}
