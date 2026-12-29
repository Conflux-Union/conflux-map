package cn.net.rms.confluxmap.server;

import cn.net.rms.confluxmap.ConfluxMapMod;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

/** One low-priority task per server session. Cancellation is observed between chunks/files. */
final class WebSurfaceJobs implements AutoCloseable {
    private final ExecutorService worker;

    WebSurfaceJobs() {
        this(Thread.MIN_PRIORITY);
    }

    WebSurfaceJobs(int priority) {
        worker = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "confluxmap-web-surface");
            thread.setDaemon(true);
            thread.setPriority(priority);
            return thread;
        });
    }
    private WebSurfaceCache.Progress running;
    private String state = "Idle";

    synchronized boolean submit(WebSurfaceCache cache, List<String> dimensions, WebSurfaceCache.Area area,
                                IntSupplier rate, Consumer<String> notify) {
        if (running != null || worker.isShutdown()) return false;
        var progress = new WebSurfaceCache.Progress(rate);
        running = progress;
        state = area == null ? "Exporting" : "Generating";
        worker.execute(() -> {
            String result = "Failed, see server log";
            try {
                if (area == null) {
                    var zip = cache.export(dimensions, progress);
                    result = zip == null ? "No current cache to export"
                        : "Saved <world>/confluxmap/exports/" + zip.getFileName();
                } else {
                    cache.generate(dimensions, area, progress);
                    progress.check();
                    result = "Generation finished";
                }
            } catch (CancellationException cancelled) {
                result = "Cancelled";
            } catch (IOException | RuntimeException error) {
                ConfluxMapMod.LOGGER.error("[ConfluxMap] web surface task failed", error);
                result = "Failed, see server log";
            } catch (Error error) {
                ConfluxMapMod.LOGGER.error("[ConfluxMap] web surface task failed", error);
                throw error;
            } finally {
                String message;
                boolean deliver;
                synchronized (this) {
                    state = message = report(result, progress);
                    running = null;
                    deliver = !worker.isShutdown();
                }
                if (deliver) {
                    ConfluxMapMod.LOGGER.info("[ConfluxMap] {}", message);
                    notify.accept(message);
                }
            }
        });
        return true;
    }

    private static String report(String status, WebSurfaceCache.Progress p) {
        return status + " · files checked " + p.visited + " · regions written " + p.written
            + " · chunks " + p.chunks + " · skipped " + p.skipped;
    }

    synchronized String status() { return running == null ? state : report(state, running); }

    synchronized boolean cancel() {
        if (running == null) return false;
        running.cancelled = true;
        state = "Cancelling";
        return true;
    }

    @Override public synchronized void close() {
        cancel();
        worker.shutdown();
    }
}
