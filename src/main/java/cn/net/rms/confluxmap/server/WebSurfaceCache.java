package cn.net.rms.confluxmap.server;

import cn.net.rms.confluxmap.core.net.SummaryCodec;
import cn.net.rms.confluxmap.core.net.TokenBucket;
import com.google.gson.Gson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.IntSupplier;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Warms the same height, colour and light summaries served to web clients. Never loads a level or generates terrain. */
final class WebSurfaceCache {
    private static final Pattern MCA = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca");
    private static final int CHUNK = 16, REGION = CHUNK * 16, ANVIL = REGION * 2;
    private final Path world;
    private final SummaryDiskCache disk;
    private final ChunkSummarizer summarizer;
    private final AnvilMcaScanner scanner = new AnvilMcaScanner();

    WebSurfaceCache(Path world, SummaryDiskCache disk, ChunkSummarizer summarizer) {
        this.world = world;
        this.disk = disk;
        this.summarizer = summarizer;
    }

    /** Inclusive block coordinates. The cache stores whole chunks intersecting the requested shape. */
    record Area(int minX, int minZ, int maxX, int maxZ, int radius) {
        static Area rectangle(int ax, int az, int bx, int bz) {
            return new Area(Math.min(ax,bx), Math.min(az,bz), Math.max(ax,bx), Math.max(az,bz), -1);
        }
        static Area circle(int x, int z, int radius) {
            if (radius < 0) throw new IllegalArgumentException("Negative radius");
            return new Area(Math.subtractExact(x,radius), Math.subtractExact(z,radius),
                Math.addExact(x,radius), Math.addExact(z,radius), radius);
        }
        static final Area ALL = rectangle(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE);

        boolean intersects(int x, int z, int size) {
            long left = (long)x * size, top = (long)z * size, right = left + size - 1, bottom = top + size - 1;
            if (left > maxX || right < minX || top > maxZ || bottom < minZ) return false;
            if (radius < 0) return true;
            long cx = (long)minX + radius, cz = (long)minZ + radius;
            long dx = Math.max(0, Math.max(left - cx, cx - right));
            long dz = Math.max(0, Math.max(top - cz, cz - bottom));
            return dx * dx + dz * dz <= (long)radius * radius;
        }
    }

    static final class Progress {
        volatile long visited, written, skipped, chunks;
        volatile boolean cancelled;
        private final IntSupplier rate;
        private TokenBucket budget;
        private int previous;

        Progress() { this(null); }
        Progress(IntSupplier rate) { this.rate = rate; }

        // Allow one tick of work at a time, using the live server limit. Only runs on the worker.
        boolean nextChunk() {
            if (rate == null) return !cancelled;
            int limit = Math.max(1, rate.getAsInt());
            if (previous != limit) {
                int burst = 1 + (limit - 1) / 20;
                if (budget == null) budget = new TokenBucket(burst, limit);
                else budget.resize(burst, limit, System.nanoTime());
                previous = limit;
            }
            while (!cancelled && !Thread.currentThread().isInterrupted()) {
                if (budget.tryConsume(1)) return true;
                LockSupport.parkNanos(TimeUnit.SECONDS.toNanos(1) / 20);
            }
            return false;
        }

        void check() {
            if (cancelled || Thread.currentThread().isInterrupted()) throw new CancellationException();
        }
    }

    /** Reuse partial preloads even when a subsequent web request needs the rest of the MCA. */
    static AnvilMcaScanner.Scan scanWithCache(AnvilMcaScanner scanner, SummaryDiskCache disk, String dimension,
            Path file, int x, int z, long stamp, int lod, ChunkSummarizer summarizer,
            AnvilMcaScanner.ChunkFilter filter) {
        var cached = new SummaryCodec.SampledRegion[4];
        for (int i = 0; i < 4; i++) {
            cached[i] = disk.loadCurrentSampled(dimension, x * 2 + i % 2, z * 2 + i / 2, stamp, lod);
        }
        return scanner.scan(file, x, z, stamp, lod, null, summarizer, filter, cached);
    }

