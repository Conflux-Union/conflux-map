package cn.net.rms.confluxmap.core.navigation;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.navigation.PortalTraversal.Interior;
import cn.net.rms.confluxmap.core.task.SessionGuard.Session;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.apache.logging.log4j.LogManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static cn.net.rms.confluxmap.core.model.DimensionId.NETHER;
import static cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD;
import static org.junit.jupiter.api.Assertions.*;

class TravelNetworkTest {
    private final TravelNode source = portal(OVERWORLD, 100);
    private final TravelNode exit = portal(NETHER, 12);
    private final TravelNetwork initial = TravelNetwork.EMPTY.save(source, null);
    private final Interior entrance = new Interior(OVERWORLD, 99, 64, 1, 100, 66, 1);
    private final Interior arrival = new Interior(NETHER, 12, 64, 1, 13, 66, 1);
    private final PortalTraversal traversal = new PortalTraversal();

    private static TravelNode portal(final DimensionId dimension, final int x) {
        return new TravelNode(UUID.randomUUID(), "Test", TravelNode.Kind.PORTAL, dimension, x, 64, 1);
    }

    @Test
    void linksAreExclusiveAndDeletingOrUnpairingReleasesBothEnds() {
        final TravelNetwork paired = initial.save(exit, source.id());
        assertFalse(paired.hasUnpaired());
        assertEquals(exit, paired.partner(source.id()));
        assertEquals(source, paired.partner(exit.id()));
        assertThrows(IllegalArgumentException.class, () -> paired.save(portal(NETHER, 14), source.id()));
        assertThrows(IllegalArgumentException.class, () -> initial.save(portal(OVERWORLD, 22), source.id()));
        assertThrows(IllegalArgumentException.class, () -> initial.save(new TravelNode(
            UUID.randomUUID(), "Hole", TravelNode.Kind.HOLE, NETHER, 0, 127, 0), source.id()));
        assertNull(paired.remove(exit.id()).partner(source.id()));
        final TravelNetwork split = paired.save(source, null);
        assertTrue(split.hasUnpaired());
        assertNull(split.partner(source.id()));
        assertNull(split.partner(exit.id()));
    }

    @Test
    void learnsOnlyTheExitOfAnObservedRecordedEntrance() {
        traversal.changedDimension(NETHER);
        assertSame(initial, traversal.contact(initial, arrival, "Exit"));
        assertSame(initial, traversal.contact(initial, entrance, "Exit"));
        traversal.changedDimension(NETHER);
        final TravelNetwork paired = traversal.contact(initial, arrival, "Exit");
        assertEquals(2, paired.nodes().size());
        assertEquals(12, paired.partner(source.id()).x());
        assertEquals("Exit", paired.partner(source.id()).name());
        assertFalse(paired.hasUnpaired());
    }

    @Test
    void reusesExistingExitAndNeverOverwritesAnOccupiedOrAmbiguousExit() {
        final TravelNetwork both = initial.save(exit, null);
        traversal.contact(both, entrance, "Exit");
        traversal.changedDimension(NETHER);
        final TravelNetwork paired = traversal.contact(both, arrival, "Exit");
        assertEquals(2, paired.nodes().size());
        assertEquals(exit, paired.partner(source.id()));
        final TravelNetwork occupied = both.save(portal(OVERWORLD, 200), exit.id());
        traversal.contact(occupied, entrance, "Exit");
        traversal.changedDimension(NETHER);
        assertSame(occupied, traversal.contact(occupied, arrival, "Exit"));
        final TravelNetwork ambiguous = both.save(portal(NETHER, 13), null);
        traversal.contact(ambiguous, entrance, "Exit");
        traversal.changedDimension(NETHER);
        assertSame(ambiguous, traversal.contact(ambiguous, arrival, "Exit"));
    }

    @Test
    void frameToleranceCannotMatchAPortalOnTheOppositeLayer() {
        final TravelNode lower = new TravelNode(UUID.randomUUID(), "Below", TravelNode.Kind.PORTAL, NETHER, 12, 127, 1);
        final TravelNetwork network = TravelNetwork.EMPTY.save(lower, null);
        traversal.contact(network, new Interior(NETHER, 12, 128, 1, 13, 130, 1), "Roof");
        traversal.changedDimension(OVERWORLD);
        assertSame(network, traversal.contact(network, entrance, "Exit"));
    }

    @Test
    void leavingTheArrivalAreaOrTouchingAFarPortalCancelsAutoPairing() {
        final PortalTraversal waiting = new PortalTraversal();
        waiting.contact(initial, entrance, "Exit");
        waiting.changedDimension(NETHER);
        waiting.tick(120.0, 120.0);
        waiting.tick(200.0, 200.0);
        assertSame(initial, waiting.contact(initial, arrival, "Exit"));

        final PortalTraversal farPortal = new PortalTraversal();
        farPortal.contact(initial, entrance, "Exit");
        farPortal.changedDimension(NETHER);
        farPortal.tick(0.0, 0.0);
        assertSame(initial, farPortal.contact(initial, new Interior(
            NETHER, 200, 64, 200, 201, 66, 200
        ), "Exit"));
    }

