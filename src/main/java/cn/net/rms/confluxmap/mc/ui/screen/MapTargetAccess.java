package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.core.annotation.AnnotationStore;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.task.SessionGuard;

/**
 * Narrow read-only view of the world/session data the current map target serves. Render
 * helpers consume this through {@link MapFrameContext} instead of reaching back into a
 * {@link FullscreenMapScreen} instance.
 */
interface MapTargetAccess {
    /** Map world backing the currently viewed target, or null while none is available. */
    MapWorld currentMapWorld();

    /** Annotation store for the currently viewed target, or null when browsing has none. */
    AnnotationStore annotationStore();

    /** Whether seed prediction is active for the viewed target and layer. */
    boolean predictionActive(MapLayer layer, SessionGuard.Session session, boolean biomeMode);

    /** True when the viewed target is the live world (not an archived/historical world). */
    boolean viewingLiveWorld();

    /** True when the viewed target is the live session (live world and no timeline node). */
    boolean viewingLiveSession();
}
