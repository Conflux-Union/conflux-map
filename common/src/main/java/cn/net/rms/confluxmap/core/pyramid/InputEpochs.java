package cn.net.rms.confluxmap.core.pyramid;

import java.util.concurrent.atomic.AtomicLongArray;

/**
 * §3.3 global presentation-epoch counters. A presentation change bumps one number instead of
 * clearing any cache; nodes discover staleness by comparing their {@link TileNode#composedInputs}
 * snapshot against {@link #epoch} at compose time - no collection is ever walked.
 */
public final class InputEpochs {
    public enum Input { MAP_COLOR_STYLE, VOID_COLUMN_COLOR, LIGHTING, VIEW_MODE }

    private final AtomicLongArray epochs = new AtomicLongArray(Input.values().length);

    /** The current version of one input domain; volatile read. */
    public long epoch(final Input input) {
        return epochs.get(input.ordinal());
    }

    /** Bumps one input domain; everything composed under the old epoch re-composes lazily. */
    public void bump(final Input input) {
        epochs.incrementAndGet(input.ordinal());
    }
}
