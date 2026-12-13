package cn.net.rms.confluxmap.mc.render;

/**
 * The per-frame decision behind {@link TileTextureManager}'s protocol: the frame work - the
 * drawn-set roll and the relight pass - runs once per frame, while every protocol call drains
 * uploads and evicts. The owner call ({@link #beginFrame}) always carries the frame work; a
 * joiner ({@link #joinFrame}) carries it in every frame the owner missed, which happen on 26.1+
 * whenever the GUI is hidden (the HUD element that owns the frame is skipped then).
 *
 * <p>No version-independent frame counter exists, so the frame boundary is the call order:
 * the owner runs at most once per frame and before any joiner, and the joiner at most once per
 * frame (a later call takes the manager's upload-only entry). A joiner that finds the owner's
 * call leaves the work to it and forgets that call, so the next joiner without a fresh owner
 * call finds an owner-less frame. The first frame after the owner stops is the one exception:
 * its joiner still sees the previous frame's owner call, and that frame goes unrolled.
 */
final class TileFrameGate {

    /** Whether the owner served the frame the next joiner call belongs to. */
    private boolean ownerServedFrame;

    /** The owner call; the frame work itself is the caller's. */
    void beginFrame() {
        ownerServedFrame = true;
    }

    /** True when this joiner call must carry the frame work: no owner served its frame. */
    boolean joinFrame() {
        if (ownerServedFrame) {
            ownerServedFrame = false;
            return false;
        }
        return true;
    }
}
