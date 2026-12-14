package cn.net.rms.confluxmap.core.navigation;

import cn.net.rms.confluxmap.core.model.DimensionId;
import java.util.UUID;

/** Only contact with a registered, unpaired entrance can arm an exit observation. */
public final class PortalTraversal {
    /** Inclusive bounds of the observed portal interior, in block coordinates. */
    public record Interior(
        DimensionId dimension, int minX, int minY, int minZ, int maxX, int maxY, int maxZ, boolean xAxis
    ) {
        public Interior(
            final DimensionId dimension,
            final int minX, final int minY, final int minZ,
            final int maxX, final int maxY, final int maxZ
        ) {
            this(dimension, minX, minY, minZ, maxX, maxY, maxZ, minX != maxX);
        }

        boolean contains(final TravelNode node) {
            return node.kind() == TravelNode.Kind.PORTAL && node.dimension().equals(dimension)
                && RoutePlanner.Layer.at(dimension, minY) == RoutePlanner.Layer.at(dimension, node.y())
                // Include maxY + 2 so open-sky portals added from the world map (obsidian top + 1) still match.
                && node.y() >= minY - 1 && node.y() <= maxY + 2
                && (xAxis
                    ? node.z() == minZ && node.x() >= minX - 1 && node.x() <= maxX + 1
                    : node.x() == minX && node.z() >= minZ - 1 && node.z() <= maxZ + 1);
        }
    }

    private TravelNode entrance;
    private int remaining;
    private boolean awaitingExit;

    public void clear() {
        entrance = null;
        awaitingExit = false;
        remaining = 0;
    }

    public void changedDimension(final DimensionId dimension) {
        if (entrance == null || awaitingExit || !TravelNode.supported(dimension)
            || entrance.dimension().equals(dimension)) {
            clear();
            return;
        }
        awaitingExit = true;
        remaining = 200; // Allow up to 10s for multiplayer / initial destination chunk loading.
    }

    public void tick() {
        if (remaining > 0 && --remaining == 0) {
            clear();
        }
    }

    public TravelNetwork contact(final TravelNetwork network, final Interior portal, final String exitName) {
        TravelNode match = null;
        for (final TravelNode node : network.nodes().values()) {
            if (portal.contains(node)) {
                if (match != null || network.partner(node.id()) != null) {
                    clear(); // Ambiguous or occupied. Never steal an existing pair.
                    return network;
                }
                match = node;
            }
        }
        if (!awaitingExit) {
            entrance = match;
            remaining = 5;
            return network;
        }
        final TravelNode source = entrance;
        clear();
        if (source.dimension().equals(portal.dimension) || !source.equals(network.nodes().get(source.id()))
            || network.partner(source.id()) != null) {
            return network;
        }
        final TravelNode exit = match != null ? match : new TravelNode(UUID.randomUUID(), exitName,
            TravelNode.Kind.PORTAL, portal.dimension, Math.floorDiv(portal.minX + portal.maxX, 2),
            portal.minY, Math.floorDiv(portal.minZ + portal.maxZ, 2));
        return network.save(exit, source.id());
    }
}
