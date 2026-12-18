package cn.net.rms.confluxmap.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.fail;

import cn.net.rms.confluxmap.core.net.CorrectionProfile;
import cn.net.rms.confluxmap.core.net.Proto;
import cn.net.rms.confluxmap.core.util.ChunkRegionSlice;
import cn.net.rms.confluxmap.server.RegionSummaryService.RegionPageKey;
import cn.net.rms.confluxmap.server.RegionSummaryService.RegionPageResult;
import cn.net.rms.confluxmap.server.RegionSummaryService.RegionPageTask;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

final class RegionPageRetryTest {
    private final RegionPageKey key = new RegionPageKey(
        null, 0, new ChunkRegionSlice(0, 0, 0, 0, 15, 15), true, CorrectionProfile.OVERLAY_V4
    );
    private final Map<RegionPageKey, RegionPageTask> tasks = new LinkedHashMap<>(4, 0.75f, true);

    @ParameterizedTest
    @CsvSource({"11, 20", "10, 21"})
    void aSourceChangeLeavesTheRequestPendingAndAllowsAFreshPage(
        final long mtimeAfter, final long epochAfter
    ) {
        final RegionPageResult fresh = new RegionPageResult(
            Proto.PATCH_MODE_ABSOLUTE, 1L, new byte[0], mtimeAfter, epochAfter,
            SyncPerformanceMonitor.CumulativeWork.NONE, SyncPerformanceMonitor.CumulativeWork.NONE
        );
        final RegionPageTask stale = new RegionPageTask(
            CompletableFuture.completedFuture(fresh).thenApply(result -> {
                RegionSummaryService.requireUnchangedRegionSource(10L, mtimeAfter, 20L, epochAfter);
                return result;
            }), 1L
        );
        tasks.put(key, stale);

        assertNull(RegionSummaryService.pollRegionPage(tasks, key, stale, 0,
            result -> fail("A discarded build must not reach the freshness check")));
        assertFalse(tasks.containsKey(key));

        final RegionPageTask rebuilt = tasks.computeIfAbsent(key, ignored -> new RegionPageTask(
            CompletableFuture.completedFuture(fresh).thenApply(result -> {
                RegionSummaryService.requireUnchangedRegionSource(
                    mtimeAfter, mtimeAfter, epochAfter, epochAfter
                );
                return result;
            }), 2L
        ));
        assertSame(fresh, RegionSummaryService.pollRegionPage(tasks, key, rebuilt, 0, result -> true));
        assertSame(rebuilt, tasks.get(key));
    }

    @Test
    void deterministicFailureStillCachesUnavailable() {
        final RegionPageTask failed = new RegionPageTask(
            CompletableFuture.failedFuture(new IllegalStateException("deterministic build failure")), 1L
        );
        tasks.put(key, failed);

        final RegionPageResult degraded = RegionSummaryService.pollRegionPage(tasks, key, failed, 0,
            result -> fail("An unavailable page does not have a source version"));
        assertEquals(Proto.PATCH_MODE_UNAVAILABLE, degraded.mode());
        final RegionPageTask cached = tasks.get(key);
        assertNotSame(failed, cached);
        assertSame(degraded, RegionSummaryService.pollRegionPage(tasks, key, cached, 0,
            result -> fail("A cached unavailable page does not have a source version")));
    }
}
