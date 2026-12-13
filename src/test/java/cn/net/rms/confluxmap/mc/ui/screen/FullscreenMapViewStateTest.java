package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;

import cn.net.rms.confluxmap.core.loadstate.FullscreenDisplayMode;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import org.junit.jupiter.api.Test;

class FullscreenMapViewStateTest {
    @Test
    void minimapFollowsBothWaysOrUsesIndependentPreference() {
        var state = new FullscreenMapViewState();
        var dim = DimensionId.OVERWORLD;
        assertEquals(true, state.minimapRelief(dim, true, false, true));
        for (boolean relief : new boolean[] {true, false}) {
            state.rememberDisplay(dim, new FullscreenMapViewState.Display(FullscreenDisplayMode.TERRAIN, relief, 1));
            assertEquals(relief, state.minimapRelief(dim, true, !relief, !relief));
            assertEquals(!relief, state.minimapRelief(dim, false, !relief, relief));
        }
    }

    @Test
    void bearingWrapsAndRotatedPointsRoundTrip() {
        var rotation = new ReliefRotation();
        rotation.setEnabled(true);
        rotation.begin();
        rotation.drag(100, 400);
        assertEquals(90, rotation.degrees());
        assertEquals(-1, rotation.y(1, 0), 1e-6);
        rotation.begin();
        rotation.drag(-150, 400);
        assertEquals(315, rotation.degrees());
        double x = rotation.x(-24, 70), y = rotation.y(-24, 70);
        assertEquals(-24, rotation.unrotateX(x, y), 1e-6);
        assertEquals(70, rotation.unrotateY(x, y), 1e-6);
        rotation.setEnabled(false);
        assertEquals(0, rotation.degrees());
        assertEquals(-24, rotation.x(-24, 70));
    }

    @Test
    void reliefAndFlatZoomStaySeparateAndExpireOnDisconnect() {
        var state = new FullscreenMapViewState();
        var world = WorldIdentity.singleplayer("terrain");
        var remembered = new FullscreenMapViewState.Display(FullscreenDisplayMode.BIOME, true, 0.5);
        var initial = new FullscreenMapViewState.Display(FullscreenDisplayMode.TERRAIN, false, 1.0);
        state.onSessionChanged(new SessionGuard.Session(1, world, DimensionId.OVERWORLD));
        state.rememberScale(DimensionId.OVERWORLD, 1.5);
        state.rememberDisplay(DimensionId.OVERWORLD, remembered);
        state.onSessionChanged(new SessionGuard.Session(2, world, DimensionId.NETHER));
        assertEquals(initial, state.display(DimensionId.NETHER, FullscreenDisplayMode.TERRAIN, false));
        state.onSessionChanged(new SessionGuard.Session(3, world, DimensionId.OVERWORLD));
        assertEquals(remembered, state.display(DimensionId.OVERWORLD, FullscreenDisplayMode.TERRAIN, false));
        assertEquals(1.5, state.viewForOpening(DimensionId.OVERWORLD, 0, 0, 2).scale());
        state.onSessionChanged(SessionGuard.Session.NONE);
        state.onSessionChanged(new SessionGuard.Session(4, world, DimensionId.OVERWORLD));
        assertEquals(initial, state.display(DimensionId.OVERWORLD, FullscreenDisplayMode.TERRAIN, false));
        assertEquals(2, state.viewForOpening(DimensionId.OVERWORLD, 0, 0, 2).scale());
    }

    @Test
    void reopeningMapCentersOnCurrentPlayerAndKeepsZoom() {
        final FullscreenMapViewState state = new FullscreenMapViewState();
        final DimensionId dimension = DimensionId.OVERWORLD;
        state.rememberScale(dimension, 4.0);

        final FullscreenMapViewState.View reopened = state.viewForOpening(
            dimension, 12.5, -34.5, 2.0
        );

        assertEquals(12.5, reopened.centerX());
        assertEquals(-34.5, reopened.centerZ());
        assertEquals(4.0, reopened.scale());
    }

    @Test
    void dimensionChangeWithinWorldKeepsRememberedScale() {
        final FullscreenMapViewState state = new FullscreenMapViewState();
        final WorldIdentity world = WorldIdentity.singleplayer("same-world");

        state.onSessionChanged(new SessionGuard.Session(1L, world, DimensionId.OVERWORLD));
        state.rememberScale(DimensionId.OVERWORLD, 4.0);
        state.onSessionChanged(new SessionGuard.Session(2L, world, DimensionId.NETHER));

        assertEquals(
            4.0,
            state.viewForOpening(DimensionId.OVERWORLD, 12.5, -34.5, 2.0).scale()
        );
    }

    @Test
    void worldIdentityChangeDropsRememberedScale() {
        final FullscreenMapViewState state = new FullscreenMapViewState();
        final DimensionId dimension = DimensionId.OVERWORLD;

        state.onSessionChanged(new SessionGuard.Session(
            1L, WorldIdentity.singleplayer("first-world"), dimension
        ));
        state.rememberScale(dimension, 4.0);

        state.onSessionChanged(new SessionGuard.Session(
            2L, WorldIdentity.singleplayer("second-world"), dimension
        ));

        assertEquals(2.0, state.viewForOpening(dimension, 12.5, -34.5, 2.0).scale());
    }
}
