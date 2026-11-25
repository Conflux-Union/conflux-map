package cn.net.rms.confluxmap.mc.render;

/**
 * The per-frame decision behind {@link TileTextureManager}'s protocol: of the frame work -
 * the drawn-set roll and the relight pass - one runs per frame, while every protocol call
 * drains uploads and evicts. The frame boundary is the owner call ({@link #beginFrame});
 * a joiner ({@link #joinFrame}) carries the frame work only when no owner opened the frame,
 * so a stretch of owner-less frames rolls on its first join alone. Nothing can distinguish
 * the second join of one frame from the first join of the next, which is why the owner call
 * is a hard part of the contract, not a convenience.
 */
final class TileFrameGate {

    private boolean frameOpened;

    /** The owner call: opens the frame, whose frame work then belongs to this call. */
    void beginFrame() {
        frameOpened = true;
    }

    /** True when this joiner call must carry the frame work (no owner opened this frame). */
    boolean joinFrame() {
        if (frameOpened) {
            return false;
        }
        frameOpened = true;
        return true;
    }
}
