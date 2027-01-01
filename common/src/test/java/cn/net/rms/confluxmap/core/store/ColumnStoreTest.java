package cn.net.rms.confluxmap.core.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.ChunkSnapshotArrays;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ColumnStoreTest {
    @Test
    void stylePlanesSplitIndependentlyAndKeepEarlierChunks() {
        final ColumnStore store = new ColumnStore();
        final ChunkSnapshotArrays shared = new ChunkSnapshotArrays();
        shared.baseArgb[0] = shared.xaeroBaseArgb[0] = 11;
        shared.overlayArgb[0] = shared.xaeroOverlayArgb[0] = 22;
        final ChunkSnapshot initial = shared.toSnapshot(0, 0, 1L, 1L);
        assertTrue(store.put(initial, SampleSource.REAL_LIVE));

        final ChunkSnapshotArrays base = new ChunkSnapshotArrays();
        base.baseArgb[0] = 33;
        base.xaeroBaseArgb[0] = 44;
        assertTrue(store.put(base.toSnapshot(1, 0, 1L, 1L), SampleSource.REAL_LIVE));

        final ChunkSnapshotArrays overlay = new ChunkSnapshotArrays();
        overlay.overlayArgb[0] = 55;
        overlay.xaeroOverlayArgb[0] = 66;
        final ChunkSnapshot split = overlay.toSnapshot(2, 0, 1L, 1L);
        assertTrue(store.put(split, SampleSource.REAL_LIVE));
        assertFalse(store.put(split, SampleSource.REAL_LIVE));

        final RegionColumns region = store.region(0, 0);
        final RegionColumns.TileRows rows = new RegionColumns.TileRows();
        for (final boolean xaero : new boolean[] {false, true}) {
            region.copyTerrainRows(0, 1, xaero, rows);
            assertEquals(11, rows.baseArgb[0]);
            assertEquals(22, rows.overlayArgb[0]);
            assertEquals(xaero ? 44 : 33, rows.baseArgb[16]);
            assertEquals(xaero ? 66 : 55, rows.overlayArgb[32]);
        }
        assertTrue(store.put(shared.toSnapshot(2, 0, 1L, 2L), SampleSource.REAL_LIVE));
        region.copyTerrainRows(0, 1, true, rows);
        assertEquals(11, rows.baseArgb[32]);
        assertEquals(22, rows.overlayArgb[32]);
    }

    @Test
    void evictionRejectsARegionChangedAfterItsFlushSnapshot() {
        final ColumnStore store = new ColumnStore();
        store.put(snapshot(0, 0), SampleSource.REAL_LIVE);
        final RegionColumns region = store.region(0, 0);
        final int flushedVersion = region.version();

        final short[] surfaceY = new short[ChunkSnapshot.COLUMNS];
        Arrays.fill(surfaceY, (short) 42);
        store.put(snapshot(0, 0, surfaceY), SampleSource.REAL_LIVE);

        assertFalse(store.evictIfUnchanged(region, flushedVersion));
        assertSame(region, store.region(0, 0));
    }

    @Test
    void identicalReputIsRejectedAsANoOpStore() {
        final ColumnStore store = new ColumnStore();
        assertTrue(store.put(snapshot(0, 0), SampleSource.REAL_LIVE));

        assertFalse(
            store.put(snapshot(0, 0), SampleSource.REAL_LIVE),
            "a recapture with byte-identical content must not register as a store change"
        );
    }

    @Test
    void identicalReputDoesNotBlockRegionEviction() {
        final ColumnStore store = new ColumnStore();
        store.put(snapshot(0, 0), SampleSource.REAL_LIVE);
        final RegionColumns region = store.region(0, 0);
        final int flushedVersion = region.version();

        store.put(snapshot(0, 0), SampleSource.REAL_LIVE);

        assertTrue(
            store.evictIfUnchanged(region, flushedVersion),
            "an unchanged region stays evictable: identical recaptures are no-ops"
        );
    }

    @Test
    void reputAfterAContentChangeIsAcceptedAgain() {
        final ColumnStore store = new ColumnStore();
        assertTrue(store.put(snapshot(0, 0), SampleSource.REAL_LIVE));
        assertFalse(store.put(snapshot(0, 0), SampleSource.REAL_LIVE));

        final short[] surfaceY = new short[ChunkSnapshot.COLUMNS];
        Arrays.fill(surfaceY, (short) 42);
        assertTrue(store.put(snapshot(0, 0, surfaceY), SampleSource.REAL_LIVE));
    }

    @Test
    void sourceUpgradeWithIdenticalContentStillCounts() {
        final ColumnStore store = new ColumnStore();
        assertTrue(store.put(snapshot(0, 0), SampleSource.IMPORTED));

        assertTrue(
            store.put(snapshot(0, 0), SampleSource.REAL_LIVE),
            "an imported-to-live upgrade is observable through the chunk source even when content matches"
        );
        assertSame(SampleSource.REAL_LIVE, store.region(0, 0).chunkSource(0, 0));
    }

    @Test
    void evictionRemovesTheExactRegionWhenItsFlushedVersionIsCurrent() {
        final ColumnStore store = new ColumnStore();
        store.put(snapshot(0, 0), SampleSource.REAL_LIVE);
        final RegionColumns region = store.region(0, 0);

        assertTrue(store.evictIfUnchanged(region, region.version()));
        assertNull(store.region(0, 0));
    }

    @Test
    void surfaceHeightLookupUsesFloorCoordinatesAcrossNegativeRegions() {
        final ColumnStore store = new ColumnStore();
        final short[] surfaceY = new short[ChunkSnapshot.COLUMNS];
        java.util.Arrays.fill(surfaceY, ChunkSnapshot.NO_SURFACE);
        surfaceY[15 * 16 + 15] = 86;
        store.put(snapshot(-1, -2, surfaceY), SampleSource.REAL_LIVE);

        assertEquals(86, store.surfaceYAt(-1, -17).orElseThrow());
        assertTrue(store.surfaceYAt(-2, -17).isEmpty());
        assertTrue(store.surfaceYAt(256, 256).isEmpty());
    }

    @Test
    void knownVoidDoesNotProvideATeleportSurfaceHeight() {
        final ColumnStore store = new ColumnStore();
        final short[] surfaceY = new short[ChunkSnapshot.COLUMNS];
        Arrays.fill(surfaceY, (short) 65);
        final byte[] kind = new byte[ChunkSnapshot.COLUMNS];
        Arrays.fill(kind, (byte) SurfaceKind.VOID.ordinal());
        store.put(snapshot(0, 0, surfaceY, kind), SampleSource.REAL_LIVE);

        assertTrue(
            store.surfaceYAt(8, 8).isEmpty(),
            "the End's void placeholder Y must not be offered as a teleport estimate"
        );
    }

    @Test
    void surfaceLookupDistinguishesKnownVoidFromUnknownTerrain() {
        final ColumnStore store = new ColumnStore();
        final short[] surfaceY = new short[ChunkSnapshot.COLUMNS];
        Arrays.fill(surfaceY, (short) 65);
        final byte[] kind = new byte[ChunkSnapshot.COLUMNS];
        Arrays.fill(kind, (byte) SurfaceKind.VOID.ordinal());
        store.put(snapshot(0, 0, surfaceY, kind), SampleSource.REAL_LIVE);

        final ColumnStore.SurfaceLookup knownVoid = store.surfaceAt(8, 8);
        assertTrue(knownVoid.known());
        assertTrue(knownVoid.surfaceY().isEmpty());
        assertFalse(store.surfaceAt(24, 8).known());
    }

    @Test
    void noSurfaceVoidColumnIsKnownWithoutAHeight() {
        final ColumnStore store = new ColumnStore();
        final short[] surfaceY = new short[ChunkSnapshot.COLUMNS];
        Arrays.fill(surfaceY, ChunkSnapshot.NO_SURFACE);
        final byte[] kind = new byte[ChunkSnapshot.COLUMNS];
        Arrays.fill(kind, (byte) SurfaceKind.VOID.ordinal());
        store.put(snapshot(0, 0, surfaceY, kind), SampleSource.REAL_LIVE);

        final ColumnStore.SurfaceLookup voidColumn = store.surfaceAt(8, 8);
        assertTrue(voidColumn.known(), "a captured void column is authoritative, not uncaptured");
        assertTrue(voidColumn.surfaceY().isEmpty());
    }

    @Test
    void legacyCachedVoidHeightProvidesNoReliefNeighbor() {
        final ColumnStore store = new ColumnStore();
        final short[] surfaceY = new short[ChunkSnapshot.COLUMNS];
        Arrays.fill(surfaceY, (short) 65);
        final byte[] kind = new byte[ChunkSnapshot.COLUMNS];
        Arrays.fill(kind, (byte) SurfaceKind.VOID.ordinal());
        store.put(snapshot(0, 0, surfaceY, kind), SampleSource.REAL_LIVE);

        assertEquals(ChunkSnapshot.NO_SURFACE, store.region(0, 0).reliefYAt(8, 8, false));
        assertEquals(ChunkSnapshot.NO_SURFACE, store.region(0, 0).reliefYAt(8, 8, true));
    }

    @Test
    void biomeAtReturnsRecordedBiomeForExploredColumnsAcrossRegions() {
        final ColumnStore store = new ColumnStore();
        final String[] biomeIds = new String[ChunkSnapshot.COLUMNS];
        Arrays.fill(biomeIds, "minecraft:plains");
        biomeIds[5] = "minecraft:desert";
        store.put(snapshotWithBiomes(0, 0, biomeIds), SampleSource.REAL_LIVE);

        assertEquals(Optional.of("minecraft:plains"), store.biomeAt(0, 0));
        assertEquals(Optional.of("minecraft:desert"), store.biomeAt(5, 0));

        final String[] negative = new String[ChunkSnapshot.COLUMNS];
        Arrays.fill(negative, "minecraft:taiga");
        store.put(snapshotWithBiomes(-1, -1, negative), SampleSource.REAL_LIVE);

        assertEquals(Optional.of("minecraft:taiga"), store.biomeAt(-1, -1));
        assertEquals(Optional.of("minecraft:taiga"), store.biomeAt(-16, -16));
        assertTrue(store.biomeAt(-17, -1).isEmpty(), "an uncaptured chunk must not report a biome");
    }

    @Test
    void biomeAtIgnoresPredictionAndEmptyCapturedBiomes() {
        final ColumnStore store = new ColumnStore();
        final String[] biomeIds = new String[ChunkSnapshot.COLUMNS];
        Arrays.fill(biomeIds, "minecraft:plains");
        store.put(snapshotWithBiomes(0, 0, biomeIds), SampleSource.PREDICTED);
        assertTrue(
            store.biomeAt(0, 0).isEmpty(),
            "predicted columns are not explored data and must not answer the biome readout"
        );

        store.put(snapshotWithBiomes(0, 0, biomeIds), SampleSource.IMPORTED);
        assertEquals(Optional.of("minecraft:plains"), store.biomeAt(0, 0));

        store.put(snapshot(1, 0), SampleSource.REAL_LIVE);
        assertTrue(store.biomeAt(16, 0).isEmpty(), "captured columns without a biome id stay empty");
    }

    private static ChunkSnapshot snapshotWithBiomes(
        final int chunkX, final int chunkZ, final String[] biomeIds
    ) {
        final short[] surfaceY = new short[ChunkSnapshot.COLUMNS];
        Arrays.fill(surfaceY, (short) 64);
        final byte[] kind = new byte[ChunkSnapshot.COLUMNS];
        Arrays.fill(kind, (byte) SurfaceKind.LAND.ordinal());
        return new ChunkSnapshot(
            chunkX,
            chunkZ,
            1L,
            surfaceY,
            biomeIds,
            new byte[ChunkSnapshot.COLUMNS],
            new int[ChunkSnapshot.COLUMNS],
            new int[ChunkSnapshot.COLUMNS],
            new int[ChunkSnapshot.COLUMNS],
            kind,
            new byte[ChunkSnapshot.COLUMNS]
        );
    }

    private static ChunkSnapshot snapshot(final int chunkX, final int chunkZ) {
        return snapshot(chunkX, chunkZ, new short[ChunkSnapshot.COLUMNS]);
    }

    private static ChunkSnapshot snapshot(final int chunkX, final int chunkZ, final short[] surfaceY) {
        final byte[] kind = new byte[ChunkSnapshot.COLUMNS];
        Arrays.fill(kind, (byte) SurfaceKind.LAND.ordinal());
        return snapshot(chunkX, chunkZ, surfaceY, kind);
    }

    private static ChunkSnapshot snapshot(
        final int chunkX,
        final int chunkZ,
        final short[] surfaceY,
        final byte[] kind
    ) {
        return new ChunkSnapshot(
            chunkX,
            chunkZ,
            1L,
            surfaceY,
            new String[ChunkSnapshot.COLUMNS],
            new byte[ChunkSnapshot.COLUMNS],
            new int[ChunkSnapshot.COLUMNS],
            new int[ChunkSnapshot.COLUMNS],
            new int[ChunkSnapshot.COLUMNS],
            kind,
            new byte[ChunkSnapshot.COLUMNS]
        );
    }
}
