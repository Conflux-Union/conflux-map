package cn.net.rms.confluxmap.core.pyramid;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import cn.net.rms.confluxmap.core.model.TileCacheKey;
import cn.net.rms.confluxmap.core.util.TileMath;

/**
 * Pure planner turning the tile slots of one render surface's viewport into an ordered draw
 * plan. One {@link #plan} call is one frame; the instance is stateful across calls so the
 * previous frame's stand-in choice per slot position sticks until the exact tile arrives, an
 * eviction forces the next ancestor, or the viewport LOD changes. Generic over the plane's key
 * type; the grid geometry comes from {@link TileCacheKey#gridSpec()}, ancestor/descendant keys
 * from {@link TileCacheKey#parentKey()}/{@link TileCacheKey#childKey(int, int)}.
 */
public final class FramePlanner<K extends TileCacheKey> {

    public enum Plane { REAL, PREDICTED }

    /** Draws the {@code [u0, v0, u1, v1]} rectangle of {@code source}'s texture onto the world rectangle. */
    public record DrawOp<K extends TileCacheKey>(
        Plane plane,
        K source,
        float u0,
        float v0,
        float u1,
        float v1,
        long blockX,
        long blockZ,
        int sizeBlocks
    ) {}

    /**
     * Ops in list order; {@code requests} holds the slots that still need their exact tile;
     * {@code misses} holds the requested slots that have nothing resident to draw — the source
     * of URGENT demand.
     */
    public record FramePlan<K extends TileCacheKey>(
        List<DrawOp<K>> below,
        List<DrawOp<K>> real,
        List<DrawOp<K>> above,
        List<K> requests,
        List<K> misses
    ) {}

    public interface TextureLookup<K extends TileCacheKey> {
        boolean resident(K key);

        /** Resident and fully composed: every region the tile covers made it into the texture. */
        boolean complete(K key);

        /**
         * Whether any finer tile beneath {@code key} is resident. False ends the stitch above
         * {@code key}, so it must never be false while a finer tile is resident.
         */
        boolean hasResidentDescendants(K key);
    }

    public interface Freshness<K extends TileCacheKey> {
        boolean current(K key);
    }

    /** Previous frame's ancestor stand-in per continuously visible slot, one map per plane. */
    private final Map<K, K> realStandIns = new HashMap<>();
    private final Map<K, K> predictedStandIns = new HashMap<>();
    private final Set<K> visibleScratch = new HashSet<>();

    public FramePlan<K> plan(
        final List<K> realSlots,
        final List<K> predictedSlots,
        final TextureLookup<K> textures,
        final Freshness<K> freshness
    ) {
        final List<DrawOp<K>> below = new ArrayList<>();
        final List<DrawOp<K>> real = new ArrayList<>();
        final List<DrawOp<K>> above = new ArrayList<>();
        final List<K> requests = new ArrayList<>();
        final List<K> misses = new ArrayList<>();

        beginPlane(realSlots, realStandIns);
        for (final K slot : realSlots) {
            planRealSlot(slot, textures, real, misses, requests);
        }
        beginPlane(predictedSlots, predictedStandIns);
        for (final K slot : predictedSlots) {
            planPredictedSlot(slot, textures, freshness, below, above, misses, requests);
        }
        return new FramePlan<>(
            List.copyOf(below), List.copyOf(real), List.copyOf(above), List.copyOf(requests),
            List.copyOf(misses));
    }

    private void planRealSlot(
        final K slot,
        final TextureLookup<K> textures,
        final List<DrawOp<K>> real,
        final List<K> misses,
        final List<K> requests
    ) {
        if (textures.complete(slot)) {
            realStandIns.remove(slot);
            real.add(exactOp(slot, Plane.REAL));
            return;
        }
        final List<DrawOp<K>> standIns = standInOps(slot, Plane.REAL, textures, realStandIns);
        real.addAll(standIns);
        if (standIns.isEmpty()) {
            misses.add(slot);
        }
        if (textures.resident(slot)) {
            real.add(exactOp(slot, Plane.REAL));
        }
        requests.add(slot);
    }

    private void planPredictedSlot(
        final K slot,
        final TextureLookup<K> textures,
        final Freshness<K> freshness,
        final List<DrawOp<K>> below,
        final List<DrawOp<K>> above,
        final List<K> misses,
        final List<K> requests
    ) {
        if (textures.complete(slot)) {
            predictedStandIns.remove(slot);
            final DrawOp<K> exact = exactOp(slot, Plane.PREDICTED);
            if (freshness.current(slot)) {
                above.add(exact);
            } else {
                below.add(exact);
            }
            return;
        }
        final List<DrawOp<K>> standIns = standInOps(slot, Plane.PREDICTED, textures, predictedStandIns);
        below.addAll(standIns);
        if (standIns.isEmpty()) {
            misses.add(slot);
        }
        if (textures.resident(slot)) {
            below.add(exactOp(slot, Plane.PREDICTED));
        }
        requests.add(slot);
    }

