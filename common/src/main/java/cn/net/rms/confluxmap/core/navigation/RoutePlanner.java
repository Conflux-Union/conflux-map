package cn.net.rms.confluxmap.core.navigation;

import cn.net.rms.confluxmap.core.model.DimensionId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;

/**
 * Reverse Dijkstra over directed crossings. A vertex means "take this crossing now".
 * From its exit one may walk straight to any entry on the same layer. Triangle
 * inequality makes intermediate walking-only stops redundant. We measure actual
 * blocks in each layer: the 8:1 scale is already reflected in paired coordinates.
 *
 * Building a destination costs O(n²) time and O(n) space, with no edge matrix.
 * A moving player needs just one O(n) scan, even after an unexpected transfer.
 */
public final class RoutePlanner {
    public static final int ROOF_Y = 128;
    public static final int ARRIVAL_RADIUS = 64;

    public enum Layer {
        OVERWORLD, LOWER, ROOF;

        public static Layer at(final DimensionId dimension, final double y) {
            if (DimensionId.OVERWORLD.equals(dimension)) {
                return OVERWORLD;
            }
            if (!DimensionId.NETHER.equals(dimension)) {
                throw new IllegalArgumentException("Unsupported travel dimension");
            }
            return y >= ROOF_Y ? ROOF : LOWER;
        }
    }

    public record Point(Layer layer, double x, double z) {
        public static Point at(final DimensionId dimension, final double x, final double y, final double z) {
            return new Point(Layer.at(dimension, y), x, z);
        }

        double distance(final Point other) {
            if (layer != other.layer) {
                return Double.POSITIVE_INFINITY;
            }
            final double dx = x - other.x;
            final double dz = z - other.z;
            return Math.sqrt(dx * dx + dz * dz);
        }
    }

    /** A null entry denotes a direct walk to the destination. */
    public record Route(TravelNode entry, double distance, int transfers) {
    }

    private record Crossing(TravelNode node, Point entry, Point exit) {
    }

    private final Point destination;
    private final List<Crossing> crossings = new ArrayList<>();
    private final double[] costs;
    private final int[] transfers;

    public RoutePlanner(final TravelNetwork network, final Point destination) {
        this.destination = destination;
        for (final TravelNode node : network.nodes().values()) {
            if (node.kind() == TravelNode.Kind.HOLE) {
                final Point lower = new Point(Layer.LOWER, node.x() + 0.5, node.z() + 0.5);
                final Point roof = new Point(Layer.ROOF, lower.x(), lower.z());
                crossings.add(new Crossing(node, lower, roof));
                crossings.add(new Crossing(node, roof, lower));
            } else {
                final TravelNode partner = network.partner(node.id());
                if (partner != null) {
                    crossings.add(new Crossing(node, center(node), center(partner)));
                }
            }
        }
        costs = new double[crossings.size()];
        transfers = new int[crossings.size()];
        solve();
    }

    private static Point center(final TravelNode node) {
        return Point.at(node.dimension(), node.x() + 0.5, node.y(), node.z() + 0.5);
    }

    private void solve() {
        final boolean[] settled = new boolean[costs.length];
        Arrays.fill(transfers, 1);
        for (int i = 0; i < costs.length; i++) {
            costs[i] = crossings.get(i).exit.distance(destination);
        }
        while (true) {
            if (Thread.currentThread().isInterrupted()) {
                throw new CancellationException();
            }
            int best = -1;
            for (int i = 0; i < costs.length; i++) {
                if (!settled[i] && Double.isFinite(costs[i])
                    && (best < 0 || better(costs[i], transfers[i], costs[best], transfers[best]))) {
                    best = i;
                }
            }
            if (best < 0) {
                return;
            }
            settled[best] = true;
            final Point entry = crossings.get(best).entry;
            for (int i = 0; i < costs.length; i++) {
                if (!settled[i]) {
                    final double cost = crossings.get(i).exit.distance(entry) + costs[best];
                    if (better(cost, transfers[best] + 1, costs[i], transfers[i])) {
                        costs[i] = cost;
                        transfers[i] = transfers[best] + 1;
                    }
                }
            }
        }
    }

    private static boolean better(final double cost, final int hops, final double best, final int bestHops) {
        return cost < best || cost == best && hops < bestHops;
    }

    public boolean arrived(final Point player) {
        return player.distance(destination) <= ARRIVAL_RADIUS;
    }

    /** Returns null only if no recorded route can reach the destination. */
    public Route from(final Point player) {
        double best = player.distance(destination);
        int hops = 0;
        TravelNode next = null;
        for (int i = 0; i < costs.length; i++) {
            final Crossing crossing = crossings.get(i);
            final double cost = player.distance(crossing.entry) + costs[i];
            if (better(cost, transfers[i], best, hops)) {
                best = cost;
                hops = transfers[i];
                next = crossing.node;
            }
        }
        return Double.isFinite(best) ? new Route(next, best, hops) : null;
    }
}
