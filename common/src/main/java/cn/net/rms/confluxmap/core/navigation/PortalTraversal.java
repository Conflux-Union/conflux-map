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
    private boolean hasArrival;
    private double arrivalX;
    private double arrivalZ;
    private static final double ARRIVAL_RADIUS = 32.0;

    public void clear() {
        entrance = null;
        awaitingExit = false;
        remaining = 0;
        hasArrival = false;
    }

    public void changedDimension(final DimensionId dimension) {
        if (entrance == null || awaitingExit || !TravelNode.supported(dimension)
            || entrance.dimension().equals(dimension)) {
            clear();
            return;
        }
        awaitingExit = true;
        remaining = 200; // Allow up to 10s for multiplayer / initial destination chunk loading.
        hasArrival = false;
    }

    /** Records the first valid destination tick, then checks arrival distance and timeout. */
    public void tick(final double playerX, final double playerZ) {
        if (awaitingExit) {
            if (!hasArrival) {
                hasArrival = true;
                arrivalX = playerX;
                arrivalZ = playerZ;
            } else if (distanceSquared(arrivalX, arrivalZ, playerX, playerZ)
                > ARRIVAL_RADIUS * ARRIVAL_RADIUS) {
                clear();
                return;
            }
        }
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
        if (hasArrival) {
            final double portalX = (portal.minX + portal.maxX) / 2.0;
            final double portalZ = (portal.minZ + portal.maxZ) / 2.0;
            if (distanceSquared(arrivalX, arrivalZ, portalX, portalZ)
                > ARRIVAL_RADIUS * ARRIVAL_RADIUS) {
                clear();
                return network;
            }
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

    private static double distanceSquared(
        final double firstX, final double firstZ, final double secondX, final double secondZ
    ) {
        final double dx = firstX - secondX;
        final double dz = firstZ - secondZ;
        return dx * dx + dz * dz;
    }
}
