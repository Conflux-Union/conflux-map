package cn.net.rms.confluxmap.core.oblique;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.color.MapColorStyle;
import cn.net.rms.confluxmap.core.model.ChunkDelta;
import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.ShellShape;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshCache;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshData;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshKey;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkShellMesher;
import cn.net.rms.confluxmap.core.store.ColumnStore;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link ObliqueM2MeshFeed}: visible chunk enumeration including negative coordinates,
 * cache-hit streaming, bounded per-frame builds, empty-mesh skipping, and scoped invalidation.
 */
class ObliqueM2MeshFeedTest {
    private static final int GROUND_TOP = 0xFF5B8C3A;
    private static final int GROUND_SIDE = 0xFF6B4A2E;
    private static final long EPOCH = 7L;

    /**
     * Narrow FOV-ish camera centered on chunk (-2, -3): with yaw 0, pitch 15 and a 64x64 viewport
     * at 1 block/pixel the visible bounds cover x in about [-56, 8] (chunks -4..0) and roughly
     * +/-4000 blocks in Z, keeping the enumerated visible chunk set small and deterministic.
     */
    private static FreeOrbitProjection visibleProjection() {
        return new FreeOrbitProjection(
            FreeOrbitCamera.of(-24.0, 64.0, -40.0, 0.0, 15.0, 64.0, 64.0, 1.0)
        );
    }

    /** Ultra-narrow camera covering a single chunk column around chunk (-2, -3). */
    private static FreeOrbitProjection singleColumnProjection() {
        return new FreeOrbitProjection(
            FreeOrbitCamera.of(-24.0, 64.0, -40.0, 0.0, 15.0, 1.0, 1.0, 1.0)
        );
    }

    private static ChunkShell patchShell(final int topY) {
        final ChunkShell.Builder b = new ChunkShell.Builder(
            ChunkShell.QualityTier.COMPACT, SampleSource.REAL_LIVE, 1L
        );
        for (int lz = 0; lz < 4; lz++) {
            for (int lx = 0; lx < 4; lx++) {
                b.addSegment(
                    lx, lz, topY, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    GROUND_TOP, GROUND_SIDE, 15, 0, 16
                );
            }
        }
        return b.build();
    }

