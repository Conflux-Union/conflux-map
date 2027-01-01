package cn.net.rms.confluxmap.core.oblique;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class FullscreenViewModeTest {
    @Test
    void clickingTheActiveObliqueModeReturnsToFlat2d() {
        assertEquals(
            FullscreenViewMode.TWO_D,
            FullscreenViewMode.afterToggle(FullscreenViewMode.OBLIQUE_25D, FullscreenViewMode.OBLIQUE_25D)
        );
        assertEquals(
            FullscreenViewMode.TWO_D,
            FullscreenViewMode.afterToggle(FullscreenViewMode.FULL_3D, FullscreenViewMode.FULL_3D)
        );
    }

    @Test
    void clickingTheOtherObliqueModeSwitchesDirectlyFromAnyMode() {
        assertEquals(
            FullscreenViewMode.FULL_3D,
            FullscreenViewMode.afterToggle(FullscreenViewMode.TWO_D, FullscreenViewMode.FULL_3D)
        );
        assertEquals(
            FullscreenViewMode.FULL_3D,
            FullscreenViewMode.afterToggle(FullscreenViewMode.OBLIQUE_25D, FullscreenViewMode.FULL_3D)
        );
        assertEquals(
            FullscreenViewMode.OBLIQUE_25D,
            FullscreenViewMode.afterToggle(FullscreenViewMode.TWO_D, FullscreenViewMode.OBLIQUE_25D)
        );
        assertEquals(
            FullscreenViewMode.OBLIQUE_25D,
            FullscreenViewMode.afterToggle(FullscreenViewMode.FULL_3D, FullscreenViewMode.OBLIQUE_25D)
        );
    }

    @Test
    void clicking2dAlwaysSelects2d() {
        assertEquals(
            FullscreenViewMode.TWO_D,
            FullscreenViewMode.afterToggle(FullscreenViewMode.FULL_3D, FullscreenViewMode.TWO_D)
        );
    }

    @Test
    void cameraFlagsResolveToTheirViewMode() {
        assertEquals(FullscreenViewMode.TWO_D, FullscreenViewMode.of(false, false));
        assertEquals(FullscreenViewMode.TWO_D, FullscreenViewMode.of(false, true));
        assertEquals(FullscreenViewMode.OBLIQUE_25D, FullscreenViewMode.of(true, false));
        assertEquals(FullscreenViewMode.FULL_3D, FullscreenViewMode.of(true, true));
        assertTrue(FullscreenViewMode.OBLIQUE_25D.oblique());
        assertFalse(FullscreenViewMode.OBLIQUE_25D.full3d());
        assertTrue(FullscreenViewMode.FULL_3D.oblique());
        assertTrue(FullscreenViewMode.FULL_3D.full3d());
        assertFalse(FullscreenViewMode.TWO_D.oblique());
    }

    @Test
    void full3dAvailabilityAlsoRequiresTheGpuRenderer() {
        assertTrue(FullscreenViewMode.TWO_D.available(false, true));
        assertTrue(FullscreenViewMode.OBLIQUE_25D.available(true, true));
        assertFalse(FullscreenViewMode.OBLIQUE_25D.available(false, false));
        assertTrue(FullscreenViewMode.FULL_3D.available(true, false));
        assertFalse(FullscreenViewMode.FULL_3D.available(true, true));
        assertFalse(FullscreenViewMode.FULL_3D.available(false, false));
    }
}
