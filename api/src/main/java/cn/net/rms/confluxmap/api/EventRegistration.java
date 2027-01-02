package cn.net.rms.confluxmap.api;

/**
 * Handle returned by {@link Event#register} and {@link MarkerApi#registerProvider}.
 * Closing it unregisters the listener or provider; closing twice is a no-op.
 * Implementations should hold the handle for the lifetime of their integration and close
 * it when their mod disables.
 */
@ApiStatus.Experimental
public interface EventRegistration extends AutoCloseable {
    @Override
    void close();
}
