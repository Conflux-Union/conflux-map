package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

final class MarkerCreateDraftTest {
    @Test
    void activeTabLabelIsBracketedLikeExistingTabs() {
        assertEquals("[Waypoint]", MarkerCreateDraft.tabLabel("Waypoint", true));
        assertEquals("Travel Node", MarkerCreateDraft.tabLabel("Travel Node", false));
    }

    @Test
    void waypointNameCarriesIntoTravelNodeUnlessBlank() {
        assertEquals("Base", MarkerCreateDraft.nameToTravel("Base", "Nether portal", "Nether portal"));
        assertEquals("Nether portal", MarkerCreateDraft.nameToTravel("", "Nether portal", "Nether portal"));
        assertEquals("Kept", MarkerCreateDraft.nameToTravel("  ", "Kept", "Nether portal"));
        assertEquals("Nether portal", MarkerCreateDraft.nameToTravel(null, null, "Nether portal"));
    }

    @Test
    void travelNameCarriesBackButAutoTypeLabelDoesNotReplaceWaypointName() {
        assertEquals("Home", MarkerCreateDraft.nameToWaypoint("Home", "", "Nether portal"));
        assertEquals("", MarkerCreateDraft.nameToWaypoint("Nether portal", "", "Nether portal"));
        assertEquals("Existing", MarkerCreateDraft.nameToWaypoint("Bedrock hole", "Existing", "Bedrock hole"));
        assertEquals("Existing", MarkerCreateDraft.nameToWaypoint("", "Existing", "Nether portal"));
    }

    @Test
    void waypointCoordinateOnlyCarriesWhenChangedFromLastSyncedValue() {
        assertEquals("-40", MarkerCreateDraft.coordinateToTravel("-40", "12", "70"));
        assertEquals("70", MarkerCreateDraft.coordinateToTravel("12", "12", "70"));
        assertEquals("70", MarkerCreateDraft.coordinateToTravel("", "12", "70"));
        assertEquals("64", MarkerCreateDraft.coordinateToTravel(" 64 ", "12", "70"));
        assertEquals("12", MarkerCreateDraft.coordinateToTravel("12.7", "10", "70"));
        assertEquals("-13", MarkerCreateDraft.coordinateToTravel("-12.2", "10", "70"));
        assertEquals("70", MarkerCreateDraft.coordinateToTravel("oops", "10", "70"));
    }

    @Test
    void travelCoordinateCarriesBackOnlyWhenChangedAndNumeric() {
        assertEquals("128", MarkerCreateDraft.coordinateToWaypoint("128", "64", "12.5"));
        assertEquals("12.5", MarkerCreateDraft.coordinateToWaypoint("64", "64", "12.5"));
        assertEquals("12.5", MarkerCreateDraft.coordinateToWaypoint("oops", "64", "12.5"));
        assertEquals("12.5", MarkerCreateDraft.coordinateToWaypoint("", "64", "12.5"));
        assertEquals("12.5", MarkerCreateDraft.coordinateToWaypoint("NaN", "64", "12.5"));
        assertEquals("12.5", MarkerCreateDraft.coordinateToWaypoint("Infinity", "64", "12.5"));
    }

    @Test
    void parseCoordinateAcceptsWorldBorderIntegersOnly() {
        assertEquals(0, MarkerCreateDraft.parseCoordinate("0"));
        assertEquals(-42, MarkerCreateDraft.parseCoordinate(" -42 "));
        assertEquals(null, MarkerCreateDraft.parseCoordinate("12.5"));
        assertEquals(null, MarkerCreateDraft.parseCoordinate("30000001"));
        assertEquals(null, MarkerCreateDraft.parseCoordinate(""));
    }
}
