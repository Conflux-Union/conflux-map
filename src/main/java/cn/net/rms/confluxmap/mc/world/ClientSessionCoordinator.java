package cn.net.rms.confluxmap.mc.world;

import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Single session-tracker listener that drives every per-session transition in four explicit,
 * ordered phases instead of a loose chain of independent listeners:
 *
 * <ol>
 *   <li>{@link #onPersistAndRotate} - flush and rotate the persistent world stores before any
 *       in-memory owner is reset, so dirty data still lands in the outgoing namespace;</li>
 *   <li>{@link #onResetSessionState} - reset every in-memory session owner against the new
 *       session;</li>
 *   <li>{@link #onReleaseRenderResources} - drop render-thread resources in a single
 *       render-thread delivery; every registered cleanup runs inside that one task;</li>
 *   <li>{@link #onNotifyExternalApi} - notify third-party plugins last, so they can never observe
 *       a session before the mod's own modules have applied it.</li>
 * </ol>
 */
public final class ClientSessionCoordinator {
    private final List<Consumer<SessionGuard.Session>> persistSteps = new ArrayList<>();
    private final List<Consumer<SessionGuard.Session>> resetSteps = new ArrayList<>();
    private final List<Runnable> renderCleanups = new ArrayList<>();
    private final Consumer<Runnable> renderThreadExecutor;
    private Consumer<SessionGuard.Session> externalApiNotifier = session -> {
    };

    public ClientSessionCoordinator(final Consumer<Runnable> renderThreadExecutor) {
        this.renderThreadExecutor = Objects.requireNonNull(
            renderThreadExecutor, "renderThreadExecutor"
        );
    }

    /** Registers a phase-1 action: persist and rotate a world store for the session change. */
    public ClientSessionCoordinator addPersistStep(final Consumer<SessionGuard.Session> step) {
        persistSteps.add(Objects.requireNonNull(step, "step"));
        return this;
    }

    /** Registers a phase-2 action: reset an in-memory session owner. */
    public ClientSessionCoordinator addResetStep(final Consumer<SessionGuard.Session> step) {
        resetSteps.add(Objects.requireNonNull(step, "step"));
        return this;
    }

    /**
     * Registers a phase-3 cleanup. All cleanups registered here are released by one render-thread
     * task per session change; later GPU pools can hook in with a single call.
     */
    public ClientSessionCoordinator addRenderCleanup(final Runnable cleanup) {
        renderCleanups.add(Objects.requireNonNull(cleanup, "cleanup"));
        return this;
    }

    /** Binds the phase-4 public API notification (last in every session transition). */
    public void bindExternalApi(final Consumer<SessionGuard.Session> notifier) {
        this.externalApiNotifier = Objects.requireNonNull(notifier, "notifier");
    }

    /** Runs all four phases in order for one session start, end or change. */
    public void onSessionChanged(final SessionGuard.Session session) {
        onPersistAndRotate(session);
        onResetSessionState(session);
        onReleaseRenderResources(session);
        onNotifyExternalApi(session);
    }


    /** Phase 1: flush persistent stores and rotate them onto the session's namespace. */
    public void onPersistAndRotate(final SessionGuard.Session session) {
        for (final Consumer<SessionGuard.Session> step : persistSteps) {
            step.accept(session);
        }
    }

    /** Phase 2: reset in-memory session state for the new session. */
    public void onResetSessionState(final SessionGuard.Session session) {
        for (final Consumer<SessionGuard.Session> step : resetSteps) {
            step.accept(session);
        }
    }

    /**
     * Phase 3: release every render-thread resource in one single render-thread delivery instead
     * of one delivery per resource owner.
     */
    public void onReleaseRenderResources(final SessionGuard.Session session) {
        if (renderCleanups.isEmpty()) {
            return;
        }
        final List<Runnable> cleanups = List.copyOf(renderCleanups);
        renderThreadExecutor.accept(() -> {
            for (final Runnable cleanup : cleanups) {
                cleanup.run();
            }
        });
    }

    /** Phase 4: notify the public API, structurally last. */
    public void onNotifyExternalApi(final SessionGuard.Session session) {
        externalApiNotifier.accept(session);
    }
}
