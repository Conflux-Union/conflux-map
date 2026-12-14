package cn.net.rms.confluxmap.core.net;

import java.util.Objects;

/** Reuses the bounded viewport wire format with an independent subscription lifetime. */
public record TimingSubscribeC2S(LoadStateSubscribeC2S viewport) implements Message {
    public static final int MAX_SIDE = 64;

    public TimingSubscribeC2S {
        Objects.requireNonNull(viewport, "viewport");
    }

    @Override
    public int typeId() {
        return Proto.MSG_TIMING_SUBSCRIBE_C2S;
    }
}
