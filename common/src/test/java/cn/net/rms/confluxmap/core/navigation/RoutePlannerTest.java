package cn.net.rms.confluxmap.core.navigation;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.navigation.RoutePlanner.Layer;
import cn.net.rms.confluxmap.core.navigation.RoutePlanner.Point;
import cn.net.rms.confluxmap.core.navigation.RoutePlanner.Route;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static cn.net.rms.confluxmap.core.model.DimensionId.NETHER;
import static cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD;
import static org.junit.jupiter.api.Assertions.*;

class RoutePlannerTest {
    private static TravelNode portal(final DimensionId dimension, final int x, final int y, final int z) {
        return new TravelNode(UUID.randomUUID(), "Portal", TravelNode.Kind.PORTAL, dimension, x, y, z);
    }

    private static TravelNode hole(final int x, final int z) {
        return new TravelNode(UUID.randomUUID(), "Hole", TravelNode.Kind.HOLE, NETHER, x, 127, z);
    }

    private static Point at(final Layer layer, final int x) {
        return new Point(layer, x + 0.5, 0.5);
    }

    @Test
    void actualWalkingDistanceIncludesBothApproachesAndUsesStoredPortalExits() {
        final TravelNode west = portal(OVERWORLD, -800, 80, 0);
        final TravelNode east = portal(OVERWORLD, 800, 80, 0);
        final TravelNode westExit = portal(NETHER, -99, 70, 0);
        final TravelNode eastExit = portal(NETHER, 100, 70, 0);
        final TravelNetwork network = TravelNetwork.EMPTY.save(west, null).save(westExit, west.id())
            .save(east, null).save(eastExit, east.id());
        final RoutePlanner planner = new RoutePlanner(network, at(Layer.OVERWORLD, 820));
        assertEquals(new Route(west, 229, 2), planner.from(at(Layer.OVERWORLD, -810)));
        assertEquals(new Route(eastExit, 219, 1), planner.from(at(Layer.LOWER, -99)));
        assertEquals(new Route(null, 20, 0), planner.from(at(Layer.OVERWORLD, 800)));
        assertEquals(new Route(null, 820, 0), planner.from(at(Layer.OVERWORLD, 0)));
        assertNull(planner.from(at(Layer.ROOF, 100)));
    }

    @Test
    void onlyHolesBridgeNetherLayersAndArrivalRequiresTheCorrectLayer() {
        assertEquals(Layer.LOWER, Layer.at(NETHER, 127.99));
        assertEquals(Layer.ROOF, Layer.at(NETHER, 128));
        final Point goal = at(Layer.ROOF, 0);
        final Point below = at(Layer.LOWER, 0);
        assertNull(new RoutePlanner(TravelNetwork.EMPTY, goal).from(below));
        final TravelNode opening = hole(25, 0);
        final RoutePlanner planner = new RoutePlanner(TravelNetwork.EMPTY.save(opening, null), goal);
        assertEquals(new Route(opening, 50, 1), planner.from(below));
        assertFalse(planner.arrived(below));
        assertFalse(planner.arrived(at(Layer.OVERWORLD, 0)));
        assertTrue(planner.arrived(at(Layer.ROOF, 64)));
        assertFalse(planner.arrived(at(Layer.ROOF, 65)));
    }

    @Test
    void unpairedPortalsAreExcludedAndEqualCostsPreferFewerTransfers() {
        final TravelNode a = portal(OVERWORLD, 0, 70, 0);
        final TravelNode b = portal(OVERWORLD, 100, 70, 0);
        final TravelNode c = portal(NETHER, 0, 127, 0);
        final TravelNode d = portal(NETHER, 100, 128, 0);
        final TravelNetwork start = TravelNetwork.EMPTY.save(a, null).save(c, null);
        assertNull(new RoutePlanner(start, at(Layer.LOWER, 0)).from(at(Layer.OVERWORLD, 0)));
        final TravelNetwork linked = start.save(c, a.id()).save(b, null).save(d, b.id()).save(hole(0, 0), null);
        final Point source = at(Layer.OVERWORLD, 0);
        final Point goal = at(Layer.OVERWORLD, 100);
        assertEquals(new Route(null, 100, 0), new RoutePlanner(linked, goal).from(source));
        final TravelNode closer = new TravelNode(d.id(), "Moved", d.kind(), NETHER, 10, 128, 0);
        assertEquals(new Route(a, 10, 3), new RoutePlanner(linked.save(closer, b.id()), goal).from(source));
    }

    @Test
    void agreesWithExplicitFloydWarshallOnRandomNetworks() {
        final Random random = new Random(213);
        for (int trial = 0; trial < 100; trial++) {
            final List<Point> vertices = new ArrayList<>();
            TravelNetwork network = TravelNetwork.EMPTY;
            for (int i = 0; i < 7; i++) {
                final int x = random.nextInt(50), z = random.nextInt(50);
                if (random.nextInt(4) == 0) {
                    network = network.save(hole(x, z), null);
                    vertices.add(new Point(Layer.LOWER, x + 0.5, z + 0.5));
                    vertices.add(new Point(Layer.ROOF, x + 0.5, z + 0.5));
                } else {
                    final TravelNode a = portal(OVERWORLD, x * 8, 70, z * 8);
                    final TravelNode b = portal(NETHER, x, random.nextBoolean() ? 130 : 90, z);
                    network = network.save(a, null).save(b, a.id());
                    vertices.add(new Point(Layer.OVERWORLD, a.x() + 0.5, a.z() + 0.5));
                    vertices.add(new Point(b.y() >= 128 ? Layer.ROOF : Layer.LOWER, x + 0.5, z + 0.5));
                }
            }
            final int n = vertices.size();
            final Point goal = new Point(Layer.values()[trial % 3], random.nextInt(400), random.nextInt(400));
            vertices.add(goal);
            final double[][] cost = new double[n + 1][n + 1];
            for (int i = 0; i <= n; i++) {
                for (int j = 0; j <= n; j++) {
                    final Point a = vertices.get(i), b = vertices.get(j);
                    cost[i][j] = (i ^ 1) == j ? 0 : a.layer() == b.layer()
                        ? Math.hypot(a.x() - b.x(), a.z() - b.z()) : Double.POSITIVE_INFINITY;
                }
            }
            for (int k = 0; k <= n; k++) {
                for (int i = 0; i <= n; i++) {
                    for (int j = 0; j <= n; j++) {
                        cost[i][j] = Math.min(cost[i][j], cost[i][k] + cost[k][j]);
                    }
                }
            }
            final RoutePlanner planner = new RoutePlanner(network, goal);
            for (int i = 0; i < n; i++) {
                final Route route = planner.from(vertices.get(i));
                assertEquals(cost[i][n], route == null ? Double.POSITIVE_INFINITY : route.distance(), 1e-9);
            }
        }
    }
}
