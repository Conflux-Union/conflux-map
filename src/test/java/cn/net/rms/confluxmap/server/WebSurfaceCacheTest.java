package cn.net.rms.confluxmap.server;

import cn.net.rms.confluxmap.core.net.SummaryCodec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.zip.ZipFile;
import net.minecraft.server.command.ServerCommandSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WebSurfaceCacheTest {
    private static final String DIM = "minecraft:overworld", OTHER = "mod:moon/far";

    @Test void commandTreeParsesConsoleArgumentsAndNamespacedDimensions() {
        // DimensionArgument initializes Level's example dimension keys when the tree is built.
        //#if MC>=260100
        //$$ net.minecraft.SharedConstants.tryDetectVersion();
        //$$ net.minecraft.server.Bootstrap.bootStrap();
        //#elseif MC<11800
        net.minecraft.SharedConstants.createGameVersion();
        net.minecraft.Bootstrap.initialize();
        //#endif
        var dispatcher = new com.mojang.brigadier.CommandDispatcher<ServerCommandSource>();
        var root = com.mojang.brigadier.builder.LiteralArgumentBuilder.<ServerCommandSource>literal("confluxmap");
        var operatorAllowed = new java.util.concurrent.atomic.AtomicBoolean(true);
        // The named jars listed below need Fabric access changes to initialise the example dimension registry.
        // Use the vanilla ID reader here. The actual dimension lookup needs a running server.
        //#if MC==11802 || MC==12001 || MC==12109 || MC==12111
        //$$ com.mojang.brigadier.arguments.ArgumentType<net.minecraft.util.Identifier> id =
        //$$     net.minecraft.util.Identifier::fromCommandInput;
        //$$ assertNotSame(root.getRequirement(), WebSurfaceCommands.node(null, id).getRequirement());
        //$$ root.then(WebSurfaceCommands.node(null, id, ignored -> operatorAllowed.get()));
        //#else
        assertNotSame(root.getRequirement(), WebSurfaceCommands.node(null).getRequirement());
        root.then(WebSurfaceCommands.nodeWithRequirement(null, ignored -> operatorAllowed.get()));
        //#endif
        dispatcher.register(root);
        for (var args : List.of("generate all full", "generate minecraft:overworld radius 0 0 512",
                "generate mod:moon/far rect -64 -48 127 63", "export minecraft:the_end", "export all",
                "status", "cancel")) {
            var parsed = dispatcher.parse("confluxmap surface " + args, null);
            assertFalse(parsed.getReader().canRead(), args);
            assertNotNull(parsed.getContext().getCommand(), args);
        }
        operatorAllowed.set(false);
        assertNull(dispatcher.parse("confluxmap surface status", null).getContext().getCommand());
        assertNull(dispatcher.parse("confluxmap surface generate all full", null).getContext().getCommand());
        operatorAllowed.set(true);
        for (var args : List.of("generate all radius 0 0 -1", "generate all rect 0 1", "export")) {
            var parsed = dispatcher.parse("confluxmap surface " + args, null);
            assertNull(parsed.getContext().getCommand(), args);
        }
    }

    private static Path fixture(Path root, String dimension, int x, int z) throws IOException {
        Path file = RegionStoragePaths.mcaFile(root, dimension, x*2, z*2);
        Files.createDirectories(file.getParent());
        AnvilMcaScannerTest.writeRegion(file, AnvilMcaScannerTest.generatedStoneChunk(), 0,0, 1,0, 0,1, 31,31);
        return file;
    }

    @Test void shapesIncludeIntersectingChunksNotJustCenters() {
        var area = WebSurfaceCache.Area.circle(-1, -1, 1);
        assertTrue(area.intersects(-1,-1,16));
        assertTrue(area.intersects(0,-1,16));
        assertFalse(area.intersects(0,0,16));
        assertFalse(area.intersects(-2,0,16));
        assertTrue(WebSurfaceCache.Area.rectangle(30,3,16,0).intersects(1,0,16));
        assertFalse(WebSurfaceCache.Area.rectangle(30,3,16,0).intersects(0,0,16));
        assertThrows(IllegalArgumentException.class, () -> WebSurfaceCache.Area.circle(0,0,-1));
    }

    @Test void croppedCacheFeedsWebScansAndCanBeCompleted(@TempDir Path root) throws Exception {
        var disk = new SummaryDiskCache(root);
        var source = new ChunkSummarizer();
        var cache = new WebSurfaceCache(root,disk,source);
        Path path = fixture(root,DIM,-1,-1);
        long stamp = Files.getLastModifiedTime(path).toMillis();
        var p = new WebSurfaceCache.Progress();
        cache.generate(List.of(DIM), WebSurfaceCache.Area.circle(-512,-512,0), p);
        assertEquals(1,p.chunks);
        var subset = disk.loadCurrent(DIM,-2,-2,stamp);
        assertNotNull(subset);
        assertTrue(subset.sourceMcaMtimeMs() < 0);
        assertTrue(subset.chunks()[0].generated());
        assertFalse(subset.chunks()[1].generated());
        assertNull(disk.load(DIM,-1,-1));
        var web = WebSurfaceCache.scanWithCache(new AnvilMcaScanner(false),disk,DIM,path,-1,-1,stamp,0,source,null);
        assertTrue(web.region(-2,-2).chunks()[1].generated());
        assertArrayEquals(subset.chunks()[0].columns(),web.region(-2,-2).chunks()[0].columns());
        cache.generate(List.of(DIM),WebSurfaceCache.Area.rectangle(-490,-511,-496,-510),new WebSurfaceCache.Progress());
        assertTrue(disk.load(DIM,-2,-2).chunks()[1].generated());
        assertTrue(disk.load(DIM,-2,-2).chunks()[0].generated());
        assertFalse(disk.load(DIM,-2,-2).chunks()[16].generated());
        cache.generate(List.of(DIM), WebSurfaceCache.Area.ALL,new WebSurfaceCache.Progress());
        assertNotNull(disk.loadCurrentCompleteSampled(DIM,-2,-2,stamp,0));
        assertTrue(disk.load(DIM,-1,-1).chunks()[255].generated());
        p = new WebSurfaceCache.Progress();
        cache.generate(List.of(DIM), WebSurfaceCache.Area.ALL,p);
        assertEquals(0,p.written);
        assertEquals(stamp, Files.getLastModifiedTime(path).toMillis());
    }

    @Test void oneJobAtATimeAndCancellationKeepsTheWorkerReusable(@TempDir Path root) throws Exception {
        var cache = new WebSurfaceCache(root,new SummaryDiskCache(root),new ChunkSummarizer());
        fixture(root,DIM,0,0);
        var dims = List.of(DIM);
        var started = new java.util.concurrent.CompletableFuture<Void>();
        var proceed = new java.util.concurrent.CompletableFuture<Integer>();
        var finished = new java.util.concurrent.CompletableFuture<String>();
        var runtimeFailed = new java.util.concurrent.CompletableFuture<String>();
        var errorFailed = new java.util.concurrent.CompletableFuture<String>();
        var retried = new java.util.concurrent.CompletableFuture<String>();
        var exported = new java.util.concurrent.CompletableFuture<String>();
        // Synchronize on the rate callback, independently of idle-CPU scheduling on busy build hosts.
        var jobs = new WebSurfaceJobs(Thread.NORM_PRIORITY);
        try (jobs) {
            assertTrue(jobs.submit(cache,dims,WebSurfaceCache.Area.ALL,()->{
                started.complete(null);
                return proceed.join();
            },finished::complete));
            started.get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertFalse(jobs.submit(cache,dims,null,()->4000,finished::complete));
            assertTrue(jobs.cancel());
            proceed.complete(4000);
            assertTrue(finished.get(10, java.util.concurrent.TimeUnit.SECONDS).startsWith("Cancelled"));

            // RuntimeException and Error must both clear running in finally so the worker never wedges.
            List<String> failingDims = new java.util.AbstractList<>() {
                @Override public String get(int index) { throw new IllegalStateException("boom"); }
                @Override public int size() { return 1; }
            };
            assertTrue(jobs.submit(cache,failingDims,WebSurfaceCache.Area.ALL,()->4000,runtimeFailed::complete));
            assertTrue(runtimeFailed.get(10, java.util.concurrent.TimeUnit.SECONDS).startsWith("Failed"));
            assertTrue(jobs.submit(cache,dims,WebSurfaceCache.Area.ALL,()->{
                throw new AssertionError("fatal");
            },errorFailed::complete));
            assertTrue(errorFailed.get(10, java.util.concurrent.TimeUnit.SECONDS).startsWith("Failed"));
            assertTrue(jobs.status().startsWith("Failed"));

            assertTrue(jobs.submit(cache,dims,WebSurfaceCache.Area.ALL,()->4000,retried::complete));
            assertTrue(retried.get(10, java.util.concurrent.TimeUnit.SECONDS).contains("chunks 4"));
            assertTrue(jobs.submit(cache,dims,null,()->4000,exported::complete));
            assertTrue(exported.get(10, java.util.concurrent.TimeUnit.SECONDS).contains("<world>/confluxmap/exports/"));
        } finally {
            proceed.complete(4000);
        }
        assertFalse(jobs.submit(cache,dims,null,()->4000,finished::complete));
    }

    @Test void exportsOnlyCurrentSurfaceAndChosenDimensions(@TempDir Path root) throws Exception {
        var cache = new WebSurfaceCache(root,new SummaryDiskCache(root),new ChunkSummarizer());
        var primary = fixture(root,DIM,0,0);
        fixture(root,OTHER,2,2);
        var dims = List.of(DIM,OTHER);
        cache.generate(dims, WebSurfaceCache.Area.ALL,new WebSurfaceCache.Progress());
        for (var selected : List.of(List.of(DIM), dims)) {
            var p = new WebSurfaceCache.Progress();
            Path out = cache.export(selected,p);
            assertEquals(4L*selected.size(),p.chunks);
            try (var zip = new ZipFile(out.toFile())) {
                assertNotNull(zip.getEntry("manifest.json"));
                assertEquals(selected.size()*2+1,zip.size());
                assertEquals(selected.size()==2,zip.stream().anyMatch(e -> e.getName().contains("mod_moon_far")));
                for (var item : zip.stream().filter(e -> !e.getName().equals("manifest.json")).toList()) {
                    assertTrue(item.getName().endsWith(".cfs"));
                    assertNotNull(SummaryCodec.decode(zip.getInputStream(item).readAllBytes()));
                }
            }
        }
        Files.setLastModifiedTime(primary, FileTime.fromMillis(Files.getLastModifiedTime(primary).toMillis()+5000));
        assertNull(cache.export(List.of(DIM),new WebSurfaceCache.Progress()));
        var stopped = new WebSurfaceCache.Progress();
        stopped.cancelled = true;
        assertThrows(CancellationException.class, () -> cache.export(dims,stopped));
        assertThrows(CancellationException.class, () -> cache.generate(dims,WebSurfaceCache.Area.ALL,stopped));
        try (var paths = Files.list(root.resolve("confluxmap/exports"))) {
            assertTrue(paths.allMatch(file -> file.toString().endsWith(".zip")));
        }
    }
}