    void generate(List<String> dimensions, Area area, Progress progress) throws IOException {
        for (var dim : dimensions) {
            var dir = RegionStoragePaths.regionDirectory(world, dim);
            if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) continue;
            try (var files = Files.newDirectoryStream(dir, "r.*.*.mca")) {
                for (var path : files) {
                    progress.check();
                    var match = MCA.matcher(path.getFileName().toString());
                    if (!match.matches() || !Files.isRegularFile(path, NOFOLLOW_LINKS)) continue;
                    int x, z;
                    try {
                        x = Integer.parseInt(match.group(1));
                        z = Integer.parseInt(match.group(2));
                    } catch (NumberFormatException invalidName) {
                        progress.skipped++;
                        continue;
                    }
                    if (!area.intersects(x,z,ANVIL)) continue;
                    progress.visited++;
                    long stamp = Files.getLastModifiedTime(path).toMillis();
                    if (stamp <= 0) { progress.skipped++; continue; }
                    boolean[] complete = new boolean[4];
                    boolean[] needed = new boolean[4];
                    boolean any = false;
                    for (int i = 0; i < 4; i++) {
                        int rx = x*2+i%2, rz = z*2+i/2;
                        if (!area.intersects(rx,rz,REGION)) continue;
                        var existing = disk.loadGenerated(dim, rx, rz);
                        if (existing != null && existing.sourceMcaMtimeMs() == stamp) continue;
                        complete[i] = true;
                        needed[i] = true;
                        any = true;
                    }
                    if (!any) continue;
                    var scan = scanWithCache(scanner, disk, dim, path, x, z, stamp, 0, summarizer, (cx,cz) -> {
                        int i = (cx >> 4 & 1) + 2 * (cz >> 4 & 1);
                        if (!needed[i] || progress.cancelled) return false;
                        if (area.intersects(cx, cz, CHUNK)) return progress.nextChunk();
                        complete[i] = false;
                        return false;
                    });
                    progress.check();
                    if (scan == null || Files.getLastModifiedTime(path).toMillis() != stamp) {
                        progress.skipped++;
                        continue;
                    }
                    for (int i = 0; i < 4; i++) {
                        if (!needed[i]) continue;
                        progress.check();
                        var region = scan.regions()[i];
                        var chunks = new SummaryCodec.Chunk[SummaryCodec.CHUNKS];
                        var updates = new HashMap<Integer, SummaryCodec.Chunk>();
                        for (int n = 0; n < chunks.length; n++) {
                            var c = region.chunks()[n];
                            chunks[n] = c.generated() ? new SummaryCodec.Chunk(true, c.revision(), c.columns())
                                : SummaryCodec.Chunk.empty();
                            if (c.generated()) updates.put(n, chunks[n]);
                        }
                        if (updates.isEmpty()) continue;
                        synchronized (disk) {
                            if (RegionStoragePaths.mcaMtimeMs(world, dim, region.rx(), region.rz()) != stamp) {
                                progress.skipped++;
                                break;
                            }
                            if (complete[i]) disk.save(dim, new SummaryCodec.Region(region.rx(),region.rz(),stamp,chunks));
                            else disk.saveLiveChunks(dim, region.rx(), region.rz(), stamp, updates);
                        }
                        progress.chunks += updates.size();
                        progress.written++;
                    }
                }
            }
        }
    }

    /** Only validated summaries for this save and requested dimensions go into the portable ZIP. */
    Path export(List<String> dimensions, Progress progress) throws IOException {
        Path dir = world.resolve("confluxmap/exports");
        Files.createDirectories(dir);
        Path temp = Files.createTempFile(dir, "web-surface-", ".part");
        var folders = new LinkedHashMap<String, String>();
        try {
            try (var zip = new ZipOutputStream(Files.newOutputStream(temp))) {
                zip.setLevel(java.util.zip.Deflater.NO_COMPRESSION);
                for (String dim : dimensions) {
                    progress.check();
                    Path source = disk.directory(dim);
                    String folder = source.getFileName().toString();
                    if (folders.putIfAbsent(folder, dim) != null) throw new IOException("Ambiguous dimension folder " + folder);
                    if (!Files.isDirectory(source, NOFOLLOW_LINKS)) continue;
                    try (var files = Files.newDirectoryStream(source, "r.*.*.cfs")) {
                        for (Path path : files) {
                            progress.check();
                            if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) continue;
                            var name = path.getFileName().toString();
                            String[] parts = name.split("\\.");
                            if (parts.length != 4) continue;
                            int x, z;
                            try {
                                x = Integer.parseInt(parts[1]);
                                z = Integer.parseInt(parts[2]);
                            } catch (NumberFormatException invalidName) {
                                progress.skipped++;
                                continue;
                            }
                            if (!name.equals("r." + x + "." + z + ".cfs")) continue;
                            progress.visited++;
                            long stamp = RegionStoragePaths.mcaMtimeMs(world, dim, x, z);
                            var current = disk.loadCurrent(dim, x, z, stamp);
                            if (current == null || RegionStoragePaths.mcaMtimeMs(world, dim, x, z) != stamp) {
                                progress.skipped++;
                                continue;
                            }
                            long count = java.util.Arrays.stream(current.chunks()).filter(SummaryCodec.Chunk::generated).count();
                            if (count == 0) continue;
                            zip.putNextEntry(new ZipEntry("confluxmap/summary/" + folder + "/" + name));
                            zip.write(SummaryCodec.encode(current));
                            zip.closeEntry();
                            progress.chunks += count;
                            progress.written++;
                        }
                    }
                }
                if (progress.written == 0) return null;
                zip.putNextEntry(new ZipEntry("manifest.json"));
                zip.write(new Gson().toJson(java.util.Map.of("format", "confluxmap-web-surface",
                    "version", 1, "dimensions", folders, "regions", progress.written,
                    "chunks", progress.chunks)).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            progress.check();
            return Files.move(temp, dir.resolve(temp.getFileName().toString().replace(".part",".zip")));
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
