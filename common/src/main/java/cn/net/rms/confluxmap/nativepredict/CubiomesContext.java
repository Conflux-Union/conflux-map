package cn.net.rms.confluxmap.nativepredict;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A live cubiomes generator handle for one (mcVersion, seed, dim) triple. Thread-confined by
 * contract: create it and call every method from a single thread only. cubiomes' Generator and
 * SurfaceNoise structs are plain mutable memory with no internal locking (confirmed by
 * inspection - see native/shim/confluxnative.c's header comment), so concurrent use of the
 * <em>same</em> context from two threads is undefined behavior; a second context on a second
 * thread is always safe on its own. {@link CubiomesContexts} is what actually enforces the
 * "one context per thread" half of that contract - prefer it over calling {@link #create}
 * directly.
 *
 * <p>{@link #close()} is idempotent - closing an already-closed context is a no-op, not an
 * error - and every query method throws {@link IllegalStateException} once closed.
 */
public final class CubiomesContext implements AutoCloseable {
    public static final int STATUS_FEATURE_PARTIAL = 7;

    /**
     * Chest cap per structure instance for {@link #structureChests}; callers size their
     * position/seed/table arrays from it (or smaller, the native side clamps and reports the
     * full chest count so truncation stays visible).
     */
    public static final int MAX_CHESTS_PER_STRUCTURE = 32;
    /** Roll cap per loot table ({@code LootTableContext.generated_items[27]} in the fork). */
    public static final int MAX_LOOT_STACKS = 27;
    /**
     * Enchantment capacity per stack ({@code ItemStack.enchantments[16]} in the fork). {@link
     * #rollChestLoot} takes the total flattened capacity across all stacks - allocating
     * {@link #MAX_LOOT_STACKS} &times; this covers the worst case.
     */
    public static final int MAX_ENCHANTS_PER_STACK = 16;

    private static final int MC_26_3 = 35;
    private static final int MC_26_4 = 36;

    private final long handle;
    private final AtomicBoolean closed = new AtomicBoolean();

    private CubiomesContext(final long handle) {
        this.handle = handle;
    }

    /**
     * Creates a context for {@code mcVersion} (a cubiomes {@code MCVersion} int, see {@link
     * McVersions}), {@code seed}, and {@code dim} ({@code -1} = Nether, {@code 0} = Overworld,
     * {@code 1} = End).
     * Returns {@code null} for any invalid input instead of throwing - callers must check.
     */
    static CubiomesContext create(final int mcVersion, final long seed, final int dim, final int flags) {
        final long handle = CubiomesNative.cfxCreate(mcVersion, seed, dim, flags);
        if (handle != 0) {
            return new CubiomesContext(handle);
        }
        // Prebuilt native libraries predating the MC_26_4 bump reject MC_26_4 with NULL;
        // fall back cleanly to MC_26_3 until buildNativesAll refreshes native/prebuilt/.
        if (mcVersion == MC_26_4) {
            final long fallback = CubiomesNative.cfxCreate(MC_26_3, seed, dim, flags);
            return fallback == 0 ? null : new CubiomesContext(fallback);
        }
        return null;
    }

    /** Fills {@code out} (length &ge; {@code w*h}) with biome ids for a {@code w*h} rectangle at {@code scale}. */
    public int biomes(final int scale, final int x, final int z, final int w, final int h, final int[] out) {
        requireOpen();
        requireCapacity(out, w, h);
        return CubiomesNative.cfxBiomes(handle, scale, x, z, w, h, out);
    }

    /** Strided biome grid; adjacent output cells are {@code stride} native coordinates apart. */
    public int biomesStrided(
        final int scale, final int x, final int z, final int w, final int h, final int stride, final int[] out
    ) {
        requireOpen();
        requireCapacity(out, w, h);
        return CubiomesNative.cfxBiomesStrided(handle, scale, x, z, w, h, stride, out);
    }

    /**
     * Sparse strided coarse-biome grid for wide-area search: one independent biome-source
     * query per output cell. Unsupported (dimension, scale) combinations return
     * {@code CFX_ERR_BAD_ARGS}; callers fall back to {@link #biomesStrided}.
     */
    public int biomesSparseStrided(
        final int scale, final int x, final int z, final int w, final int h, final int stride, final int[] out
    ) {
        requireOpen();
        requireCapacity(out, w, h);
        return CubiomesNative.cfxBiomesSparseStrided(handle, scale, x, z, w, h, stride, out);
    }

    /**
     * Search-targeted sparse grid: cells that cannot be {@code targetBiomeId} (Overworld
     * post-1.18 scale 16, by climate-parameter envelope) are rejected cheaply and reported
     * as {@code -1}; every other cell carries its real biome id. Same supported (dimension,
     * scale) combinations as {@link #biomesSparseStrided}.
     */
    public int biomesScanStrided(
        final int scale, final int x, final int z, final int w, final int h, final int stride,
        final int targetBiomeId, final int[] out
    ) {
        requireOpen();
        requireCapacity(out, w, h);
        return CubiomesNative.cfxBiomesScanStrided(
            handle, scale, x, z, w, h, stride, targetBiomeId, out
        );
    }

    /** Nether-only strided biome grid sampled at one block Y. */
    public int biomesAtYStrided(
        final int blockY,
        final int scale,
        final int x,
        final int z,
        final int w,
        final int h,
        final int stride,
        final int[] out
    ) {
        requireOpen();
        requireCapacity(out, w, h);
        return CubiomesNative.cfxBiomesAtYStrided(
            handle, blockY, scale, x, z, w, h, stride, out
        );
    }

    /** Overworld-only: floored block heights (+ biome ids) for a {@code w*h} rectangle at 1:4 scale. */
    public int heights(final int x4, final int z4, final int w, final int h, final int[] outY, final int[] outIds) {
        requireOpen();
        requireCapacity(outY, w, h);
        requireCapacity(outIds, w, h);
        return CubiomesNative.cfxHeights(handle, x4, z4, w, h, outY, outIds);
    }

    /** Overworld-only block-scale solid/fluid/final base-surface columns. */
    public int surfaceColumns(
        final int blockX,
        final int blockZ,
        final int w,
        final int h,
        final int stride,
        final int[] outSolidY,
        final int[] outFluidY,
        final int[] outSurfaceY,
        final int[] outFlags
    ) {
        requireOpen();
        requireCapacity(outSolidY, w, h);
        requireCapacity(outFluidY, w, h);
        requireCapacity(outSurfaceY, w, h);
        requireCapacity(outFlags, w, h);
        return CubiomesNative.cfxSurfaceColumns(
            handle, blockX, blockZ, w, h, stride,
            outSolidY, outFluidY, outSurfaceY, outFlags
        );
    }

    /** Cheap terrain overview at the caller's final output positions. */
    public int overviewHeights(
        final int blockX,
        final int blockZ,
        final int w,
        final int h,
        final int stride,
        final int[] outTerrainY
    ) {
        requireOpen();
        requireCapacity(outTerrainY, w, h);
        return CubiomesNative.cfxOverviewHeights(
            handle, blockX, blockZ, w, h, stride, outTerrainY
        );
    }

    /**
     * Coarse-lattice overview reserved for the LOD2-4 anchor sweeps. Pre-1.18 worlds skip
     * depth-noise octaves shorter than half the sampling stride, bound to this entry and
     * never to the window geometry; 1.18+ matches {@link #overviewHeights}. Waterline-band
     * and exact-residual queries must use the full-detail entry.
     */
    public int overviewHeightsCoarse(
        final int blockX,
        final int blockZ,
        final int w,
        final int h,
        final int stride,
        final int[] outTerrainY
    ) {
        requireOpen();
        requireCapacity(outTerrainY, w, h);
        return CubiomesNative.cfxOverviewHeightsCoarse(
            handle, blockX, blockZ, w, h, stride, outTerrainY
        );
    }

    /** Overworld surface biomes resolved from an already-sampled solid terrain grid. */
    public int surfaceBiomes(
        final int blockX,
        final int blockZ,
        final int w,
        final int h,
        final int stride,
        final int[] terrainY,
        final int[] outBiomeIds
    ) {
        requireOpen();
        requireCapacity(terrainY, w, h);
        requireCapacity(outBiomeIds, w, h);
        return CubiomesNative.cfxSurfaceBiomes(
            handle, blockX, blockZ, w, h, stride, terrainY, outBiomeIds
        );
    }

    /**
     * Exact overview heights at n independent block positions - see
     * {@link CubiomesNative#cfxOverviewHeightsSparse} for the flat-array contract and the
     * all-or-nothing status.
     */
    public int overviewHeightsSparse(
        final int[] blockX,
        final int[] blockZ,
        final int n,
        final int[] outTerrainY
    ) {
        requireOpen();
        requireCapacity(blockX, n);
        requireCapacity(blockZ, n);
        requireCapacity(outTerrainY, n);
        return CubiomesNative.cfxOverviewHeightsSparse(handle, blockX, blockZ, n, outTerrainY);
    }

    /**
     * Height-aware surface biomes for n uniformly-shaped cells - see
     * {@link CubiomesNative#cfxSurfaceBiomesSparse} for the flat-array contract and the
     * all-or-nothing status.
     */
    public int surfaceBiomesSparse(
        final int[] cellX,
        final int[] cellZ,
        final int edge,
        final int stride,
        final int[] terrainYPacked,
        final int n,
        final int[] outBiomeIdsPacked
    ) {
        requireOpen();
        final long points = (long) n * edge * edge;
        if (points < 0 || points > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("flat cell storage overflow: " + points);
        }
        requireCapacity(cellX, n);
        requireCapacity(cellZ, n);
        requireCapacity(terrainYPacked, (int) points);
        requireCapacity(outBiomeIdsPacked, (int) points);
        return CubiomesNative.cfxSurfaceBiomesSparse(
            handle, cellX, cellZ, edge, stride, terrainYPacked, n, outBiomeIdsPacked
        );
    }

    /**
     * Native handle for the engine-level batch dispatch entries: a wave leader passes its
     * own context's generator state to the static batch calls (see
     * {@link #overviewHeightsCoarseBatch}). The context stays thread-confined - resolve it
     * and call this on the owning thread only.
     */
    public long handleForBatch() {
        requireOpen();
        return handle;
    }

    /**
     * Batched coarse-lattice overview over parallel per-tile arrays - see
     * {@link CubiomesNative#cfxOverviewHeightsCoarseBatch} for the flat-array contract,
     * the per-tile failure bitmap, and the 0/nonzero return split.
     */
    public int overviewHeightsCoarseBatch(
        final int[] blockX,
        final int[] blockZ,
        final int[] w,
        final int[] h,
        final int[] stride,
        final int n,
        final int[] outTerrainY,
        final int[] failMask
    ) {
        requireOpen();
        requireBatchShape(blockX, blockZ, w, h, stride, n);
        requireCapacity(outTerrainY, flatCells(w, h, n));
        requireCapacity(failMask, 1);
        return CubiomesNative.cfxOverviewHeightsCoarseBatch(
            handleForBatch(), blockX, blockZ, w, h, stride, n, outTerrainY, failMask
        );
    }

    /**
     * Batched surface biomes from flat caller-filled terrain planes - see
     * {@link CubiomesNative#cfxSurfaceBiomesBatch} for the flat-array contract; {@code sha}
     * must be this handle's voronoi sha.
     */
    public int surfaceBiomesBatch(
        final long sha,
        final int[] blockX,
        final int[] blockZ,
        final int[] w,
        final int[] h,
        final int[] stride,
        final int[] terrainY,
        final int n,
        final int[] outBiomeIds,
        final int[] failMask
    ) {
        requireOpen();
        requireBatchShape(blockX, blockZ, w, h, stride, n);
        final int flat = flatCells(w, h, n);
        requireCapacity(terrainY, flat);
        requireCapacity(outBiomeIds, flat);
        requireCapacity(failMask, 1);
        return CubiomesNative.cfxSurfaceBiomesBatch(
            handleForBatch(), sha, blockX, blockZ, w, h, stride, terrainY, n, outBiomeIds, failMask
        );
    }

    /**
     * The context's stored voronoi sha ({@code Generator.sha}) - the value {@link
     * #surfaceBiomesBatch} validates its {@code sha} argument against. Read-only; the shim
     * returns the stored value without recomputing anything.
     */
    public long voronoiSha() {
        requireOpen();
        return CubiomesNative.cfxVoronoiSHA(handle);
    }

    private static void requireBatchShape(
        final int[] blockX,
        final int[] blockZ,
        final int[] w,
        final int[] h,
        final int[] stride,
        final int n
    ) {
        if (n <= 0) {
            throw new IllegalArgumentException("batch size must be positive: " + n);
        }
        requireCapacity(blockX, n);
        requireCapacity(blockZ, n);
        requireCapacity(w, n);
        requireCapacity(h, n);
        requireCapacity(stride, n);
    }

    /** Combined flat storage the batch's per-tile {@code w*h} planes occupy. */
    private static int flatCells(final int[] w, final int[] h, final int n) {
        long total = 0;
        for (int i = 0; i < n; i++) {
            total += (long) w[i] * (long) h[i];
        }
        if (total < 0 || total > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("flat batch storage overflow: " + total);
        }
        return (int) total;
    }

    /** Strided Overworld height grid at 1:4 native scale. */
    public int heightsStrided(
        final int x4, final int z4, final int w, final int h, final int stride, final int[] outY, final int[] outIds
    ) {
        requireOpen();
        requireCapacity(outY, w, h);
        requireCapacity(outIds, w, h);
        return CubiomesNative.cfxHeightsStrided(handle, x4, z4, w, h, stride, outY, outIds);
    }

    /** End-only: floored End surface heights for a {@code w*h} rectangle at 1:4 scale ({@code 0} = no surface). */
    public int endHeights(final int x4, final int z4, final int w, final int h, final int[] outY) {
        requireOpen();
        requireCapacity(outY, w, h);
        return CubiomesNative.cfxEndHeights(handle, x4, z4, w, h, outY);
    }

    /** Strided End height grid at 1:4 native scale. */
    public int endHeightsStrided(
        final int x4, final int z4, final int w, final int h, final int stride, final int[] outY
    ) {
        requireOpen();
        requireCapacity(outY, w, h);
        return CubiomesNative.cfxEndHeightsStrided(handle, x4, z4, w, h, stride, outY);
    }

    /**
     * Overworld-only natural vegetation candidates for one supported-version chunk. All field
     * arrays must have the same capacity; {@code outCount[0]} receives the number of records on
     * success.
     */
    public int treeCandidates(
        final int chunkX, final int chunkZ,
        final int[] outX, final int[] outY, final int[] outZ, final int[] outType,
        final int[] outBiome, final int[] outFlags, final int[] outCount
    ) {
        requireOpen();
        final int capacity = outX.length;
        requireCapacity(outY, capacity);
        requireCapacity(outZ, capacity);
        requireCapacity(outType, capacity);
        requireCapacity(outBiome, capacity);
        requireCapacity(outFlags, capacity);
        requireCapacity(outCount, 1);
        return CubiomesNative.cfxTreeCandidates(
            handle, chunkX, chunkZ, outX, outY, outZ, outType, outBiome, outFlags, outCount, capacity
        );
    }

    /**
     * Packs one structure-attempt block position per region in {@code [regX0,regX1] x
     * [regZ0,regZ1]} into {@code out}, up to {@code out.length} entries. Returns the number
     * written; see {@link CubiomesNative#cfxStructures} for the packing format and for why a
     * region can legitimately contribute nothing.
     */
    public int structures(final int structType, final int regX0, final int regZ0, final int regX1, final int regZ1, final long[] out) {
        requireOpen();
        return CubiomesNative.cfxStructures(handle, structType, regX0, regZ0, regX1, regZ1, out, out.length);
    }

    /** Structure attempts from a region rectangle after cubiomes' generation-viability checks. */
    public int viableStructures(
        final int structType,
        final int regX0,
        final int regZ0,
        final int regX1,
        final int regZ1,
        final long[] out
    ) {
        return viableStructures(
            structType, regX0, regZ0, regX1, regZ1, out, new int[out.length]
        );
    }

    /** Viable structure attempts with one type-specific variant code per returned position. */
    public int viableStructures(
        final int structType,
        final int regX0,
        final int regZ0,
        final int regX1,
        final int regZ1,
        final long[] out,
        final int[] outVariants
    ) {
        requireOpen();
        requireCapacity(outVariants, out.length);
        return CubiomesNative.cfxViableStructures(
            handle, structType, regX0, regZ0, regX1, regZ1,
            out, outVariants, out.length
        );
    }

    /** All strongholds for the current seed, ordered by Vanilla's ring iterator. */
    public int strongholds(final long[] out) {
        requireOpen();
        return CubiomesNative.cfxStrongholds(handle, out, out.length);
    }

    /** Writes the nearest viable structure within {@code maxRadius} to {@code out[0]}. */
    public boolean nearestStructure(
        final int structType,
        final int blockX,
        final int blockZ,
        final int maxRadius,
        final long[] out
    ) {
        return nearestStructure(
            structType, blockX, blockZ, maxRadius, out, new int[out.length]
        );
    }

    /** Nearest viable structure and its type-specific variant code. */
    public boolean nearestStructure(
        final int structType,
        final int blockX,
        final int blockZ,
        final int maxRadius,
        final long[] out,
        final int[] outVariant
    ) {
        requireOpen();
        requireCapacity(out, 1);
        requireCapacity(outVariant, 1);
        return CubiomesNative.cfxNearestStructure(
            handle, structType, blockX, blockZ, maxRadius, out, outVariant
        ) == 1;
    }

    /** Generation viability check, including dedicated terrain checks where cubiomes provides one. */
    public boolean structureViable(final int structType, final int blockX, final int blockZ) {
        requireOpen();
        return CubiomesNative.cfxStructureViable(handle, structType, blockX, blockZ) != 0;
    }

    /**
     * Chest loot metadata for one structure instance: chest positions, per-chest loot seeds and
     * loot table names - the variant is recomputed internally, the same way {@link
     * #viableStructures}/{@link #nearestStructure} do it. Writes up to {@code maxChests} chests
     * (clamped to the output arrays' capacity; size them from {@link
     * #MAX_CHESTS_PER_STRUCTURE}): {@code outPositions} as (x, y, z) triples, {@code outSeeds}
     * one loot seed per chest, {@code outTables} one table name per chest
     * ("chests/pillager_outpost" style). The chest Y is the fork's piece Y, which bastion and
     * camp pieces leave unset - those arrive as 0, with the surface height left to the caller.
     * Shares the fork's process-global loot-table registry with {@link #rollChestLoot} -
     * callers must not run the two concurrently. Returns the chest count, or a negative status:
     * -1 pieces/chests unsupported for this type or version, -2 native fault. A return value
     * above the written count means the outputs truncated.
     */
    public int structureChests(
        final int structType,
        final int blockX,
        final int blockZ,
        final int maxChests,
        final int[] outPositions,
        final long[] outSeeds,
        final String[] outTables
    ) {
        requireOpen();
        final int capacity = Math.min(
            maxChests,
            Math.min(outPositions.length / 3, Math.min(outSeeds.length, outTables.length))
        );
        return CubiomesNative.cfxStructureChests(
            handle, structType, blockX, blockZ, capacity, outPositions, outSeeds, outTables
        );
    }

    /**
     * Rolls one loot table with one seed - see {@link CubiomesNative#cfxRollChestLoot} for the
     * full contract. Writes up to {@code maxStacks} stacks (clamped to the output arrays;
     * size them from {@link #MAX_LOOT_STACKS}). {@code outItemCounts[i]} receives the fork's
     * per-stack item count of stack {@code i} (a shorter array just bounds the writes; null
     * is a -2 fault). {@code maxEnchants} is the total flattened
     * capacity across all stacks - {@link #MAX_LOOT_STACKS} &times; {@link
     * #MAX_ENCHANTS_PER_STACK} covers the worst case, and the flattened arrays
     * ({@code outEnchantNames}/{@code outEnchantLevels}) must both hold it. Returns the stack
     * count, or a negative status: -1 table/version not rollable, -2 native fault.
     *
     * <p>Thread safety: the fork's loot-table contexts are process-global statics mutated by a
     * roll ({@code set_loot_seed}/{@code generate_loot}), so concurrent rolls can interleave
     * and produce wrong or mixed stacks. Rolls must be serialized across threads and against
     * {@link #structureChests} - callers hold the same discipline, one static lock around the
     * whole native section of a loot query.
     */
    public int rollChestLoot(
        final String lootTable,
        final long lootSeed,
        final int maxStacks,
        final int[] outCounts,
        final int[] outItemCounts,
        final String[] outItemNames,
        final String[] outEffects,
        final String[] outEnchantNames,
        final int[] outEnchantLevels,
        final int maxEnchants
    ) {
        requireOpen();
        final int stackCapacity = Math.min(
            maxStacks,
            Math.min(outCounts.length - 1, Math.min(outItemNames.length, outEffects.length))
        );
        final int enchantCapacity = Math.min(
            maxEnchants, Math.min(outEnchantNames.length, outEnchantLevels.length)
        );
        return CubiomesNative.cfxRollChestLoot(
            handle, lootTable, lootSeed, stackCapacity,
            outCounts, outItemCounts, outItemNames, outEffects, outEnchantNames, outEnchantLevels,
            enchantCapacity
        );
    }

    /**
     * Packed stage accounting for this context's sampling so far - see {@link
     * CubiomesNative#cfxStageStats}. Read before and after a tile's sampling and diff the two
     * packed values; the context is thread-confined, so no other tile interleaves.
     */
    public long stageStats() {
        requireOpen();
        return CubiomesNative.cfxStageStats(handle);
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            CubiomesNative.cfxDestroy(handle);
        }
    }

    private void requireOpen() {
        if (closed.get()) {
            throw new IllegalStateException("CubiomesContext already closed");
        }
    }

    private static void requireCapacity(final int[] array, final int w, final int h) {
        final long needed = (long) w * (long) h;
        if (needed < 0 || array.length < needed) {
            throw new IllegalArgumentException("array too small: need " + needed + ", got " + array.length);
        }
    }

    private static void requireCapacity(final int[] array, final int needed) {
        if (array.length < needed) {
            throw new IllegalArgumentException("array too small: need " + needed + ", got " + array.length);
        }
    }

    private static void requireCapacity(final long[] array, final int needed) {
        if (array.length < needed) {
            throw new IllegalArgumentException("array too small: need " + needed + ", got " + array.length);
        }
    }
}
