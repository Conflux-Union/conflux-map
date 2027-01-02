package cn.net.rms.confluxmap.api;

import java.util.function.Consumer;

/**
 * Subscription surface for one mod lifecycle event. Registration is safe from any thread;
 * the mod fires events on the client main thread unless a method documents otherwise, and
 * listeners must not throw - one throwing listener would abort the remaining notifications
 * of that event.
 *
 * @param <T> event payload type; an immutable snapshot unless the event documents a
 *            mutable request payload
 */
@ApiStatus.Experimental
public interface Event<T> {
    /**
     * Registers a listener and returns a handle whose {@link EventRegistration#close()}
     * unregisters it. The handle is {@link AutoCloseable}; closing it twice is a no-op.
     *
     * @throws NullPointerException if {@code listener} is {@code null}
     */
    EventRegistration register(Consumer<T> listener);
}
