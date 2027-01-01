package cn.net.rms.confluxmap.core.predict;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.util.List;
import org.junit.jupiter.api.Test;

class StructureSearchSelectionTest {
    private static final SessionGuard.Session OVERWORLD_SESSION = session(
        1L, "world-a", DimensionId.OVERWORLD
    );

    @Test
    void shownResultsAreReturnedForTheOwningSessionAndDeduplicated() {
        final StructureSearchSelection selection = new StructureSearchSelection();
        final StructureIndex.Marker first = marker(100, 200);
        final StructureIndex.Marker duplicate = marker(100, 200);

        selection.show(OVERWORLD_SESSION, List.of(first, duplicate));

        assertEquals(
            List.of(first),
            selection.activeMarkers(OVERWORLD_SESSION, true)
        );
        assertNull(selection.focused());
    }

    @Test
    void focusedMarkerJoinsTheSelectionWhenNoSearchListedIt() {
        final StructureSearchSelection selection = new StructureSearchSelection();
        final StructureIndex.Marker focused = marker(320, -640);

        selection.focus(OVERWORLD_SESSION, focused);

        assertEquals(
            List.of(focused),
            selection.activeMarkers(OVERWORLD_SESSION, true)
        );
        assertEquals(focused, selection.focused());
    }

    @Test
    void replacingResultsResetsTheFocusedMarker() {
        final StructureSearchSelection selection = new StructureSearchSelection();
        final StructureIndex.Marker oldMarker = marker(10, 20);
        final StructureIndex.Marker newMarker = marker(30, 40);

        selection.show(OVERWORLD_SESSION, List.of(oldMarker));
        selection.focus(OVERWORLD_SESSION, oldMarker);
        selection.show(OVERWORLD_SESSION, List.of(newMarker));

        assertEquals(List.of(newMarker), selection.activeMarkers(OVERWORLD_SESSION, true));
        assertNull(selection.focused());
    }

    @Test
    void revokedPermissionClearsAndHidesTheSelection() {
        final StructureSearchSelection selection = new StructureSearchSelection();
        selection.show(OVERWORLD_SESSION, List.of(marker(1, 2)));

        assertTrue(selection.activeMarkers(OVERWORLD_SESSION, false).isEmpty());
        assertTrue(selection.isEmpty());
    }

    @Test
    void clearDropsShownAndFocusedMarkers() {
        final StructureSearchSelection selection = new StructureSearchSelection();
        final StructureIndex.Marker marker = marker(10, 20);
        selection.show(OVERWORLD_SESSION, List.of(marker));
        selection.focus(OVERWORLD_SESSION, marker);

        selection.clear();

        assertTrue(selection.isEmpty());
        assertNull(selection.focused());
        assertTrue(selection.activeMarkers(OVERWORLD_SESSION, true).isEmpty());
    }

    @Test
    void switchingWorldOrDimensionClearsStaleMarkers() {
        final StructureSearchSelection selection = new StructureSearchSelection();
        selection.show(OVERWORLD_SESSION, List.of(marker(1, 2)));

        final SessionGuard.Session otherDimension = session(
            2L, "world-a", DimensionId.NETHER
        );
        assertTrue(selection.activeMarkers(otherDimension, true).isEmpty());
        assertTrue(selection.isEmpty());

        selection.show(OVERWORLD_SESSION, List.of(marker(3, 4)));
        final SessionGuard.Session otherWorld = session(
            3L, "world-b", DimensionId.OVERWORLD
        );
        assertTrue(selection.activeMarkers(otherWorld, true).isEmpty());
        assertTrue(selection.isEmpty());
    }

    @Test
    void reconnectWithTheSameWorldAndDimensionClearsStaleMarkers() {
        final StructureSearchSelection selection = new StructureSearchSelection();
        selection.show(OVERWORLD_SESSION, List.of(marker(5, 6)));

        final SessionGuard.Session reconnected = session(
            2L, "world-a", DimensionId.OVERWORLD
        );
        assertTrue(selection.activeMarkers(reconnected, true).isEmpty());
        assertTrue(selection.isEmpty());
    }

    @Test
    void focusingAMarkerFromAnotherSessionRejectsItAndClearsTheSelection() {
        final StructureSearchSelection selection = new StructureSearchSelection();
        final StructureIndex.Marker oldMarker = marker(10, 20);
        selection.show(OVERWORLD_SESSION, List.of(oldMarker));
        selection.focus(OVERWORLD_SESSION, oldMarker);

        final SessionGuard.Session otherWorld = session(
            2L, "world-b", DimensionId.OVERWORLD
        );
        selection.focus(otherWorld, marker(30, 40));

        assertTrue(selection.isEmpty());
        assertNull(selection.focused());
        assertTrue(selection.activeMarkers(OVERWORLD_SESSION, true).isEmpty());
        assertTrue(selection.activeMarkers(otherWorld, true).isEmpty());
    }

    @Test
    void focusingAfterACrossSessionRejectionAdoptsTheNewSessionOnlyWhenEmpty() {
        final StructureSearchSelection selection = new StructureSearchSelection();
        final StructureIndex.Marker oldMarker = marker(10, 20);
        selection.show(OVERWORLD_SESSION, List.of(oldMarker));

        final SessionGuard.Session otherSession = session(
            2L, "world-a", DimensionId.NETHER
        );
        selection.focus(otherSession, marker(30, 40));
        assertTrue(selection.isEmpty());

        final StructureIndex.Marker fresh = marker(50, 60);
        selection.focus(otherSession, fresh);
        assertEquals(List.of(fresh), selection.activeMarkers(otherSession, true));
        assertEquals(fresh, selection.focused());
    }

    private static SessionGuard.Session session(
        final long token,
        final String world,
        final DimensionId dimension
    ) {
        return new SessionGuard.Session(
            token, WorldIdentity.singleplayer(world), dimension
        );
    }

    private static StructureIndex.Marker marker(final int x, final int z) {
        return new StructureIndex.Marker(
            StructureIndex.StructureType.VILLAGE, x, z, StructureIndex.State.CANDIDATE
        );
    }
}
