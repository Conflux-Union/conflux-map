package cn.net.rms.confluxmap.core.oblique;

/**
 * The fullscreen map's top-down, Lite 2.5D, and Full 3D free-orbit views. Drives the
 * direct View toolbar toggles, which switch modes without opening settings.
 */
public enum FullscreenViewMode {
    TWO_D(false, false),
    OBLIQUE_25D(true, false),
    FULL_3D(true, true);

    private final boolean oblique;
    private final boolean full3d;

    FullscreenViewMode(final boolean oblique, final boolean full3d) {
        this.oblique = oblique;
        this.full3d = full3d;
    }

    /** True when the mode renders tilted terrain instead of the flat 2D tile pyramid. */
    public boolean oblique() {
        return oblique;
    }

    /** True when the mode uses the Full 3D free-orbit renderer. */
    public boolean full3d() {
        return full3d;
    }

    /** Resolves the active mode from the camera's stored oblique and Full 3D flags. */
    public static FullscreenViewMode of(final boolean obliqueMode, final boolean full3dMode) {
        if (!obliqueMode) {
            return TWO_D;
        }
        return full3dMode ? FULL_3D : OBLIQUE_25D;
    }

    /**
     * Target mode after clicking one of the View toolbar's oblique buttons: clicking the
     * already-active mode returns to 2D, while clicking the other oblique mode switches
     * straight to it. Clicking 2D always selects 2D.
     */
    public static FullscreenViewMode afterToggle(
        final FullscreenViewMode current,
        final FullscreenViewMode clicked
    ) {
        if (clicked == null || clicked == TWO_D) {
            return TWO_D;
        }
        return current == clicked ? TWO_D : clicked;
    }

    /**
     * Whether this mode can be selected under the current map state. 2D is always available;
     * 2.5D needs the live oblique surface, and Full 3D also needs the GPU renderer.
     */
    public boolean available(final boolean obliqueAvailable, final boolean gpuDisabled) {
        if (!oblique) {
            return true;
        }
        return obliqueAvailable && !(full3d && gpuDisabled);
    }
}