    private void beginPlane(
        final List<K> slots,
        final Map<K, K> standIns
    ) {
        visibleScratch.clear();
        visibleScratch.addAll(slots);
        standIns.keySet().retainAll(visibleScratch);
    }

    /**
     * The stand-in ops covering {@code slot}: one op stretching the matching descendant rectangle
     * of the ancestor stand-in, or the slot stitched from its descendants level by level (one op
     * per resident block, drawn north-west to south-east), or nothing.
     */
    private List<DrawOp<K>> standInOps(
        final K slot,
        final Plane plane,
        final TextureLookup<K> textures,
        final Map<K, K> standIns
    ) {
        final K ancestor = resolveAncestorStandIn(slot, textures, standIns);
        if (ancestor != null) {
            return List.of(ancestorOp(slot, plane, ancestor));
        }
        if (slot.lod() == 0) {
            return List.of();
        }
        final List<DrawOp<K>> ops = new ArrayList<>();
        stitchDescendants(slot, plane, textures, ops);
        return ops;
    }

    /**
     * Stitches {@code block} from the level below it: a complete block draws its own texture into
     * its rectangle and is not subdivided, a resident-but-incomplete block also draws itself and,
     * above LOD 0, is additionally stitched from its children (the finer ops follow the coarser
     * op, so finer coverage wins where both exist), a missing block above LOD 0 is itself
     * stitched from its children, and a block with nothing resident below it stays uncovered.
     * That last case is one {@link TextureLookup#hasResidentDescendants} probe rather than a
     * walk to LOD 0, which for a missing LOD-4 tile is 340 keys a frame.
     */
    private void stitchDescendants(
        final K block,
        final Plane plane,
        final TextureLookup<K> textures,
        final List<DrawOp<K>> ops
    ) {
        if (!textures.hasResidentDescendants(block)) {
            return;
        }
        final int childLod = block.lod() - 1;
        final int childBlocks = block.gridSpec().spanUnits(childLod);
        for (int quadrantZ = 0; quadrantZ <= 1; quadrantZ++) {
            for (int quadrantX = 0; quadrantX <= 1; quadrantX++) {
                final K child = childOf(block, quadrantX, quadrantZ);
                if (textures.resident(child)) {
                    ops.add(new DrawOp<>(plane, child, 0f, 0f, 1f, 1f,
                        (long) child.gridX() * childBlocks, (long) child.gridZ() * childBlocks,
                        childBlocks));
                    if (!textures.complete(child) && childLod > 0) {
                        stitchDescendants(child, plane, textures, ops);
                    }
                } else if (childLod > 0) {
                    stitchDescendants(child, plane, textures, ops);
                }
            }
        }
    }

    /**
     * The ancestor stand-in for {@code slot}: the previous frame's choice while it is still
     * resident, else the first resident tile on the ancestor chain up to
     * {@code slot.gridSpec().maxLod()}, else null.
     */
    private K resolveAncestorStandIn(
        final K slot,
        final TextureLookup<K> textures,
        final Map<K, K> standIns
    ) {
        final K sticky = standIns.get(slot);
        if (sticky != null) {
            if (textures.resident(sticky)) {
                return sticky;
            }
            standIns.remove(slot);
        }
        int ancestorLod = slot.lod();
        K candidate = slot;
        final int maxLod = slot.gridSpec().maxLod();
        while (ancestorLod < maxLod) {
            ancestorLod++;
            candidate = parentOf(candidate);
            if (textures.resident(candidate)) {
                standIns.put(slot, candidate);
                return candidate;
            }
        }
        return null;
    }

    private static <K extends TileCacheKey> DrawOp<K> ancestorOp(
        final K slot, final Plane plane, final K ancestor
    ) {
        final int levels = ancestor.lod() - slot.lod();
        final float[] uv = new float[4];
        TileMath.descendantUv(
            levels,
            slot.gridX() - (ancestor.gridX() << levels),
            slot.gridZ() - (ancestor.gridZ() << levels),
            uv);
        final int span = slot.gridSpec().spanUnits(slot.lod());
        return new DrawOp<>(plane, ancestor, uv[0], uv[1], uv[2], uv[3],
            (long) slot.gridX() * span, (long) slot.gridZ() * span, span);
    }

    private static <K extends TileCacheKey> DrawOp<K> exactOp(final K slot, final Plane plane) {
        final int span = slot.gridSpec().spanUnits(slot.lod());
        return new DrawOp<>(plane, slot, 0f, 0f, 1f, 1f,
            (long) slot.gridX() * span, (long) slot.gridZ() * span, span);
    }

    /** The generic grid contract returns {@link TileCacheKey}; keys of one plane share one concrete type. */
    @SuppressWarnings("unchecked")
    private static <K extends TileCacheKey> K parentOf(final K key) {
        return (K) key.parentKey();
    }

    @SuppressWarnings("unchecked")
    private static <K extends TileCacheKey> K childOf(
        final K key, final int quadrantX, final int quadrantZ
    ) {
        return (K) key.childKey(quadrantX, quadrantZ);
    }
}
