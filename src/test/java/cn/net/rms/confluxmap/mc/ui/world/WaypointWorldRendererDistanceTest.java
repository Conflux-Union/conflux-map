package cn.net.rms.confluxmap.mc.ui.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.waypoint.Waypoint;
import cn.net.rms.confluxmap.core.waypoint.WaypointRenderEntry;
import java.util.List;
import java.util.UUID;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class WaypointWorldRendererDistanceTest {
    @Test
    void navigationRemainsVisibleWithoutDimmingOtherWaypoints() {
        final WaypointRenderEntry next = new WaypointRenderEntry(
            WaypointRenderEntry.NAVIGATION_ID, "Portal", DimensionId.OVERWORLD, 0, 64, 2000,
            0xFF55FFAA, Waypoint.Type.TEMPORARY, WaypointRenderEntry.Source.LOCAL
        );
        final var selection = WaypointWorldRenderer.selectLabels(
            List.of(next), 0, 0, Vec3d.ZERO, 0, 64, 0, 100,
            new WaypointHighlightState(), DimensionId.OVERWORLD
        );
        assertEquals(1, selection.candidates().size());
        assertTrue(selection.candidates().get(0).selected());
        assertFalse(selection.hasHighlight());
    }

    @Test
    void targetedWaypointBeyondTheConfiguredDistanceIsNotRendered() {
        final UUID waypointId = UUID.fromString("00000000-0000-0000-0000-000000000001");
        final WaypointRenderEntry waypoint = new WaypointRenderEntry(
            waypointId,
            "Distant target",
            DimensionId.OVERWORLD,
            0.0,
            -1.5,
            2_000.0,
            0xFFFFFFFF,
            Waypoint.Type.NORMAL,
            WaypointRenderEntry.Source.LOCAL
        );

        final WaypointWorldRenderer.LabelSelection selection = WaypointWorldRenderer.selectLabels(
            List.of(waypoint),
            0.0f,
            0.0f,
            Vec3d.ZERO,
            0.0,
            0.0,
            0.0,
            1_000.0,
            new WaypointHighlightState(),
            DimensionId.OVERWORLD
        );

        assertNull(selection.targetedWaypointId());
        assertEquals(List.of(), selection.candidates());
    }

    @Test
    void targetedWaypointInsideTheConfiguredDistanceStaysTargeted() {
        final UUID waypointId = UUID.fromString("00000000-0000-0000-0000-000000000004");
        final WaypointRenderEntry waypoint = new WaypointRenderEntry(
            waypointId,
            "Nearby target",
            DimensionId.OVERWORLD,
            0.0,
            -1.5,
            64.0,
            0xFFFFFFFF,
            Waypoint.Type.NORMAL,
            WaypointRenderEntry.Source.LOCAL
        );

        final WaypointWorldRenderer.LabelSelection selection = WaypointWorldRenderer.selectLabels(
            List.of(waypoint),
            0.0f,
            0.0f,
            Vec3d.ZERO,
            0.0,
            0.0,
            0.0,
            1_000.0,
            new WaypointHighlightState(),
            DimensionId.OVERWORLD
        );

        assertEquals(waypointId, selection.targetedWaypointId());
        assertEquals(List.of(waypoint), selection.candidates().stream()
            .map(WaypointWorldRenderer.LabelCandidate::waypoint)
            .toList());
    }

    @Test
    void untargetedWaypointBeyondTheConfiguredDistanceIsNotSelected() {
        final WaypointRenderEntry waypoint = new WaypointRenderEntry(
            UUID.fromString("00000000-0000-0000-0000-000000000002"),
            "Distant off-axis",
            DimensionId.OVERWORLD,
            2_000.0,
            0.0,
            0.0,
            0xFFFFFFFF,
            Waypoint.Type.NORMAL,
            WaypointRenderEntry.Source.LOCAL
        );

        final WaypointWorldRenderer.LabelSelection selection = WaypointWorldRenderer.selectLabels(
            List.of(waypoint),
            0.0f,
            0.0f,
            Vec3d.ZERO,
            0.0,
            0.0,
            0.0,
            1_000.0,
            new WaypointHighlightState(),
            DimensionId.OVERWORLD
        );

        assertNull(selection.targetedWaypointId());
        assertEquals(List.of(), selection.candidates());
    }

    @Test
    void highlightedWaypointBypassesTheConfiguredDistance() {
        final WaypointRenderEntry waypoint = new WaypointRenderEntry(
            UUID.fromString("00000000-0000-0000-0000-000000000003"),
            "Distant highlight",
            DimensionId.OVERWORLD,
            2_000.0,
            64.0,
            0.0,
            0xFFFFFFFF,
            Waypoint.Type.NORMAL,
            WaypointRenderEntry.Source.LOCAL
        );
        final WaypointHighlightState highlightState = new WaypointHighlightState();
        highlightState.selectWaypoint(waypoint, DimensionId.OVERWORLD);

        final WaypointWorldRenderer.LabelSelection selection = WaypointWorldRenderer.selectLabels(
            List.of(waypoint),
            0.0f,
            0.0f,
            Vec3d.ZERO,
            0.0,
            0.0,
            0.0,
            1_000.0,
            highlightState,
            DimensionId.OVERWORLD
        );

        assertNull(selection.targetedWaypointId());
        assertTrue(selection.candidates().get(0).selected());
        assertEquals(waypoint, selection.candidates().get(0).waypoint());
    }

    @Test
    void configuredDistanceIsNotCappedByVanillaViewDistance() {
        assertEquals(512.0, WaypointLabelMetrics.maxLabelDistance(512));
    }

    @Test
    void zeroConfiguredDistanceLeavesLabelsUnlimited() {
        assertEquals(
            Double.POSITIVE_INFINITY,
            WaypointLabelMetrics.maxLabelDistance(0)
        );
    }

    @Test
    void unknownHeightLocationUsesItsSelectionReferenceY() {
        final WaypointHighlightState.Target target = WaypointHighlightState.Target.location(
            DimensionId.OVERWORLD, 19.0, -17.0, 0.0, false
        );

        assertEquals(-17.0, WaypointWorldRenderer.selectedLocationY(target, -64, 320), 0.001);
        assertEquals(319.0, WaypointWorldRenderer.selectedLocationY(
            WaypointHighlightState.Target.location(
                DimensionId.OVERWORLD, 19.0, 400.0, 0.0, false
            ), -64, 320
        ), 0.001);
    }

    @Test
    void beamDistanceStillFollowsVanillaViewDistance() {
        assertEquals(128.0, WaypointLabelMetrics.beamVisibleDistance(8));
    }

    @Test
    void farLabelIsProjectedInsideTheCameraFarPlane() {
        final double projectionDistance = WaypointLabelMetrics.labelProjectionDistance(8);

        assertEquals(115.2, projectionDistance, 0.0001);
        assertEquals(
            projectionDistance,
            WaypointLabelMetrics.projectedLabelDistance(512.0, projectionDistance)
        );
    }

    @Test
    void nearbyLabelKeepsItsActualPosition() {
        assertEquals(
            64.0,
            WaypointLabelMetrics.projectedLabelDistance(
                64.0,
                WaypointLabelMetrics.labelProjectionDistance(8)
            )
        );
    }

}