    private static ChunkShell fullPatchShell(final int topY) {
        final ChunkShell.Builder b = new ChunkShell.Builder(
            ChunkShell.QualityTier.COMPACT, SampleSource.REAL_LIVE, 1L
        );
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                b.addSegment(
                    lx, lz, topY, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    GROUND_TOP, GROUND_SIDE, 15, 0, 16
                );
            }
        }
        return b.build();
    }

    private static ChunkMeshKey key(
        final DimensionId dim,
        final MapLayer.Type layer,
        final int lod,
        final int cx,
        final int cz,
        final long epoch
    ) {
        return new ChunkMeshKey(dim, layer, lod, cx, cz, epoch);
    }

    private static List<ObliqueMeshFeed.MeshEntry> collect(
        final ObliqueMeshFeed feed,
        final DimensionId dim,
        final MapLayer.Type layer,
        final FreeOrbitProjection projection,
        final int lod,
        final long epoch
    ) {
        final List<ObliqueMeshFeed.MeshEntry> out = new ArrayList<>();
        feed.collectVisible(dim, layer, projection, lod, -64, 320, epoch, out::add);
        return out;
    }

    private static Set<Long> chunkCoords(final List<ObliqueMeshFeed.MeshEntry> entries) {
        final Set<Long> out = new HashSet<>();
        for (final ObliqueMeshFeed.MeshEntry e : entries) {
            out.add((((long) e.key().chunkX()) << 32) ^ (e.key().chunkZ() & 0xFFFFFFFFL));
        }
        return out;
    }

    private static long coord(final int cx, final int cz) {
        return (((long) cx) << 32) ^ (cz & 0xFFFFFFFFL);
    }

    @Test
    void enumeratesVisibleChunksIncludingNegativeCoordinates() {
        final CompositeColumnView view = new CompositeColumnView();
        view.putChunkShell(-2, -3, patchShell(64));
        view.putChunkShell(-3, -3, patchShell(70));
        view.putChunkShell(0, 0, patchShell(62));
        view.putChunkShell(100, 100, patchShell(64)); // far outside the viewport
        final ObliqueM2MeshFeed feed = new ObliqueM2MeshFeed(view, 64);

        final List<ObliqueMeshFeed.MeshEntry> entries = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, visibleProjection(), 0, EPOCH
        );

        assertEquals(3, entries.size(), "Only visible non-empty chunks are emitted");
        final Set<Long> coords = chunkCoords(entries);
        assertTrue(coords.contains(coord(-2, -3)), "negative chunk (-2,-3) visible");
        assertTrue(coords.contains(coord(-3, -3)), "negative chunk (-3,-3) visible");
        assertTrue(coords.contains(coord(0, 0)), "chunk (0,0) visible");
        assertFalse(coords.contains(coord(100, 100)), "far chunk (100,100) must not be enumerated");

        for (final ObliqueMeshFeed.MeshEntry e : entries) {
            final ChunkMeshKey k = e.key();
            assertEquals(DimensionId.OVERWORLD, k.dimension());
            assertEquals(MapLayer.Type.SURFACE, k.layerType());
            assertEquals(0, k.lod());
            assertEquals(EPOCH, k.contentEpoch());
            assertTrue(e.revision() > 0L, "revision is a positive monotonic mesh counter");
            assertFalse(e.data().isEmpty(), "empty meshes are never emitted");
            assertEquals(k.chunkX() * 16, e.data().originX());
            assertEquals(0, e.data().originY());
            assertEquals(k.chunkZ() * 16, e.data().originZ());
            assertEquals(e.data().originX(), e.originX(), 0.0f);
            assertEquals(e.data().originY(), e.originY(), 0.0f);
            assertEquals(e.data().originZ(), e.originZ(), 0.0f);
            assertEquals(0, e.data().lod());
        }

        assertEquals(3, feed.buildsThisFrame());
        assertEquals(3L, feed.totalBuilds());
        assertEquals(3, feed.cache().residentCount());
        assertNull(feed.cache().get(key(DimensionId.OVERWORLD, MapLayer.Type.SURFACE, 0, 100, 100, EPOCH)),
            "invisible chunk must not be built or cached");
        assertEquals(0, feed.knownEmptyCount());
    }

    @Test
    void cacheHitsAreEmittedWithoutRebuilding() {
        final CompositeColumnView view = new CompositeColumnView();
        view.putChunkShell(-2, -3, patchShell(64));
        view.putChunkShell(-3, -3, patchShell(70));
        final ObliqueM2MeshFeed feed = new ObliqueM2MeshFeed(view, 16);
        final FreeOrbitProjection projection = visibleProjection();

        final List<ObliqueMeshFeed.MeshEntry> first = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, 0, EPOCH
        );
        assertEquals(2, first.size());
        assertEquals(2L, feed.totalBuilds());
        assertEquals(0L, feed.totalCacheHits());

        final List<ObliqueMeshFeed.MeshEntry> second = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, 0, EPOCH
        );
        assertEquals(2, second.size());
        assertEquals(0, feed.buildsThisFrame(), "no builds when all visible chunks are cached");
        assertEquals(2L, feed.totalBuilds(), "cache hits must not rebuild");
        assertEquals(2L, feed.totalCacheHits());
        assertEquals(2, feed.cache().residentCount());

        // Same mesh data (cache identity) is emitted on the hit frame.
        final ChunkMeshKey keyA = key(DimensionId.OVERWORLD, MapLayer.Type.SURFACE, 0, -2, -3, EPOCH);
        ChunkMeshData firstA = null;
        ChunkMeshData secondA = null;
        for (final ObliqueMeshFeed.MeshEntry e : first) {
            if (e.key().equals(keyA)) firstA = e.data();
        }
        for (final ObliqueMeshFeed.MeshEntry e : second) {
            if (e.key().equals(keyA)) secondA = e.data();
        }
        assertNotNull(firstA);
        assertTrue(firstA == secondA, "cache hit must emit the same immutable mesh instance");
    }

    @Test
    void externallyCachedVisibleChunkIsEmittedAsCacheHit() {
        final CompositeColumnView view = new CompositeColumnView();
        view.putChunkShell(-2, -3, patchShell(64));
        final ObliqueM2MeshFeed feed = new ObliqueM2MeshFeed(view, 8);

        // Build a mesh from a separate view and pre-populate the cache for a visible chunk that
        // has no data in the feed's own view (simulates an entry built by an earlier session).
        final CompositeColumnView other = new CompositeColumnView();
        other.putChunkShell(-1, -2, patchShell(60));
        final ChunkMeshData external = ChunkShellMesher.meshChunk(other, -1, -2, 0);
        assertFalse(external.isEmpty());
        final ChunkMeshKey externalKey = key(
            DimensionId.OVERWORLD, MapLayer.Type.SURFACE, 0, -1, -2, EPOCH
        );
        feed.cache().put(externalKey, external);

        final List<ObliqueMeshFeed.MeshEntry> entries = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, visibleProjection(), 0, EPOCH
        );
        assertEquals(2, entries.size(), "external cache hit plus the built chunk");
        boolean sawExternal = false;
        for (final ObliqueMeshFeed.MeshEntry e : entries) {
            if (e.key().equals(externalKey)) {
                sawExternal = true;
                assertTrue(e.data() == external);
                assertEquals(-16.0f, e.originX(), 0.0f);
                assertEquals(-32.0f, e.originZ(), 0.0f);
            }
        }
        assertTrue(sawExternal, "pre-populated cache entry must be streamed");
        assertEquals(1L, feed.totalBuilds(), "(-2,-3) built, (-1,-2) served from cache");
        assertEquals(1L, feed.totalCacheHits());
    }

    @Test
    void buildsAreBoundedPerFrameAndDrainAcrossFrames() {
        final CompositeColumnView view = new CompositeColumnView();
        final int[][] visibleChunks = {
            { -2, -3 }, { -3, -3 }, { -2, -2 }, { -1, -2 }, { 0, 0 }
        };
        for (final int[] c : visibleChunks) {
            view.putChunkShell(c[0], c[1], patchShell(64));
        }
        final ObliqueM2MeshFeed feed = new ObliqueM2MeshFeed(view, new ChunkMeshCache(), 2);
        final FreeOrbitProjection projection = visibleProjection();
        final Set<Long> expected = new HashSet<>();
        for (final int[] c : visibleChunks) {
            expected.add(coord(c[0], c[1]));
        }

        final List<ObliqueMeshFeed.MeshEntry> frame1 = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, 0, EPOCH
        );
        assertEquals(2, frame1.size(), "frame 1 emits at most the 2-build budget");
        assertEquals(2, feed.buildsThisFrame());
        assertEquals(2L, feed.totalBuilds());

        final List<ObliqueMeshFeed.MeshEntry> frame2 = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, 0, EPOCH
        );
        assertEquals(4, frame2.size(), "frame 2 emits 2 cached + 2 new");
        assertEquals(2, feed.buildsThisFrame());
        assertEquals(4L, feed.totalBuilds());
        assertTrue(chunkCoords(frame1).size() == 2);
        assertTrue(chunkCoords(frame2).containsAll(chunkCoords(frame1)),
            "previously built chunks stay visible via cache");

        final List<ObliqueMeshFeed.MeshEntry> frame3 = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, 0, EPOCH
        );
        assertEquals(5, frame3.size(), "frame 3 adds the final chunk");
        assertEquals(1, feed.buildsThisFrame());
        assertEquals(5L, feed.totalBuilds());
        assertEquals(expected, chunkCoords(frame3));

        final List<ObliqueMeshFeed.MeshEntry> frame4 = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, 0, EPOCH
        );
        assertEquals(5, frame4.size());
        assertEquals(0, feed.buildsThisFrame(), "all chunks cached -> no further builds");
        assertEquals(5L, feed.totalBuilds());
        assertEquals(expected, chunkCoords(frame4));

        // Changing the per-frame budget is honored on the next incremental build round.
        view.putChunkShell(-4, -3, patchShell(66));
        expected.add(coord(-4, -3));
        feed.setMaxBuildsPerFrame(0);
        final List<ObliqueMeshFeed.MeshEntry> frame5 = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, 0, EPOCH
        );
        assertEquals(5, frame5.size(), "budget 0 performs cache hits only");
        assertEquals(0, feed.buildsThisFrame());
        feed.setMaxBuildsPerFrame(4);
        final List<ObliqueMeshFeed.MeshEntry> frame6 = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, 0, EPOCH
        );
        assertEquals(6, frame6.size());
        assertEquals(1, feed.buildsThisFrame());
        assertEquals(expected, chunkCoords(frame6));
    }

    @Test
    void invalidationIsScopedToDimensionLayerAndRegion() {
        final CompositeColumnView view = new CompositeColumnView();
        view.putChunkShell(-2, -3, patchShell(64)); // region (-1, -1)
        view.putChunkShell(-3, -3, patchShell(70)); // region (-1, -1)
        view.putChunkShell(0, 0, patchShell(62));   // region (0, 0)
        final ObliqueM2MeshFeed feed = new ObliqueM2MeshFeed(view, 32);
        final FreeOrbitProjection projection = visibleProjection();
        final ChunkMeshKey surfNeg1 = key(DimensionId.OVERWORLD, MapLayer.Type.SURFACE, 0, -2, -3, EPOCH);
        final ChunkMeshKey surfNeg2 = key(DimensionId.OVERWORLD, MapLayer.Type.SURFACE, 0, -3, -3, EPOCH);
        final ChunkMeshKey surfZero = key(DimensionId.OVERWORLD, MapLayer.Type.SURFACE, 0, 0, 0, EPOCH);
        final ChunkMeshKey caveNeg1 = key(DimensionId.OVERWORLD, MapLayer.Type.CAVE_AUTO, 0, -2, -3, EPOCH);
        final ChunkMeshKey netherNeg1 = key(DimensionId.NETHER, MapLayer.Type.SURFACE, 0, -2, -3, EPOCH);

        assertEquals(3, collect(feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, 0, EPOCH).size());
        assertEquals(3, collect(feed, DimensionId.OVERWORLD, MapLayer.Type.CAVE_AUTO, projection, 0, EPOCH).size());
        assertEquals(3, collect(feed, DimensionId.NETHER, MapLayer.Type.SURFACE, projection, 0, EPOCH).size());
        assertEquals(9L, feed.totalBuilds());
        assertEquals(9, feed.cache().residentCount());
        assertNotNull(feed.cache().get(surfNeg1));
        assertNotNull(feed.cache().get(surfNeg2));
        assertNotNull(feed.cache().get(surfZero));
        assertNotNull(feed.cache().get(caveNeg1));
        assertNotNull(feed.cache().get(netherNeg1));

        // Invalidate only OVERWORLD / SURFACE / region (-1, -1).
        feed.invalidateRegion(DimensionId.OVERWORLD, MapLayer.Type.SURFACE, -1, -1);
        assertNull(feed.cache().get(surfNeg1), "region (-1,-1) chunk (-2,-3) invalidated");
        assertNull(feed.cache().get(surfNeg2), "region (-1,-1) chunk (-3,-3) invalidated");
        assertNotNull(feed.cache().get(surfZero), "region (0,0) chunk (0,0) untouched");
        assertNotNull(feed.cache().get(caveNeg1), "other layer untouched");
        assertNotNull(feed.cache().get(netherNeg1), "other dimension untouched");

        final List<ObliqueMeshFeed.MeshEntry> rebuilt = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, 0, EPOCH
        );
        assertEquals(3, rebuilt.size());
        assertEquals(2, feed.buildsThisFrame(), "only the two invalidated chunks rebuild");
        assertEquals(11L, feed.totalBuilds());
        assertNotNull(feed.cache().get(surfNeg1));
        assertNotNull(feed.cache().get(surfNeg2));

        // Region-scoped invalidation also covers a different dimension without touching the rest.
        feed.invalidateRegion(DimensionId.NETHER, MapLayer.Type.SURFACE, -1, -1);
        assertNull(feed.cache().get(netherNeg1));
        assertNotNull(feed.cache().get(surfNeg1));
        assertNotNull(feed.cache().get(caveNeg1));

        // Session clear drops all cached meshes and feed bookkeeping.
        feed.clear();
        assertEquals(0, feed.cache().residentCount());
        assertEquals(0L, feed.cache().residentBytes());
        assertEquals(0, feed.knownEmptyCount());
        assertEquals(0L, feed.totalBuilds());
        final List<ObliqueMeshFeed.MeshEntry> afterClear = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, 0, EPOCH
        );
        assertEquals(3, afterClear.size());
        assertEquals(3L, feed.totalBuilds(), "everything rebuilds after clear");
    }

    @Test
    void emptyMeshesAreSkippedAndNeverCached() {
        // An empty shell is recognized by chunkYBounds as having no data and skipped for free.
        final CompositeColumnView view = new CompositeColumnView();
        view.putChunkShell(-2, -3, new ChunkShell.Builder(
            ChunkShell.QualityTier.COMPACT, SampleSource.REAL_LIVE, 1L
        ).build());
        view.putChunkShell(-3, -3, patchShell(70));
        final ObliqueM2MeshFeed feed = new ObliqueM2MeshFeed(view, 8);
        final List<ObliqueMeshFeed.MeshEntry> entries = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, visibleProjection(), 0, EPOCH
        );
        assertEquals(1, entries.size());
        assertEquals(-3, entries.get(0).key().chunkX());
        assertEquals(-3, entries.get(0).key().chunkZ());
        assertEquals(1, feed.cache().residentCount());
        assertEquals(1, feed.buildsThisFrame(), "absent empty shell must not consume budget");

        // A source that claims every chunk has data but yields no geometry must skip empties,
        // keep them out of the cache, and remember them so they are not re-meshed.
        final ObliqueM2MeshFeed emptyFeed = new ObliqueM2MeshFeed(
            new AlwaysPresentView(new CompositeColumnView()), new ChunkMeshCache(), 10_000
        );
        final List<ObliqueMeshFeed.MeshEntry> first = new ArrayList<>();
        final FreeOrbitProjection narrow = singleColumnProjection();
        emptyFeed.collectVisible(
            DimensionId.OVERWORLD, MapLayer.Type.SURFACE, narrow, 0, -64, 320, EPOCH, first::add
        );
        assertTrue(first.isEmpty(), "no empty mesh may be emitted");
        assertEquals(0, emptyFeed.cache().residentCount(), "empty meshes must not be cached");
        final long builtFirst = emptyFeed.totalBuilds();
        assertTrue(builtFirst > 0, "empty chunks were attempted within the budget");
        assertEquals(builtFirst, (long) emptyFeed.knownEmptyCount(),
            "each empty build is remembered in the bounded LRU");

        final List<ObliqueMeshFeed.MeshEntry> second = new ArrayList<>();
        emptyFeed.collectVisible(
            DimensionId.OVERWORLD, MapLayer.Type.SURFACE, narrow, 0, -64, 320, EPOCH, second::add
        );
        assertTrue(second.isEmpty());
        assertEquals(0, emptyFeed.buildsThisFrame(), "remembered empty chunks are not rebuilt");
        assertEquals(builtFirst, emptyFeed.totalBuilds(), "no additional builds on the next frame");
    }

    @Test
    void invalidArgumentsAreRejected() {
        final CompositeColumnView view = new CompositeColumnView();
        final ObliqueM2MeshFeed feed = new ObliqueM2MeshFeed(view, 4);
        final FreeOrbitProjection projection = visibleProjection();
        final List<ObliqueMeshFeed.MeshEntry> sink = new ArrayList<>();
        assertThrows(IllegalArgumentException.class, () -> new ObliqueM2MeshFeed(view, -1));
        assertThrows(IllegalArgumentException.class,
            () -> feed.setMaxBuildsPerFrame(-2));
        assertThrows(NullPointerException.class, () -> feed.collectVisible(
            null, MapLayer.Type.SURFACE, projection, 0, -64, 320, EPOCH, sink::add));
        assertThrows(NullPointerException.class, () -> feed.collectVisible(
            DimensionId.OVERWORLD, null, projection, 0, -64, 320, EPOCH, sink::add));
        assertThrows(NullPointerException.class, () -> feed.collectVisible(
            DimensionId.OVERWORLD, MapLayer.Type.SURFACE, null, 0, -64, 320, EPOCH, sink::add));
        assertThrows(NullPointerException.class, () -> feed.collectVisible(
            DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, 0, -64, 320, EPOCH, null));
        assertThrows(NullPointerException.class,
            () -> feed.invalidateRegion(null, MapLayer.Type.SURFACE, 0, 0));
        assertThrows(NullPointerException.class,
            () -> feed.invalidateRegion(DimensionId.OVERWORLD, null, 0, 0));
    }

    @Test
    void lodIsClampedToMesherRange() {
        final CompositeColumnView view = new CompositeColumnView();
        view.putChunkShell(-2, -3, fullPatchShell(64));
        final FreeOrbitProjection projection = visibleProjection();

        final ObliqueM2MeshFeed highFeed = new ObliqueM2MeshFeed(view, 8);
        final List<ObliqueMeshFeed.MeshEntry> high = collect(
            highFeed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, 9, EPOCH
        );
        assertEquals(1, high.size());
        assertEquals(ChunkShellMesher.MAX_LOD, high.get(0).key().lod());
        assertEquals(ChunkShellMesher.MAX_LOD, high.get(0).data().lod());

        final ObliqueM2MeshFeed lowFeed = new ObliqueM2MeshFeed(view, 8);
        final List<ObliqueMeshFeed.MeshEntry> low = collect(
            lowFeed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, -3, EPOCH
        );
        assertEquals(1, low.size());
        assertEquals(ChunkShellMesher.MIN_LOD, low.get(0).key().lod());
        assertEquals(ChunkShellMesher.MIN_LOD, low.get(0).data().lod());
    }

    @Test
    void revisionIsStableOnCacheHitAndMonotonicAfterInvalidationAndRemesh() {
        final CompositeColumnView view = new CompositeColumnView();
        view.putChunkShell(-2, -3, patchShell(64)); // region (-1, -1)
        view.putChunkShell(-3, -3, patchShell(70)); // region (-1, -1)
        final ObliqueM2MeshFeed feed = new ObliqueM2MeshFeed(view, 16);
        final FreeOrbitProjection projection = visibleProjection();
        final ChunkMeshKey keyA = key(DimensionId.OVERWORLD, MapLayer.Type.SURFACE, 0, -2, -3, EPOCH);
        final ChunkMeshKey keyB = key(DimensionId.OVERWORLD, MapLayer.Type.SURFACE, 0, -3, -3, EPOCH);

        final List<ObliqueMeshFeed.MeshEntry> first = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, 0, EPOCH
        );
        assertEquals(2, first.size());
        final long revA1 = revisionOf(first, keyA);
        final long revB1 = revisionOf(first, keyB);
        assertTrue(revA1 > 0L && revB1 > 0L);
        assertNotEquals(revA1, revB1, "each freshly meshed chunk gets a distinct revision");

        final List<ObliqueMeshFeed.MeshEntry> cached = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, 0, EPOCH
        );
        assertEquals(2, cached.size());
        assertEquals(revA1, revisionOf(cached, keyA), "cache hit preserves revision");
        assertEquals(revB1, revisionOf(cached, keyB), "cache hit preserves revision");

        feed.invalidateRegion(DimensionId.OVERWORLD, MapLayer.Type.SURFACE, -1, -1);
        final List<ObliqueMeshFeed.MeshEntry> remeshed = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, 0, EPOCH
        );
        assertEquals(2, remeshed.size());
        final long longMax = Math.max(revA1, revB1);
        final long revA2 = revisionOf(remeshed, keyA);
        final long revB2 = revisionOf(remeshed, keyB);
        assertTrue(revA2 > longMax, "remesh advances monotonic revision");
        assertTrue(revB2 > longMax, "remesh advances monotonic revision");
        assertNotEquals(revA2, revB2);
        assertEquals(2, feed.buildsThisFrame());
        assertEquals(4L, feed.totalBuilds());
    }

    private static long revisionOf(
        final List<ObliqueMeshFeed.MeshEntry> entries,
        final ChunkMeshKey key
    ) {
        for (final ObliqueMeshFeed.MeshEntry entry : entries) {
            if (entry.key().equals(key)) {
                return entry.revision();
            }
        }
        throw new AssertionError("missing entry for key " + key);
    }

    @Test
    void visitedRegionsAreDeduplicatedAndDispatchedByLodTier() {
        final CompositeColumnView delegate = new CompositeColumnView();
        delegate.putChunkShell(-2, -3, patchShell(64)); // region (-1, -1)
        delegate.putChunkShell(-3, -3, patchShell(70)); // region (-1, -1)
        delegate.putChunkShell(0, 0, patchShell(62));   // region (0, 0)
        final TrackingView view = new TrackingView(delegate);
        final ObliqueM2MeshFeed feed = new ObliqueM2MeshFeed(view, new ChunkMeshCache(), 0);
        // High pitch + wide-enough viewport genuinely straddles regions (-1,-1) and (0,0).
        final FreeOrbitProjection projection = new FreeOrbitProjection(
            FreeOrbitCamera.of(-24.0, 64.0, -24.0, 0.0, 89.0, 64.0, 64.0, 1.0)
        );

        // LOD 0 alone uses the detail tier (Frame 2 shell hydration); LOD 1 uses coarse macro
        // meshes and therefore shares the coarse-only hydration tier with LOD 2..4.
        view.reset();
        collect(feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, 0, EPOCH);
        assertFalse(view.detailCalls.isEmpty(), "detail hooks fired at LOD 0");
        assertTrue(view.coarseCalls.isEmpty(), "coarse hooks must not fire at LOD 0");
        assertEquals(view.detailCalls.size(), new HashSet<>(view.detailCalls).size(),
            "detail region hooks are deduplicated per frame");
        assertTrue(view.detailCalls.contains(regionCoord(-1, -1)));
        assertTrue(view.detailCalls.contains(regionCoord(0, 0)));

        for (final int coarseLod : new int[] { 1, 2, 3, 4 }) {
            view.reset();
            collect(feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, coarseLod, EPOCH);
            assertFalse(view.coarseCalls.isEmpty(), "coarse hooks fired at LOD " + coarseLod);
            assertTrue(view.detailCalls.isEmpty(), "detail hooks must not fire at LOD " + coarseLod);
            assertEquals(view.coarseCalls.size(), new HashSet<>(view.coarseCalls).size(),
                "coarse region hooks are deduplicated per frame");
            assertTrue(view.coarseCalls.contains(regionCoord(-1, -1)));
            assertTrue(view.coarseCalls.contains(regionCoord(0, 0)));
        }
    }

    @Test
    void mixedLodFallbackEmitsOnlySharedCoarserParentWithoutFinerChildrenAlongside() {
        final CompositeColumnView meshSource = new CompositeColumnView();
        for (int cz = 0; cz < 4; cz++) {
            for (int cx = 0; cx < 4; cx++) {
                meshSource.putChunkShell(cx, cz, fullPatchShell(64));
            }
        }
        final ChunkMeshCache cache = new ChunkMeshCache();
        final ChunkMeshKey parentKey = key(
            DimensionId.OVERWORLD, MapLayer.Type.SURFACE, 2, 0, 0, EPOCH
        );
        final ChunkMeshKey finerKey = key(
            DimensionId.OVERWORLD, MapLayer.Type.SURFACE, 0, 2, 0, EPOCH
        );
        final ChunkMeshData parentMesh = ChunkShellMesher.meshCoarseMacro(meshSource, 0, 0, 2);
        assertFalse(parentMesh.isEmpty());
        cache.put(parentKey, parentMesh);
        final ChunkMeshData finerMesh = ChunkShellMesher.meshChunk(meshSource, 2, 0, 0);
        assertFalse(finerMesh.isEmpty());
        cache.put(finerKey, finerMesh);

        // Target LOD 1 has two sibling misses under the same cached LOD-2 parent; the second
        // sibling also has a cached LOD-0 child. Budget 0 forces the fallback path for both.
        final ObliqueM2MeshFeed feed = new ObliqueM2MeshFeed(
            new CompositeColumnView(), cache, 0
        );
        final FreeOrbitProjection proj = new FreeOrbitProjection(
            FreeOrbitCamera.of(128.0, 64.0, 128.0, 0.0, 89.0, 512.0, 512.0, 0.6)
        );
        final List<ObliqueMeshFeed.MeshEntry> entries = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, proj, 1, EPOCH
        );
        assertEquals(1, entries.size(),
            "Shared coarser parent fallback must be emitted once, never alongside finer children");
        assertEquals(parentKey, entries.get(0).key());
    }

    @Test
    void cacheHitPinningPreventsMidFrameLruEvictionFlicker() {
        final CompositeColumnView view = new CompositeColumnView();
        view.putChunkShell(-2, -3, patchShell(64));
        view.putChunkShell(-3, -3, patchShell(66));
        view.putChunkShell(-1, -2, patchShell(68));
        view.putChunkShell(0, 0, patchShell(70));

        final ChunkMeshData sample = ChunkShellMesher.meshChunk(view, -2, -3, 0);
        final long entryBytes = sample.estimatedHeapBytes();
        // Tight cache budget fits only 2 meshes, while 4 chunks are visible simultaneously.
        final ChunkMeshCache tightCache = new ChunkMeshCache(entryBytes * 2);
        final ChunkMeshKey outerA = key(DimensionId.OVERWORLD, MapLayer.Type.SURFACE, 0, 0, 0, EPOCH);
        final ChunkMeshKey outerB = key(DimensionId.OVERWORLD, MapLayer.Type.SURFACE, 0, -1, -2, EPOCH);
        tightCache.put(outerA, ChunkShellMesher.meshChunk(view, 0, 0, 0));
        tightCache.put(outerB, ChunkShellMesher.meshChunk(view, -1, -2, 0));
        assertEquals(2, tightCache.residentCount());

        final ObliqueM2MeshFeed feed = new ObliqueM2MeshFeed(view, tightCache, 8);
        final List<ObliqueMeshFeed.MeshEntry> frame = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, visibleProjection(), 0, EPOCH
        );
        assertEquals(4, frame.size(),
            "Phase 1 must pin outer cache hits before Phase 2 builds inner misses so all 4 stay visible");
        assertNotNull(tightCache.get(outerA), "Pinned visible outer chunk (0,0) must not be evicted mid-frame");
        assertNotNull(tightCache.get(outerB), "Pinned visible outer chunk (-1,-2) must not be evicted mid-frame");

        // Once the camera narrows away from outer chunks, building/updating trims unpinned entries back to budget.
        view.putChunkShell(10, 10, patchShell(72));
        final FreeOrbitProjection farNarrow = new FreeOrbitProjection(
            FreeOrbitCamera.of(164.0, 64.0, 164.0, 0.0, 45.0, 16.0, 16.0, 1.0)
        );
        final List<ObliqueMeshFeed.MeshEntry> panned = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, farNarrow, 0, EPOCH
        );
        assertEquals(1, panned.size());
        assertTrue(tightCache.residentBytes() <= tightCache.maxBytes(),
            "Unpinned off-screen chunks must be evicted down to cache budget on subsequent frames");
    }

    @Test
    void asyncWorkerStreamsMeshesOffCallerThreadAndHotSwapsStaleInvalidations() {
        final CompositeColumnView view = new CompositeColumnView();
        view.putChunkShell(-2, -3, patchShell(64));
        view.putChunkShell(-3, -3, patchShell(70));
        final ManualQueueExecutor queue = new ManualQueueExecutor();
        final ObliqueM2MeshFeed feed = new ObliqueM2MeshFeed(
            view, new ChunkMeshCache(), 0, queue, 2
        );
        final FreeOrbitProjection projection = visibleProjection();
        final ChunkMeshKey targetKey = key(DimensionId.OVERWORLD, MapLayer.Type.SURFACE, 0, -2, -3, EPOCH);

        // Frame 1: zero synchronous builds on the caller/render thread; worker tasks queued.
        final List<ObliqueMeshFeed.MeshEntry> frame1 = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, 0, EPOCH
        );
        assertTrue(frame1.isEmpty(), "Async mode with 0 sync budget must not block caller thread");
        assertEquals(0, feed.buildsThisFrame());
        assertEquals(0L, feed.totalBuilds());
        assertTrue(queue.pendingCount() > 0, "Visible misses must be scheduled onto async executor");

        // Complete background workers -> Frame 2 streams built meshes cleanly.
        queue.runAll();
        final List<ObliqueMeshFeed.MeshEntry> frame2 = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, 0, EPOCH
        );
        assertEquals(2, frame2.size());
        assertEquals(0, feed.buildsThisFrame());
        assertEquals(2L, feed.totalBuilds());
        final long revBefore = revisionOf(frame2, targetKey);
        assertEquals(65, meshOf(frame2, targetKey).maxY());

        // Live chunk update: mark (-2, -3) dirty via invalidateChunks after raising terrain to y=80.
        view.putChunkShell(-2, -3, patchShell(80));
        feed.invalidateChunks(
            DimensionId.OVERWORLD, MapLayer.Type.SURFACE,
            List.of(ChunkDelta.fullColumn(-2, -3)), false
        );

        // Frame 3 (before worker finishes): stale-while-revalidating keeps old mesh visible (zero blank flicker!).
        final List<ObliqueMeshFeed.MeshEntry> frame3 = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, 0, EPOCH
        );
        assertEquals(2, frame3.size(), "Stale chunk must remain visible while async rebuild is in flight");
        assertEquals(revBefore, revisionOf(frame3, targetKey));
        assertEquals(65, meshOf(frame3, targetKey).maxY());
        assertTrue(queue.pendingCount() > 0);

        // Complete background rebuild -> Frame 4 hot-swaps to y=80 mesh with advanced revision.
        queue.runAll();
        final List<ObliqueMeshFeed.MeshEntry> frame4 = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, projection, 0, EPOCH
        );
        assertEquals(2, frame4.size());
        final long revAfter = revisionOf(frame4, targetKey);
        assertTrue(revAfter > revBefore, "Hot-swapped async rebuild must advance revision");
        assertEquals(81, meshOf(frame4, targetKey).maxY());
    }

    @Test
    void worldCompositeColumnViewFreshReaderSeesNewlyPopulatedStoreRegions() {
        final ColumnStore store = new ColumnStore();
        final WorldCompositeColumnView view = new WorldCompositeColumnView(
            store, MapLayer.Type.SURFACE, null, MapColorStyle.CONFLUX,
            null, false, -64, 320
        );
        // Prime the initial view's 1-slot region locality cache while region (0, 0) is still absent.
        assertNull(view.getShell(0, 0));

        // Populate region (0, 0) in ColumnStore (simulating disk load or live chunk shell capture).
        store.ensureRegionForDiskShells(0, 0).putChunkShell(0, 0, patchShell(68), null);

        // freshReader() must observe the newly populated region immediately without stale null caching.
        assertNotNull(view.freshReader().getShell(0, 0));
        final ObliqueM2MeshFeed feed = new ObliqueM2MeshFeed(view, new ChunkMeshCache(), 8);
        final List<ObliqueMeshFeed.MeshEntry> entries = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, visibleProjection(), 0, EPOCH
        );
        assertEquals(1, entries.size());
        assertEquals(0, entries.get(0).key().chunkX());
        assertEquals(0, entries.get(0).key().chunkZ());
        assertEquals(69, entries.get(0).data().maxY());
    }

    @Test
    void asyncWorkerExceptionDoesNotPoisonKnownEmptyAndRetainsExistingMesh() {
        final CompositeColumnView backing = new CompositeColumnView();
        backing.putChunkShell(0, 0, patchShell(64));
        final boolean[] shouldFail = { true };
        final ObliqueColumnSource flaky = new ObliqueColumnSource() {
            @Override
            public ObliqueColumnSource freshReader() {
                return this;
            }

            @Override
            public boolean regionYBounds(final int rx, final int rz, final int[] out) {
                return backing.regionYBounds(rx, rz, out);
            }

            @Override
            public boolean chunkYBounds(final int cx, final int cz, final int[] out) {
                return backing.chunkYBounds(cx, cz, out);
            }

            @Override
            public ChunkShell getShell(final int cx, final int cz) {
                if (shouldFail[0]) {
                    throw new IllegalStateException("simulated transient read failure");
                }
                return backing.getShell(cx, cz);
            }

            @Override
            public boolean isChunkExplored(final int cx, final int cz) {
                return backing.isChunkExplored(cx, cz);
            }

            @Override
            public CompositeColumnView.K1Column sampleK1(final int wx, final int wz) {
                return backing.sampleK1(wx, wz);
            }

            @Override
            public boolean isShadowOccluder(final int wx, final float wy, final int wz) {
                return backing.isShadowOccluder(wx, wy, wz);
            }

            @Override
            public CompositeColumnView.PredictedSource predictedSource() {
                return backing.predictedSource();
            }

            @Override
            public int overheadClearance(final int wx, final int wy, final int wz) {
                return backing.overheadClearance(wx, wy, wz);
            }

            @Override
            public int globalMinY() {
                return backing.globalMinY();
            }

            @Override
            public int globalMaxY() {
                return backing.globalMaxY();
            }

            @Override
            public int neighborSurfaceY(final int wx, final int wz, final int refY) {
                return backing.neighborSurfaceY(wx, wz, refY);
            }
        };

        final ManualQueueExecutor queue = new ManualQueueExecutor();
        final ObliqueM2MeshFeed feed = new ObliqueM2MeshFeed(
            flaky, new ChunkMeshCache(), 0, queue, 1
        );
        final FreeOrbitProjection proj = visibleProjection();

        // First collect schedules async build which throws -> must NOT mark chunk knownEmpty.
        collect(feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, proj, 0, EPOCH);
        queue.runAll();
        final List<ObliqueMeshFeed.MeshEntry> afterFailure = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, proj, 0, EPOCH
        );
        assertEquals(0, afterFailure.size());
        assertEquals(0, feed.knownEmptyCount(), "Worker failure must not poison knownEmpty");
        assertTrue(feed.asyncFailureCount() >= 1L);

        // Exponential backoff holds back immediate retry on the next frame (prevents retry storms),
        // then retries cleanly once the backoff window elapses.
        shouldFail[0] = false;
        collect(feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, proj, 0, EPOCH);
        assertEquals(0, queue.pendingCount(), "Immediate next collect must respect exponential backoff");
        // Advance past the 2-call initial backoff window to re-enqueue and build.
        collect(feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, proj, 0, EPOCH);
        queue.runAll();
        final List<ObliqueMeshFeed.MeshEntry> recovered = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, proj, 0, EPOCH
        );
        assertEquals(1, recovered.size(), "Chunk must succeed once transient error clears after backoff");
    }

    @Test
    void multiThreadedAsyncBuildAndNearRadiusLimitWorkCleanly() throws Exception {
        final CompositeColumnView view = new CompositeColumnView();
        for (int cz = -2; cz <= 2; cz++) {
            for (int cx = -2; cx <= 2; cx++) {
                view.putChunkShell(cx, cz, patchShell(64));
            }
        }
        final java.util.concurrent.ExecutorService pool =
            java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            final ObliqueM2MeshFeed feed = new ObliqueM2MeshFeed(
                view, new ChunkMeshCache(), 0, pool, 2
            );
            final FreeOrbitCamera cam = FreeOrbitCamera.of(8.0, 64.0, 8.0, 0.0, 45.0, 640.0, 480.0, 0.5);
            final FreeOrbitProjection proj = new FreeOrbitProjection(cam);

            // Radius-bounded collection with maxChunkRadius = 1 -> at most 3x3 = 9 chunks.
            final List<ObliqueMeshFeed.MeshEntry> collected = new ArrayList<>();
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (System.nanoTime() < deadline) {
                collected.clear();
                feed.collectVisible(
                    DimensionId.OVERWORLD, MapLayer.Type.SURFACE, proj, 0, -64, 320, EPOCH, 1,
                    collected::add
                );
                if (collected.size() == 9 && feed.lastNearReadyChunkRadius() == 1) {
                    break;
                }
                Thread.sleep(5L);
            }
            assertEquals(9, collected.size(), "maxChunkRadius=1 must limit to 3x3 near chunks");
            assertEquals(1, feed.lastNearReadyChunkRadius(), "Complete 3x3 ring reports readyRadius=1");

            feed.invalidateRegion(DimensionId.OVERWORLD, MapLayer.Type.SURFACE, 0, 0);
            feed.pauseAsyncBuilds();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void drainCompletedAsyncBuildsDoesNotSelfEvictBatchUnderTightCacheBudget() {
        final CompositeColumnView view = new CompositeColumnView();
        // 6 visible chunks around focus (0, 0)
        final int[][] chunks = {
            { 0, 0 }, { 1, 0 }, { -1, 0 }, { 0, 1 }, { 0, -1 }, { 2, 0 }
        };
        for (final int[] c : chunks) {
            view.putChunkShell(c[0], c[1], patchShell(64));
        }

        final ChunkMeshData sample = ChunkShellMesher.meshChunk(view, 0, 0, 0);
        // Tight cache budget fits only 2 meshes while 6 chunks are simultaneously visible.
        final ChunkMeshCache tightCache = new ChunkMeshCache(sample.estimatedHeapBytes() * 2L);
        final ManualQueueExecutor queue = new ManualQueueExecutor();
        final ObliqueM2MeshFeed feed = new ObliqueM2MeshFeed(view, tightCache, 0, queue, 2);
        final FreeOrbitProjection proj = new FreeOrbitProjection(
            FreeOrbitCamera.of(8.0, 64.0, 8.0, 0.0, 89.0, 160.0, 160.0, 1.0)
        );

        // Frame 1 schedules all 6 visible chunks asynchronously.
        assertTrue(collect(feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, proj, 0, EPOCH).isEmpty());
        assertTrue(queue.pendingCount() > 0);

        // All 6 chunks finish in the same async batch before Frame 2 drains them.
        queue.runAll();

        // Frame 2 must emit ALL 6 newly drained chunks without newly drained siblings evicting
        // each other out of the tight LRU mid-drain.
        final List<ObliqueMeshFeed.MeshEntry> frame2 = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, proj, 0, EPOCH
        );
        assertEquals(6, frame2.size(),
            "All 6 visible newly drained async chunks must survive batch drain under tight budget");

        // Frame 3 stays completely cached with zero rebuilds (no endless eviction-rebuild thrash).
        final List<ObliqueMeshFeed.MeshEntry> frame3 = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, proj, 0, EPOCH
        );
        assertEquals(6, frame3.size());
        assertEquals(0, queue.pendingCount(), "Visible chunks must not thrash or re-enqueue");

        // Panning to a narrow 1-chunk view trims off-screen entries back within the 2-mesh budget.
        view.putChunkShell(20, 20, patchShell(70));
        final FreeOrbitProjection farNarrow = new FreeOrbitProjection(
            FreeOrbitCamera.of(328.0, 64.0, 328.0, 0.0, 89.0, 16.0, 16.0, 1.0)
        );
        collect(feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, farNarrow, 0, EPOCH);
        queue.runAll();
        final List<ObliqueMeshFeed.MeshEntry> panned = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, farNarrow, 0, EPOCH
        );
        assertEquals(1, panned.size());
        assertTrue(tightCache.residentBytes() <= tightCache.maxBytes(),
            "Off-screen chunks must trim back within cache budget after camera moves away");
    }

    @Test
    void collectVisibleOrdersTilesRadiallyCenterOut() {
        final CompositeColumnView view = new CompositeColumnView();
        // Compare an axis tile at (4, 0) (Euclidean dist = 4.0, Chebyshev = 4) against a diagonal
        // corner tile at (3, 3) (Euclidean dist = 4.24, Chebyshev = 3), plus center (0, 0).
        view.putChunkShell(0, 0, patchShell(64));
        view.putChunkShell(4, 0, patchShell(66));
        view.putChunkShell(3, 3, patchShell(68));

        final ObliqueM2MeshFeed feed = new ObliqueM2MeshFeed(view, new ChunkMeshCache(), 1);
        final FreeOrbitProjection wideProj = new FreeOrbitProjection(
            FreeOrbitCamera.of(8.0, 64.0, 8.0, 0.0, 89.0, 320.0, 180.0, 1.0)
        );

        // Frame 1 (budget 1): builds center (0, 0).
        final List<ObliqueMeshFeed.MeshEntry> frame1 = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, wideProj, 0, EPOCH
        );
        assertEquals(1, frame1.size());
        assertEquals(coord(0, 0), coord(frame1.get(0).key().chunkX(), frame1.get(0).key().chunkZ()));

        // Frame 2 (budget 1): Euclidean radial ordering must build axis (4, 0) (dist 4.0) before
        // diagonal corner (3, 3) (dist 4.24), whereas Chebyshev rings would build (3, 3) first.
        final List<ObliqueMeshFeed.MeshEntry> frame2 = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, wideProj, 0, EPOCH
        );
        assertEquals(2, frame2.size());
        final Set<Long> frame2Coords = chunkCoords(frame2);
        assertTrue(frame2Coords.contains(coord(4, 0)),
            "Axis tile (4, 0) at Euclidean radius 4.0 must load before diagonal (3, 3) at 4.24");
        assertFalse(frame2Coords.contains(coord(3, 3)),
            "Diagonal corner (3, 3) at Euclidean radius 4.24 must wait until after (4, 0)");

        // Frame 3 (budget 1): builds remaining diagonal corner (3, 3).
        final List<ObliqueMeshFeed.MeshEntry> frame3 = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, wideProj, 0, EPOCH
        );
        assertEquals(3, frame3.size());
        assertTrue(chunkCoords(frame3).contains(coord(3, 3)));
    }

    @Test
    void lodChangeCancelsStaleInFlightAsyncBuildsAndPrioritizesNewLod() throws Exception {
        final CompositeColumnView backing = new CompositeColumnView();
        for (int cz = 0; cz < 4; cz++) {
            for (int cx = 0; cx < 4; cx++) {
                backing.putChunkShell(cx, cz, fullPatchShell(64));
            }
        }
        final CountDownLatch enteredLod0Build = new CountDownLatch(1);
        final CountDownLatch releaseLod0Build = new CountDownLatch(1);
        final ObliqueColumnSource gatedView = new ObliqueColumnSource() {
            @Override
            public ObliqueColumnSource freshReader() {
                return this;
            }

            @Override
            public boolean regionYBounds(final int rx, final int rz, final int[] out) {
                return backing.regionYBounds(rx, rz, out);
            }

            @Override
            public boolean chunkYBounds(final int cx, final int cz, final int[] out) {
                return backing.chunkYBounds(cx, cz, out);
            }

            @Override
            public ChunkShell getShell(final int cx, final int cz) {
                final ChunkShell shell = backing.getShell(cx, cz);
                if (shell != null && "lod-cancel-worker".equals(Thread.currentThread().getName())) {
                    enteredLod0Build.countDown();
                    try {
                        releaseLod0Build.await(5L, TimeUnit.SECONDS);
                    } catch (final InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
                return shell;
            }

            @Override
            public boolean isChunkExplored(final int cx, final int cz) {
                return backing.isChunkExplored(cx, cz);
            }

            @Override
            public CompositeColumnView.K1Column sampleK1(final int wx, final int wz) {
                return backing.sampleK1(wx, wz);
            }

            @Override
            public boolean isShadowOccluder(final int wx, final float wy, final int wz) {
                return backing.isShadowOccluder(wx, wy, wz);
            }

            @Override
            public int globalMinY() {
                return backing.globalMinY();
            }

            @Override
            public int globalMaxY() {
                return backing.globalMaxY();
            }

            @Override
            public int neighborSurfaceY(final int wx, final int wz, final int refY) {
                return backing.neighborSurfaceY(wx, wz, refY);
            }

            @Override
            public int overheadClearance(final int wx, final int wy, final int wz) {
                return backing.overheadClearance(wx, wy, wz);
            }

            @Override
            public CompositeColumnView.PredictedSource predictedSource() {
                return backing.predictedSource();
            }
        };

        final ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
            final Thread t = new Thread(r, "lod-cancel-worker");
            t.setDaemon(true);
            return t;
        });
        try {
            final ChunkMeshCache cache = new ChunkMeshCache();
            final ObliqueM2MeshFeed feed = new ObliqueM2MeshFeed(gatedView, cache, 0, pool, 1);
            final FreeOrbitProjection proj = new FreeOrbitProjection(
                FreeOrbitCamera.of(32.0, 64.0, 32.0, 0.0, 89.0, 128.0, 128.0, 0.6)
            );

            // Start building LOD 0; wait until the worker is mid-build on the first LOD-0 chunk.
            collect(feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, proj, 0, EPOCH);
            assertTrue(enteredLod0Build.await(5L, TimeUnit.SECONDS),
                "Worker should enter first LOD-0 chunk build");

            // Switch target to LOD 2 while LOD 0 is in flight -> immediately clears queued LOD-0
            // chunks so the worker pivots straight to LOD 2 after finishing its single active build,
            // while retaining that already-computed valid LOD-0 mesh in cache for instant zoom-back.
            collect(feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, proj, 2, EPOCH);
            releaseLod0Build.countDown();

            List<ObliqueMeshFeed.MeshEntry> lod2Entries = List.of();
            final long deadline = System.nanoTime() + 5_000_000_000L;
            while (System.nanoTime() < deadline) {
                lod2Entries = collect(
                    feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, proj, 2, EPOCH
                );
                if (lod2Entries.size() == 1 && lod2Entries.get(0).key().lod() == 2) {
                    break;
                }
                Thread.sleep(5L);
            }
            assertEquals(1, lod2Entries.size(), "LOD-2 macro-tile must stream in promptly");
            assertEquals(2, lod2Entries.get(0).key().lod());
            final int[] countsByLod = new int[ChunkShellMesher.MAX_LOD + 1];
            cache.copyResidentCountsByLod(countsByLod);
            assertEquals(1, countsByLod[0],
                "Only the 1 already-in-flight valid LOD-0 chunk should be kept for zoom-back; queued LOD-0 chunks must be skipped");
            assertEquals(1, countsByLod[2], "Active LOD-2 macro-tile must be cached");
        } finally {
            releaseLod0Build.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void zoomingFromCoarseLod4ToFinerLodHoldsParentAtomicallyWithoutDroppingOuterSiblings() {
        final CompositeColumnView view = new CompositeColumnView();
        for (int cz = 0; cz < 16; cz++) {
            for (int cx = 0; cx < 16; cx++) {
                view.putChunkShell(cx, cz, fullPatchShell(64));
            }
        }
        final ChunkMeshCache cache = new ChunkMeshCache();
        final ChunkMeshKey lod4Parent = key(
            DimensionId.OVERWORLD, MapLayer.Type.SURFACE, 4, 0, 0, EPOCH
        );
        final ChunkMeshData parentMesh = ChunkShellMesher.meshCoarseMacro(view, 0, 0, 4);
        assertFalse(parentMesh.isEmpty());
        cache.put(lod4Parent, parentMesh);

        // Pre-populate only 1 of the 16 LOD-2 children inside the LOD-4 macro-tile.
        final ChunkMeshKey child00 = key(
            DimensionId.OVERWORLD, MapLayer.Type.SURFACE, 2, 0, 0, EPOCH
        );
        cache.put(child00, ChunkShellMesher.meshCoarseMacro(view, 0, 0, 2));

        // Budget 0: the other 15 LOD-2 siblings are still missing. The feed must hold the LOD-4
        // parent atomically (so outer siblings never vanish into blank sky) without drawing child00
        // alongside it (no Z-fighting), while still keeping child00 pinned in cache.
        final ObliqueM2MeshFeed feed = new ObliqueM2MeshFeed(view, cache, 0);
        final FreeOrbitProjection proj = new FreeOrbitProjection(
            FreeOrbitCamera.of(128.0, 64.0, 128.0, 0.0, 89.0, 512.0, 512.0, 0.5)
        );
        final List<ObliqueMeshFeed.MeshEntry> partial = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, proj, 2, EPOCH
        );
        assertEquals(1, partial.size(),
            "Partially covered LOD-4 parent must remain emitted atomically until all visible LOD-2 children are ready");
        assertEquals(lod4Parent, partial.get(0).key());
        assertNotNull(cache.get(child00), "Deferred fine child must remain pinned in cache");

        // Once all 16 LOD-2 children finish, the macro-tile flips atomically to the 16 LOD-2 tiles.
        for (int tz = 0; tz < 4; tz++) {
            for (int tx = 0; tx < 4; tx++) {
                final ChunkMeshKey child = key(
                    DimensionId.OVERWORLD, MapLayer.Type.SURFACE, 2, tx, tz, EPOCH
                );
                if (cache.get(child) == null) {
                    cache.put(child, ChunkShellMesher.meshCoarseMacro(view, tx, tz, 2));
                }
            }
        }
        final List<ObliqueMeshFeed.MeshEntry> ready = collect(
            feed, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, proj, 2, EPOCH
        );
        assertEquals(16, ready.size(),
            "Once all visible LOD-2 children are resident, feed must swap atomically to all 16 fine tiles");
        for (final ObliqueMeshFeed.MeshEntry entry : ready) {
            assertEquals(2, entry.key().lod());
        }
    }

    @Test
    void cacheWarmReservePreservesCoarseLodAcrossFineLodChurnForRapidZoomBack() {
        final CompositeColumnView view = new CompositeColumnView();
        for (int cz = 0; cz < 16; cz++) {
            for (int cx = 0; cx < 16; cx++) {
                view.putChunkShell(cx, cz, fullPatchShell(64));
            }
        }
        final ChunkMeshData lod4Mesh = ChunkShellMesher.meshCoarseMacro(view, 0, 0, 4);
        final ChunkMeshData lod0Sample = ChunkShellMesher.meshChunk(view, 0, 0, 0);
        final long budget = Math.max(lod4Mesh.estimatedHeapBytes() * 10, lod0Sample.estimatedHeapBytes() * 10);
        final ChunkMeshCache cache = new ChunkMeshCache(budget);
        final ChunkMeshKey lod4Key = key(
            DimensionId.OVERWORLD, MapLayer.Type.SURFACE, 4, 0, 0, EPOCH
        );
        cache.put(lod4Key, lod4Mesh);

        // Insert many unpinned LOD-0 meshes exceeding total budget: Pass 1 must evict excess LOD-0
        // entries while preserving the compact LOD-4 mesh inside its warm reserve.
        for (int cz = 0; cz < 4; cz++) {
            for (int cx = 0; cx < 4; cx++) {
                cache.put(
                    key(DimensionId.OVERWORLD, MapLayer.Type.SURFACE, 0, cx, cz, EPOCH),
                    ChunkShellMesher.meshChunk(view, cx, cz, 0)
                );
            }
        }
        assertNotNull(cache.get(lod4Key),
            "Compact coarse LOD-4 tile within warm reserve must survive fine LOD-0 eviction churn");
    }

    private static ChunkMeshData meshOf(
        final List<ObliqueMeshFeed.MeshEntry> entries,
        final ChunkMeshKey key
    ) {
        for (final ObliqueMeshFeed.MeshEntry entry : entries) {
            if (entry.key().equals(key)) {
                return entry.data();
            }
        }
        throw new AssertionError("missing entry for key " + key);
    }

    private static final class ManualQueueExecutor implements Executor {
        private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();

        @Override
        public void execute(final Runnable command) {
            tasks.addLast(command);
        }

        int pendingCount() {
            return tasks.size();
        }

        void runAll() {
            while (!tasks.isEmpty()) {
                tasks.pollFirst().run();
            }
        }
    }

    private static long regionCoord(final int regionX, final int regionZ) {
        return (((long) regionX) << 32) ^ (regionZ & 0xFFFFFFFFL);
    }

    /** Delegating view recording lazy-hydration hook invocations. */
    private static final class TrackingView implements ObliqueColumnSource {
        private final CompositeColumnView delegate;
        final List<Long> detailCalls = new ArrayList<>();
        final List<Long> coarseCalls = new ArrayList<>();

        TrackingView(final CompositeColumnView delegate) {
            this.delegate = delegate;
        }

        void reset() {
            detailCalls.clear();
            coarseCalls.clear();
        }

        @Override
        public void onRegionVisitedForDetail(final int regionX, final int regionZ) {
            detailCalls.add(regionCoord(regionX, regionZ));
        }

        @Override
        public void onRegionVisitedForCoarse(final int regionX, final int regionZ) {
            coarseCalls.add(regionCoord(regionX, regionZ));
        }

        @Override
        public boolean regionYBounds(final int regionX, final int regionZ, final int[] outMinMax) {
            return delegate.regionYBounds(regionX, regionZ, outMinMax);
        }

        @Override
        public boolean chunkYBounds(final int chunkX, final int chunkZ, final int[] outMinMax) {
            return delegate.chunkYBounds(chunkX, chunkZ, outMinMax);
        }

        @Override
        public ChunkShell getShell(final int chunkX, final int chunkZ) {
            return delegate.getShell(chunkX, chunkZ);
        }

        @Override
        public boolean isChunkExplored(final int chunkX, final int chunkZ) {
            return delegate.isChunkExplored(chunkX, chunkZ);
        }

        @Override
        public CompositeColumnView.K1Column sampleK1(final int wx, final int wz) {
            return delegate.sampleK1(wx, wz);
        }

        @Override
        public boolean isShadowOccluder(final int wx, final float wy, final int wz) {
            return delegate.isShadowOccluder(wx, wy, wz);
        }

        @Override
        public int globalMinY() {
            return delegate.globalMinY();
        }

        @Override
        public int globalMaxY() {
            return delegate.globalMaxY();
        }

        @Override
        public int neighborSurfaceY(final int wx, final int wz, final int refY) {
            return delegate.neighborSurfaceY(wx, wz, refY);
        }

        @Override
        public int overheadClearance(final int wx, final int wy, final int wz) {
            return delegate.overheadClearance(wx, wy, wz);
        }

        @Override
        public CompositeColumnView.PredictedSource predictedSource() {
            return delegate.predictedSource();
        }
    }

    /** Delegating view that claims every chunk has data the Y envelope test should accept. */
    private static final class AlwaysPresentView implements ObliqueColumnSource {
        private final CompositeColumnView delegate;

        AlwaysPresentView(final CompositeColumnView delegate) {
            this.delegate = delegate;
        }

        @Override
        public boolean regionYBounds(final int regionX, final int regionZ, final int[] outMinMax) {
            outMinMax[0] = -64;
            outMinMax[1] = 320;
            return true;
        }

        @Override
        public boolean chunkYBounds(final int chunkX, final int chunkZ, final int[] outMinMax) {
            outMinMax[0] = -64;
            outMinMax[1] = 320;
            return true;
        }

        @Override
        public ChunkShell getShell(final int chunkX, final int chunkZ) {
            return delegate.getShell(chunkX, chunkZ);
        }

        @Override
        public boolean isChunkExplored(final int chunkX, final int chunkZ) {
            return delegate.isChunkExplored(chunkX, chunkZ);
        }

        @Override
        public CompositeColumnView.K1Column sampleK1(final int wx, final int wz) {
            return delegate.sampleK1(wx, wz);
        }

        @Override
        public boolean isShadowOccluder(final int wx, final float wy, final int wz) {
            return delegate.isShadowOccluder(wx, wy, wz);
        }

        @Override
        public int globalMinY() {
            return delegate.globalMinY();
        }

        @Override
        public int globalMaxY() {
            return delegate.globalMaxY();
        }

        @Override
        public int neighborSurfaceY(final int wx, final int wz, final int refY) {
            return delegate.neighborSurfaceY(wx, wz, refY);
        }

        @Override
        public int overheadClearance(final int wx, final int wy, final int wz) {
            return delegate.overheadClearance(wx, wy, wz);
        }

        @Override
        public CompositeColumnView.PredictedSource predictedSource() {
            return delegate.predictedSource();
        }
    }
}
