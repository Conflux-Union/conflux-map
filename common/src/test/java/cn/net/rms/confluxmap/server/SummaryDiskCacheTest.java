package cn.net.rms.confluxmap.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.net.SummaryCodec;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SummaryDiskCacheTest {
    @Test
    void completeSampledLoadDistinguishesFullAndPartialSummaries(@TempDir final Path tempDir)
        throws IOException {
        final SummaryDiskCache cache = new SummaryDiskCache(tempDir);
        cache.saveLiveChunk("minecraft:overworld", 35, -46, 123L, chunk(10L, 60));

        assertNull(cache.loadCurrentCompleteSampled(
            "minecraft:overworld", 2, -3, 123L, 4
        ));

        final SummaryCodec.Chunk[] chunks = new SummaryCodec.Chunk[SummaryCodec.CHUNKS];
        Arrays.fill(chunks, chunk(11L, 61));
        cache.save(
            "minecraft:overworld", new SummaryCodec.Region(2, -3, 123L, chunks)
        );

        assertNotNull(cache.loadCurrentCompleteSampled(
            "minecraft:overworld", 2, -3, 123L, 4
        ));
    }

    @Test
    void liveChunksMergeWithinOneRegionAndAChangedMcaInvalidatesOlderSlots(
        @TempDir final Path tempDir
    ) throws IOException {
        final SummaryDiskCache cache = new SummaryDiskCache(tempDir);
        cache.saveLiveChunk("minecraft:overworld", 35, -46, 123L, chunk(10L, 60));
        cache.saveLiveChunk("minecraft:overworld", 36, -46, 123L, chunk(11L, 61));

        SummaryCodec.Region region = cache.load("minecraft:overworld", 2, -3);
        assertEquals(-123L, region.sourceMcaMtimeMs());
        assertEquals(60, region.chunks()[2 * 16 + 3].columns()[0].surfaceY());
        assertEquals(61, region.chunks()[2 * 16 + 4].columns()[0].surfaceY());

        cache.saveLiveChunk("minecraft:overworld", 37, -46, 124L, chunk(12L, 62));

        region = cache.load("minecraft:overworld", 2, -3);
        assertEquals(-124L, region.sourceMcaMtimeMs());
        assertFalse(region.chunks()[2 * 16 + 3].generated());
        assertEquals(62, region.chunks()[2 * 16 + 5].columns()[0].surfaceY());
        assertNotNull(cache.loadCurrent("minecraft:overworld", 2, -3, 124L));
        assertNull(cache.loadCurrent("minecraft:overworld", 2, -3, 123L));
        final SummaryCodec.SampledRegion sampled = cache.loadCurrentSampled(
            "minecraft:overworld", 2, -3, 124L, 4
        );
        assertNotNull(sampled);
        assertEquals(1, sampled.chunks()[2 * 16 + 5].columns().length);
        assertEquals(62, sampled.chunks()[2 * 16 + 5].column(0, 0).surfaceY());
        assertNull(cache.loadCurrentSampled("minecraft:overworld", 2, -3, 123L, 4));
    }

    @Test
    void distinctRegionsDoNotBlockEachOtherUnderStripedLocks(@TempDir final Path tempDir)
        throws Exception {
        final SummaryDiskCache cache = new SummaryDiskCache(tempDir);
        final Path pathA = cache.pathFor("minecraft:overworld", 0, 0);
        final Object lockA = cache.lockFor(pathA);
        int otherRegionX = 1;
        while (cache.lockFor(cache.pathFor("minecraft:overworld", otherRegionX, 0)) == lockA) {
            otherRegionX++;
        }
        final int regionB = otherRegionX;

        final CountDownLatch locked = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            final Future<?> holder = pool.submit(() -> {
                synchronized (lockA) {
                    locked.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            assertTrue(locked.await(5, TimeUnit.SECONDS));

            // While region (0, 0)'s stripe lock is held, regionB must still save and load cleanly.
            cache.saveLiveChunk("minecraft:overworld", regionB * 16 + 3, 4, 555L, chunk(7L, 77));
            final SummaryCodec.Region loaded = cache.load("minecraft:overworld", regionB, 0);
            assertNotNull(loaded);
            assertEquals(-555L, loaded.sourceMcaMtimeMs());
            assertEquals(77, loaded.chunks()[4 * 16 + 3].columns()[0].surfaceY());

            release.countDown();
            holder.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentLiveChunkUpdatesToSameRegionMergeWithoutLostUpdates(@TempDir final Path tempDir)
        throws Exception {
        final SummaryDiskCache cache = new SummaryDiskCache(tempDir);
        final int workers = 8;
        final ExecutorService pool = Executors.newFixedThreadPool(workers);
        final CountDownLatch start = new CountDownLatch(1);
        try {
            final List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < workers; i++) {
                final int localX = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    cache.saveLiveChunk(
                        "minecraft:overworld", localX, 0, 999L, chunk(100L + localX, 50 + localX)
                    );
                    return null;
                }));
            }
            start.countDown();
            for (final Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }

            final SummaryCodec.Region merged = cache.load("minecraft:overworld", 0, 0);
            assertNotNull(merged);
            assertEquals(-999L, merged.sourceMcaMtimeMs());
            for (int i = 0; i < workers; i++) {
                assertTrue(merged.chunks()[i].generated(), "chunk slot " + i + " must not be lost");
                assertEquals(50 + i, merged.chunks()[i].columns()[0].surfaceY());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static SummaryCodec.Chunk chunk(final long revision, final int surfaceY) {
        final SummaryCodec.Column[] columns = new SummaryCodec.Column[SummaryCodec.COLUMNS];
        Arrays.fill(columns, new SummaryCodec.Column(1, surfaceY, 1, 1, 0));
        return new SummaryCodec.Chunk(true, revision, columns);
    }
}
