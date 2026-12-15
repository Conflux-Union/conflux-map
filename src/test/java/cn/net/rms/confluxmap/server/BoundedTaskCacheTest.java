package cn.net.rms.confluxmap.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class BoundedTaskCacheTest {
    private static final long IDLE_TTL = 100L;

    private final LinkedHashMap<String, Task> tasks = new LinkedHashMap<>(4, 0.75f, true);
    private final BoundedTaskCache<Task> cache = new BoundedTaskCache<>(
        tasks, 2, IDLE_TTL, Task::future, Task::lastRequestedAtNanos
    );

    @Test
    void tickCancelsAnActiveTaskOnlyAfterItExceedsTheIdleTtl() {
        synchronized (tasks) {
            final Task idle = new Task(new CompletableFuture<>(), 0L);
            tasks.put("idle", idle);
            tasks.put("fresh", new Task(new CompletableFuture<>(), 1L));

            cache.evict(IDLE_TTL);
            assertEquals(List.of("idle", "fresh"), List.copyOf(tasks.keySet()));
            assertFalse(idle.future().isDone());

            cache.evict(IDLE_TTL + 1);
            assertEquals(List.of("fresh"), List.copyOf(tasks.keySet()));
            assertTrue(idle.future().isCancelled());
        }
    }

    @Test
    void tickTrimsOverflowInAccessOrderWithoutEvictingFreshActiveTasks() {
        synchronized (tasks) {
            final Task active = new Task(new CompletableFuture<>(), 0L);
            tasks.put("active", active);
            tasks.put("recently accessed", new Task(CompletableFuture.completedFuture(null), 0L));
            tasks.put("least recently accessed", new Task(CompletableFuture.completedFuture(null), 0L));
            tasks.get("recently accessed");

            cache.evict(IDLE_TTL);

            assertEquals(List.of("active", "recently accessed"), List.copyOf(tasks.keySet()));
            assertFalse(active.future().isDone());
        }
    }

    @Test
    void admissionPreservesFreshActiveTasksAndReclaimsAnExpiredSlot() {
        synchronized (tasks) {
            final Task first = new Task(new CompletableFuture<>(), 0L);
            final Task second = new Task(new CompletableFuture<>(), 1L);
            tasks.put("first", first);
            tasks.put("second", second);

            assertFalse(cache.makeCapacity(IDLE_TTL));
            assertEquals(List.of("first", "second"), List.copyOf(tasks.keySet()));
            assertFalse(first.future().isDone());
            assertFalse(second.future().isDone());

            assertTrue(cache.makeCapacity(IDLE_TTL + 1));
            assertEquals(List.of("second"), List.copyOf(tasks.keySet()));
            assertTrue(first.future().isCancelled());
            assertFalse(second.future().isDone());
        }
    }

    @Test
    void admissionCanEvictACompletedTaskAtTheLimit() {
        synchronized (tasks) {
            final Task active = new Task(new CompletableFuture<>(), 0L);
            tasks.put("active", active);
            tasks.put("completed", new Task(CompletableFuture.completedFuture(null), 0L));

            cache.evict(IDLE_TTL);
            assertEquals(List.of("active", "completed"), List.copyOf(tasks.keySet()));
            assertTrue(cache.makeCapacity(IDLE_TTL));
            assertEquals(List.of("active"), List.copyOf(tasks.keySet()));
            assertFalse(active.future().isDone());
        }
    }

    private record Task(CompletableFuture<Void> future, long lastRequestedAtNanos) {
    }
}
