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
    public static final int ARRIVAL_RADIUS = 12;
    public static final double PORTAL_TRANSFER_PENALTY = 32.0;
    public static final double HOLE_TRANSFER_PENALTY = 12.0;
    private static final double COST_EPSILON = 1e-6;

    public enum Layer {
        OVERWORLD, LOWER, ROOF;

        public DimensionId dimension() {
            return this == OVERWORLD ? DimensionId.OVERWORLD : DimensionId.NETHER;
        }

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

    /** One walkable segment in a single travel layer for map rendering. */
    public record Leg(Layer layer, double fromX, double fromZ, double toX, double toZ, TravelNode nextNode) {
        public DimensionId dimension() {
            return layer.dimension();
        }
    }

    private record Crossing(TravelNode node, Point entry, Point exit, double penalty) {
    }

    private final Point destination;
    private final List<Crossing> crossings = new ArrayList<>();
    private final double[] costs;
    private final int[] transfers;
    private final int[] nextCrossing;

    public RoutePlanner(final TravelNetwork network, final Point destination) {
        this.destination = destination;
        for (final TravelNode node : network.nodes().values()) {
            if (node.kind() == TravelNode.Kind.HOLE) {
                final Point lower = new Point(Layer.LOWER, node.x() + 0.5, node.z() + 0.5);
                final Point roof = new Point(Layer.ROOF, lower.x(), lower.z());
                crossings.add(new Crossing(node, lower, roof, HOLE_TRANSFER_PENALTY));
                crossings.add(new Crossing(node, roof, lower, HOLE_TRANSFER_PENALTY));
            } else {
                final TravelNode partner = network.partner(node.id());
                if (partner != null) {
                    crossings.add(new Crossing(node, center(node), center(partner), PORTAL_TRANSFER_PENALTY));
                }
            }
        }
        costs = new double[crossings.size()];
        transfers = new int[crossings.size()];
        nextCrossing = new int[crossings.size()];
        Arrays.fill(nextCrossing, -1);
        solve();
    }

    private static Point center(final TravelNode node) {
        return Point.at(node.dimension(), node.x() + 0.5, node.y(), node.z() + 0.5);
    }

    private void solve() {
        final boolean[] settled = new boolean[costs.length];
        Arrays.fill(transfers, 1);
        for (int i = 0; i < costs.length; i++) {
            final Crossing crossing = crossings.get(i);
            final double tail = crossing.exit.distance(destination);
            costs[i] = Double.isFinite(tail) ? crossing.penalty + tail : Double.POSITIVE_INFINITY;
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
                    final Crossing crossing = crossings.get(i);
                    final double walk = crossing.exit.distance(entry);
                    if (!Double.isFinite(walk)) continue;
                    final double cost = crossing.penalty + walk + costs[best];
                    if (better(cost, transfers[best] + 1, costs[i], transfers[i])) {
                        costs[i] = cost;
                        transfers[i] = transfers[best] + 1;
                        nextCrossing[i] = best;
                    }
                }
            }
        }
    }

    private static boolean better(final double cost, final int hops, final double best, final int bestHops) {
        if (cost + COST_EPSILON < best) return true;
        if (best + COST_EPSILON < cost) return false;
        return hops < bestHops;
    }

    public boolean arrived(final Point player) {
        return player.distance(destination) <= ARRIVAL_RADIUS;
    }

    /** Returns null only if no recorded route can reach the destination. */
    public Route from(final Point player) {
        final int first = bestFirstCrossing(player);
        final double direct = player.distance(destination);
        if (first < 0) {
            return Double.isFinite(direct) ? new Route(null, direct, 0) : null;
        }
        final Crossing crossing = crossings.get(first);
        return new Route(crossing.node, player.distance(crossing.entry) + costs[first], transfers[first]);
    }

    /** Returns the full sequence of walkable legs from {@code player} to {@code destination}. */
    public List<Leg> pathFrom(final Point player) {
        final int first = bestFirstCrossing(player);
        if (first < 0) {
            if (!Double.isFinite(player.distance(destination))) {
                return List.of();
            }
            return List.of(new Leg(
                player.layer(), player.x(), player.z(), destination.x(), destination.z(), null
            ));
        }
        final List<Leg> legs = new ArrayList<>();
        Point cursor = player;
        int current = first;
        int guard = 0;
        while (current >= 0 && guard++ <= crossings.size()) {
            final Crossing crossing = crossings.get(current);
            legs.add(new Leg(
                cursor.layer(), cursor.x(), cursor.z(),
                crossing.entry.x(), crossing.entry.z(), crossing.node
            ));
            cursor = crossing.exit;
            current = nextCrossing[current];
        }
        legs.add(new Leg(
            cursor.layer(), cursor.x(), cursor.z(), destination.x(), destination.z(), null
        ));
        return List.copyOf(legs);
    }

    private int bestFirstCrossing(final Point player) {
        double best = player.distance(destination);
        int hops = 0;
        int bestIndex = -1;
        for (int i = 0; i < costs.length; i++) {
            final Crossing crossing = crossings.get(i);
            final double cost = player.distance(crossing.entry) + costs[i];
            if (better(cost, transfers[i], best, hops)) {
                best = cost;
                hops = transfers[i];
                bestIndex = i;
            }
        }
        return bestIndex;
    }
}
