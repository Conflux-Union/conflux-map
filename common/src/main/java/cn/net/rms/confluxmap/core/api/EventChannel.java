package cn.net.rms.confluxmap.core.api;

import cn.net.rms.confluxmap.api.Event;
import cn.net.rms.confluxmap.api.EventRegistration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Copy-on-write {@link Event} backing channel. Only {@link #register(Consumer)} is part
 * of the public surface; firing and listener inspection stay package-private to the core
 * API implementation.
 */
final class EventChannel<T> implements Event<T> {
    private final List<Consumer<T>> listeners = new ArrayList<>();
    private List<Consumer<T>> snapshot = List.of();

    @Override
    public EventRegistration register(final Consumer<T> listener) {
        Objects.requireNonNull(listener, "listener");
        synchronized (this) {
            listeners.add(listener);
            snapshot = List.copyOf(listeners);
        }
        return new Registration(() -> {
            synchronized (EventChannel.this) {
                listeners.remove(listener);
                snapshot = List.copyOf(listeners);
            }
        });
    }

    synchronized boolean hasListeners() {
        return !listeners.isEmpty();
    }

    void fire(final T event) {
        final List<Consumer<T>> current;
        synchronized (this) {
            current = snapshot;
        }
        for (final Consumer<T> listener : current) {
            listener.accept(event);
        }
    }
}
