package cn.net.rms.confluxmap.core.navigation;

import static cn.net.rms.confluxmap.core.model.DimensionId.NETHER;
import static cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.WorldStorageMigration;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard.Session;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TravelStoreAsyncTest {
    private static TravelNode node(final String name, final DimensionId dimension, final int x) {
        return new TravelNode(UUID.randomUUID(), name, TravelNode.Kind.PORTAL, dimension, x, 64, 0);
    }

    @Test
    void acceptedUpdatesSurviveSingleThreadIoExecutorShutdown(@TempDir final Path root) throws Exception {
        final MapExecutors executors = new MapExecutors(1);
        final Logger logger = LogManager.getLogger("travel-store-async");
        final WorldIdentity world = new WorldIdentity("local", "async-exit");
        final Session session = new Session(1, world, OVERWORLD);
        final CountDownLatch ioStarted = new CountDownLatch(1);
        final CountDownLatch releaseIo = new CountDownLatch(1);
        try {
            final TravelStore store = new TravelStore(root, executors.io(), logger);
            store.onSessionChanged(session);
            executors.io().execute(() -> {
                ioStarted.countDown();
                try {
                    releaseIo.await(5, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(ioStarted.await(5, TimeUnit.SECONDS));

            final TravelNode a = node("A", OVERWORLD, 100);
            final TravelNode b = node("B", NETHER, 12);
            final TravelNode c = new TravelNode(
                UUID.randomUUID(), "C", TravelNode.Kind.HOLE, NETHER, 40, 80, 0
            );
            final TravelNetwork first = TravelNetwork.EMPTY.save(a, null);
            final TravelNetwork second = first.save(b, a.id());
            final TravelNetwork third = second.save(c, null);
            assertTrue(store.update(world, store.network(), first));
            assertTrue(store.update(world, store.network(), second));
            assertTrue(store.update(world, store.network(), third));
            assertSame(third, store.network());

            releaseIo.countDown();
            executors.shutdown(5000L);

            assertFalse(store.consumeWriteFailure());
            assertFalse(store.consumeWriteFailureAlert());
            final TravelStore verify = new TravelStore(root, Runnable::run, logger);
            verify.onSessionChanged(session);
            final TravelNetwork saved = verify.network();
            assertEquals(3, saved.nodes().size());
            assertEquals(a, saved.nodes().get(a.id()));
            assertEquals(b, saved.partner(a.id()));
            assertEquals(a, saved.partner(b.id()));
            assertEquals(c, saved.nodes().get(c.id()));
            assertFalse(saved.hasUnpaired(), "paired portal nodes must reload without a dangling unpaired state");
        } finally {
            releaseIo.countDown();
            executors.shutdown(5000L);
        }
    }

    @Test
    void rejectedIoSubmissionIsReportedAndLeavesMemoryUnchanged(@TempDir final Path root) {
        final ExecutorService rejected = Executors.newSingleThreadExecutor();
        rejected.shutdown();
        final Logger logger = LogManager.getLogger("travel-store-reject");
        final WorldIdentity world = new WorldIdentity("local", "rejected");
        final TravelStore store = new TravelStore(root, rejected, logger);
        store.onSessionChanged(new Session(1, world, OVERWORLD));
        final TravelNetwork before = store.network();
        final TravelNetwork next = before.save(node("A", OVERWORLD, 100), null);

        assertFalse(store.update(world, before, next));
        assertSame(before, store.network());
        assertTrue(store.consumeWriteFailure());
        assertTrue(store.consumeWriteFailureAlert());
        assertFalse(store.consumeWriteFailure());
        assertTrue(Files.notExists(WorldStorageMigration.file(root, world, ".json", logger)));
    }

    @Test
    void sessionSwitchAwaitsAcceptedWritesAndPreservesIsolationReadOnlyAndStaleEditorGuards(
        @TempDir final Path root
    ) throws Exception {
        final ExecutorService io = Executors.newSingleThreadExecutor();
        try {
            final Logger logger = LogManager.getLogger("travel-store-isolation");
            final TravelStore store = new TravelStore(root, io, logger);
            final WorldIdentity a = new WorldIdentity("local", "a");
            final WorldIdentity b = new WorldIdentity("local", "b");
            store.onSessionChanged(new Session(1, a, OVERWORLD));
            final TravelNode nodeA = node("A", OVERWORLD, 100);
            final TravelNode nodeB = node("B", NETHER, 12);
            final TravelNetwork first = TravelNetwork.EMPTY.save(nodeA, null);
            final TravelNetwork second = first.save(nodeB, nodeA.id());
            assertTrue(store.update(a, store.network(), first));
            assertTrue(store.update(a, store.network(), second));

            store.onSessionChanged(new Session(2, b, OVERWORLD));
            assertTrue(store.network().nodes().isEmpty());
            assertFalse(store.update(a, store.network(), first), "old world editor cannot write into b");

            store.onSessionChanged(new Session(3, a, OVERWORLD));
            assertEquals(2, store.network().nodes().size());
            assertEquals(nodeB, store.network().partner(nodeA.id()));
            assertFalse(store.update(a, first, TravelNetwork.EMPTY), "stale editor update must be rejected");
            assertEquals(2, store.network().nodes().size());

            final Path pathB = WorldStorageMigration.file(root, b, ".json", logger);
            final String newer = "{\"schemaVersion\":2,\"nodes\":[]}";
            Files.writeString(pathB, newer);
            store.onSessionChanged(new Session(4, b, OVERWORLD));
            assertFalse(store.writable());
            assertFalse(store.update(b, store.network(), first));
            assertEquals(newer, Files.readString(pathB));
        } finally {
            io.shutdown();
            assertTrue(io.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
