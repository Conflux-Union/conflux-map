package cn.net.rms.confluxmap.core.navigation;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Immutable per-world snapshot. Both directions of a link change in one operation. */
public final class TravelNetwork {
    public static final TravelNetwork EMPTY = new TravelNetwork(Map.of(), Map.of());

    private final Map<UUID, TravelNode> nodes;
    private final Map<UUID, UUID> links;
    private final boolean hasUnpaired;

    TravelNetwork(final Map<UUID, TravelNode> nodes, final Map<UUID, UUID> links) {
        this.nodes = Collections.unmodifiableMap(new LinkedHashMap<>(nodes));
        this.links = Map.copyOf(links);
        for (final var link : links.entrySet()) {
            final TravelNode a = nodes.get(link.getKey());
            final TravelNode b = nodes.get(link.getValue());
            if (a == null || b == null || !a.canPair(b) || !a.id().equals(links.get(b.id()))) {
                throw new IllegalArgumentException("Invalid portal pair");
            }
        }
        hasUnpaired = nodes.values().stream().anyMatch(node ->
            node.kind() == TravelNode.Kind.PORTAL && !links.containsKey(node.id()));
    }

    public Map<UUID, TravelNode> nodes() {
        return nodes;
    }

    public TravelNode partner(final UUID id) {
        final UUID other = links.get(id);
        return other == null ? null : nodes.get(other);
    }

    public boolean hasUnpaired() {
        return hasUnpaired;
    }

    /** Saving without a partner also releases the old partner, including on conversion to a hole. */
    public TravelNetwork save(final TravelNode node, final UUID partner) {
        final Map<UUID, TravelNode> updated = new LinkedHashMap<>(nodes);
        updated.put(node.id(), node);
        final Map<UUID, UUID> pairs = unlink(node.id());
        if (partner != null) {
            if (pairs.containsKey(partner)) {
                throw new IllegalArgumentException("Portal already paired");
            }
            pairs.put(node.id(), partner);
            pairs.put(partner, node.id());
        }
        return new TravelNetwork(updated, pairs);
    }

    public TravelNetwork remove(final UUID id) {
        final Map<UUID, TravelNode> updated = new LinkedHashMap<>(nodes);
        updated.remove(id);
        return new TravelNetwork(updated, unlink(id));
    }

    private Map<UUID, UUID> unlink(final UUID id) {
        final Map<UUID, UUID> pairs = new LinkedHashMap<>(links);
        final UUID previous = pairs.remove(id);
        if (previous != null) {
            pairs.remove(previous);
        }
        return pairs;
    }
}
