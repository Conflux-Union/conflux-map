package cn.net.rms.confluxmap.mc.world;

import static org.junit.jupiter.api.Assertions.assertEquals;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ClientSessionCoordinatorTest {
    private static final SessionGuard.Session SESSION = new SessionGuard.Session(
        7L, WorldIdentity.singleplayer("world"), DimensionId.OVERWORLD
    );

    @Test
    void runsPersistResetRenderAndExternalApiInStrictPhaseOrder() {
        final List<String> events = new ArrayList<>();
        final ClientSessionCoordinator coordinator = new ClientSessionCoordinator(task -> {
            events.add("render-thread:post");
            task.run();
        });
        coordinator
            .addPersistStep(session -> events.add("persist:region-cache"))
            .addPersistStep(session -> events.add("persist:waypoints"))
            .addResetStep(session -> events.add("reset:chunk-capture"))
            .addResetStep(session -> events.add("reset:tile-service"))
            .addRenderCleanup(() -> events.add("render:entity-icons"))
            .addRenderCleanup(() -> events.add("render:browse-sessions"))
            .addRenderCleanup(() -> events.add("render:tile-textures"));
        coordinator.bindExternalApi(session -> events.add("api:session"));

        coordinator.onSessionChanged(SESSION);

        assertEquals(
            List.of(
                "persist:region-cache",
                "persist:waypoints",
                "reset:chunk-capture",
                "reset:tile-service",
                "render-thread:post",
                "render:entity-icons",
                "render:browse-sessions",
                "render:tile-textures",
                "api:session"
            ),
            events
        );
    }

    @Test
    void batchesMultipleRenderCleanupsIntoOneRenderThreadDelivery() {
        final List<Runnable> postedTasks = new ArrayList<>();
        final List<String> cleanups = new ArrayList<>();
        final ClientSessionCoordinator coordinator = new ClientSessionCoordinator(postedTasks::add)
            .addRenderCleanup(() -> cleanups.add("icons"))
            .addRenderCleanup(() -> cleanups.add("browse"))
            .addRenderCleanup(() -> cleanups.add("textures"));

        coordinator.onSessionChanged(SESSION);

        assertEquals(1, postedTasks.size(), "all render cleanups must share one delivery");
        assertEquals(List.of(), cleanups, "cleanups wait for the posted render-thread task");

        postedTasks.get(0).run();

        assertEquals(List.of("icons", "browse", "textures"), cleanups);
    }

    @Test
    void postsNothingWhenNoRenderCleanupsAreRegistered() {
        final List<Runnable> postedTasks = new ArrayList<>();
        final ClientSessionCoordinator coordinator = new ClientSessionCoordinator(postedTasks::add);
        coordinator.bindExternalApi(session -> { });

        coordinator.onSessionChanged(SESSION);

        assertEquals(0, postedTasks.size());
    }

    @Test
    void throwingCleanupDoesNotSkipLaterGpuReleasesOrPhases() {
        final List<String> events = new ArrayList<>();
        final ClientSessionCoordinator coordinator = new ClientSessionCoordinator(Runnable::run)
            .addPersistStep(session -> {
                events.add("persist:throw");
                throw new IllegalStateException("persist boom");
            })
            .addPersistStep(session -> events.add("persist:ok"))
            .addResetStep(session -> events.add("reset:ok"))
            .addRenderCleanup(() -> {
                events.add("render:throw");
                throw new IllegalStateException("cleanup boom");
            })
            .addRenderCleanup(() -> events.add("render:gpu-release"));
        coordinator.bindExternalApi(session -> events.add("api:notified"));

        coordinator.onSessionChanged(SESSION);

        assertEquals(
            List.of("persist:throw", "persist:ok", "reset:ok", "render:throw", "render:gpu-release", "api:notified"),
            events
        );
    }
}