    @Test
    void staleContactOrChangedRegistrationCannotCreateAnExit() {
        traversal.contact(initial, entrance, "Exit");
        for (int i = 0; i < 10; i++) traversal.tick(12.0, 1.0);
        traversal.changedDimension(NETHER);
        assertSame(initial, traversal.contact(initial, arrival, "Exit"));
        traversal.contact(initial, entrance, "Exit");
        traversal.changedDimension(NETHER);
        for (int i = 0; i < 201; i++) traversal.tick(12.0, 1.0);
        assertSame(initial, traversal.contact(initial, arrival, "Exit"));
        // Slow chunk loading (e.g. 60 ticks) should still succeed within the 200-tick window.
        traversal.contact(initial, entrance, "Exit");
        traversal.changedDimension(NETHER);
        for (int i = 0; i < 60; i++) traversal.tick(12.0, 1.0);
        assertEquals(2, traversal.contact(initial, arrival, "Exit").nodes().size());
        traversal.contact(initial, entrance, "Exit");
        traversal.changedDimension(NETHER);
        assertSame(TravelNetwork.EMPTY, traversal.contact(TravelNetwork.EMPTY, arrival, "Exit"));
    }

    @Test
    void perWorldAtomicRoundTripAndFutureSchemaProtection(@TempDir final Path root) throws IOException {
        final TravelStore store = new TravelStore(root, Runnable::run, LogManager.getLogger());
        final WorldIdentity a = new WorldIdentity("local", "a");
        final WorldIdentity b = new WorldIdentity("local", "b");
        store.onSessionChanged(new Session(1, a, OVERWORLD));
        final TravelNetwork paired = initial.save(exit, source.id());
        assertTrue(store.update(a, store.network(), paired));
        assertFalse(store.update(a, initial, TravelNetwork.EMPTY));
        store.onSessionChanged(new Session(2, a, NETHER));
        assertSame(paired, store.network());
        store.onSessionChanged(new Session(3, b, OVERWORLD));
        assertTrue(store.network().nodes().isEmpty());
        assertFalse(store.update(a, store.network(), initial));
        store.onSessionChanged(new Session(4, a, OVERWORLD));
        assertEquals(exit, store.network().partner(source.id()));
        store.onSessionChanged(Session.NONE);
        final Path path = root.resolve("local/a.json");
        final String newer = "{\"schemaVersion\":2,\"nodes\":[]}";
        Files.writeString(path, newer);
        store.onSessionChanged(new Session(5, a, OVERWORLD));
        assertFalse(store.writable());
        assertFalse(store.update(a, store.network(), initial));
        assertEquals(newer, Files.readString(path));
    }

    @Test
    void explicitPortalAxisMatchesSingleBlockWidePortalsAlongEitherAxis() {
        final Interior xPortal = new Interior(OVERWORLD, 10, 64, 5, 10, 66, 5, true);
        final Interior zPortal = new Interior(OVERWORLD, 10, 64, 5, 10, 66, 5, false);
        // Frame along X: x = 9..11, z = 5; frame along Z: x = 10, z = 4..6.
        assertTrue(xPortal.contains(new TravelNode(UUID.randomUUID(), "XFrame", TravelNode.Kind.PORTAL, OVERWORLD, 9, 64, 5)));
        assertFalse(xPortal.contains(new TravelNode(UUID.randomUUID(), "ZFrame", TravelNode.Kind.PORTAL, OVERWORLD, 10, 64, 4)));
        assertTrue(zPortal.contains(new TravelNode(UUID.randomUUID(), "ZFrame", TravelNode.Kind.PORTAL, OVERWORLD, 10, 64, 4)));
        assertFalse(zPortal.contains(new TravelNode(UUID.randomUUID(), "XFrame", TravelNode.Kind.PORTAL, OVERWORLD, 9, 64, 5)));
    }

    @Test
    void openSkyMapPortalNodeAtTopFramePlusOneStillMatchesAndPreservesLayerBoundary() {
        final Interior overworldPortal = new Interior(OVERWORLD, 10, 64, 5, 11, 66, 5, true);
        // Surface map right-click on top obsidian (y=67) yields placementY = 68 = maxY + 2.
        assertTrue(overworldPortal.contains(new TravelNode(UUID.randomUUID(), "Sky", TravelNode.Kind.PORTAL, OVERWORLD, 10, 68, 5)));
        assertFalse(overworldPortal.contains(new TravelNode(UUID.randomUUID(), "TooHigh", TravelNode.Kind.PORTAL, OVERWORLD, 10, 69, 5)));

        // Lower Nether portal just beneath bedrock (maxY=126) must still reject roof Y=128.
        final Interior lowerNether = new Interior(NETHER, 10, 124, 5, 11, 126, 5, true);
        assertTrue(lowerNether.contains(new TravelNode(UUID.randomUUID(), "LowerTop", TravelNode.Kind.PORTAL, NETHER, 10, 127, 5)));
        assertFalse(lowerNether.contains(new TravelNode(UUID.randomUUID(), "Roof", TravelNode.Kind.PORTAL, NETHER, 10, 128, 5)));
    }
}
