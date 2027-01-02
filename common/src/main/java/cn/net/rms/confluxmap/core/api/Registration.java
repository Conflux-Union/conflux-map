package cn.net.rms.confluxmap.core.api;

import cn.net.rms.confluxmap.api.EventRegistration;
import java.util.Objects;

/** Idempotent {@link EventRegistration} handle for event listeners and marker providers. */
final class Registration implements EventRegistration {
    private final Runnable unregister;
    private boolean closed;

    Registration(final Runnable unregister) {
        this.unregister = Objects.requireNonNull(unregister, "unregister");
    }

    @Override
    public synchronized void close() {
        if (!closed) {
            closed = true;
            unregister.run();
        }
    }
}
