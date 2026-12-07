package cn.net.rms.confluxmap.core.pyramid;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.util.TileMath;

/**
 * Pure planner turning the tile slots of one render surface's viewport into an ordered draw
 * plan. One {@link #plan} call is one frame; the instance is stateful across calls so the
 * previous frame's stand-in choice per slot position sticks until the exact tile arrives, an
 * eviction forces the next ancestor, or the viewport LOD changes.
 */
public final class FramePlanner {

    public enum Plane { REAL, PREDICTED }

    /** Draws the {@code [u0, v0, u1, v1]} rectangle of {@code source}'s texture onto the world rectangle. */
    public record DrawOp(
        Plane plane,
        TileKey source,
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
    public record FramePlan(
        List<DrawOp> below,
        List<DrawOp> real,
        List<DrawOp> above,
        List<TileKey> requests,
        List<TileKey> misses
    ) {}

    public interface TextureLookup {
        boolean resident(TileKey key);

        /** Resident and fully composed: every region the tile covers made it into the texture. */
        boolean complete(TileKey key);

        /**
         * Whether any finer tile beneath {@code key} is resident. False ends the stitch above
         * {@code key}, so it must never be false while a finer tile is resident.
         */
        boolean hasResidentDescendants(TileKey key);
    }

    public interface Freshness {
        boolean current(TileKey key);
    }

    /** Previous frame's ancestor stand-in per slot position, one map per plane. */
    private final Map<TileKey, TileKey> realStandIns = new HashMap<>();
    private final Map<TileKey, TileKey> predictedStandIns = new HashMap<>();
    private int realLod = -1;
    private int predictedLod = -1;

    public FramePlan plan(
        final List<TileKey> realSlots,
        final List<TileKey> predictedSlots,
        final TextureLookup textures,
        final Freshness freshness
    ) {
        final List<DrawOp> below = new ArrayList<>();
        final List<DrawOp> real = new ArrayList<>();
        final List<DrawOp> above = new ArrayList<>();
        final List<TileKey> requests = new ArrayList<>();
        final List<TileKey> misses = new ArrayList<>();

        realLod = beginPlane(realSlots, realLod, realStandIns);
        for (final TileKey slot : realSlots) {
            planRealSlot(slot, textures, real, misses, requests);
        }
        predictedLod = beginPlane(predictedSlots, predictedLod, predictedStandIns);
        for (final TileKey slot : predictedSlots) {
            planPredictedSlot(slot, textures, freshness, below, above, misses, requests);
        }
        return new FramePlan(
            List.copyOf(below), List.copyOf(real), List.copyOf(above), List.copyOf(requests),
            List.copyOf(misses));
    }

    private void planRealSlot(
        final TileKey slot,
        final TextureLookup textures,
        final List<DrawOp> real,
        final List<TileKey> misses,
        final List<TileKey> requests
    ) {
        if (textures.complete(slot)) {
            realStandIns.remove(slot);
            real.add(exactOp(slot, Plane.REAL));
            return;
        }
        final List<DrawOp> standIns = standInOps(slot, Plane.REAL, textures, realStandIns);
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
        final TileKey slot,
        final TextureLookup textures,
        final Freshness freshness,
        final List<DrawOp> below,
        final List<DrawOp> above,
        final List<TileKey> misses,
        final List<TileKey> requests
    ) {
        if (textures.complete(slot)) {
            predictedStandIns.remove(slot);
            final DrawOp exact = exactOp(slot, Plane.PREDICTED);
            if (freshness.current(slot)) {
                above.add(exact);
            } else {
                below.add(exact);
            }
            return;
        }
        final List<DrawOp> standIns = standInOps(slot, Plane.PREDICTED, textures, predictedStandIns);
        below.addAll(standIns);
        if (standIns.isEmpty()) {
            misses.add(slot);
        }
        if (textures.resident(slot)) {
            below.add(exactOp(slot, Plane.PREDICTED));
        }
        requests.add(slot);
    }

    private static int beginPlane(
        final List<TileKey> slots,
        final int previousLod,
        final Map<TileKey, TileKey> standIns
    ) {
        final int lod = slots.isEmpty() ? -1 : slots.get(0).lod();
        if (lod != previousLod) {
            standIns.clear();
        }
        return lod;
    }

    /**
     * The stand-in ops covering {@code slot}: one op stretching the matching descendant rectangle
     * of the ancestor stand-in, or the slot stitched from its descendants level by level (one op
     * per resident block, drawn north-west to south-east), or nothing.
     */
    private List<DrawOp> standInOps(
        final TileKey slot,
        final Plane plane,
        final TextureLookup textures,
        final Map<TileKey, TileKey> standIns
    ) {
        final TileKey ancestor = resolveAncestorStandIn(slot, textures, standIns);
        if (ancestor != null) {
            return List.of(ancestorOp(slot, plane, ancestor));
        }
        if (slot.lod() == 0) {
            return List.of();
        }
        final List<DrawOp> ops = new ArrayList<>();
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
        final TileKey block,
        final Plane plane,
        final TextureLookup textures,
        final List<DrawOp> ops
    ) {
        if (!textures.hasResidentDescendants(block)) {
            return;
        }
        final int childLod = block.lod() - 1;
        final int childBlocks = TileMath.blocksPerTile(childLod);
        for (int quadrantZ = 0; quadrantZ <= 1; quadrantZ++) {
            for (int quadrantX = 0; quadrantX <= 1; quadrantX++) {
                final TileKey child = new TileKey(
                    block.world(), block.dimension(), block.layerId(), childLod,
                    TileMath.childTile(block.tileX(), quadrantX),
                    TileMath.childTile(block.tileZ(), quadrantZ));
                if (textures.resident(child)) {
                    ops.add(new DrawOp(plane, child, 0f, 0f, 1f, 1f,
                        (long) child.tileX() * childBlocks, (long) child.tileZ() * childBlocks,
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
     * {@code TileMath.MAX_LOD}, else null.
     */
    private TileKey resolveAncestorStandIn(
        final TileKey slot,
        final TextureLookup textures,
        final Map<TileKey, TileKey> standIns
    ) {
        final TileKey sticky = standIns.get(slot);
        if (sticky != null) {
            if (textures.resident(sticky)) {
                return sticky;
            }
            standIns.remove(slot);
        }
        int ancestorLod = slot.lod();
        int ancestorX = slot.tileX();
        int ancestorZ = slot.tileZ();
        while (ancestorLod < TileMath.MAX_LOD) {
            ancestorLod++;
            ancestorX = TileMath.parentTile(ancestorX);
            ancestorZ = TileMath.parentTile(ancestorZ);
            final TileKey candidate = new TileKey(
                slot.world(), slot.dimension(), slot.layerId(), ancestorLod, ancestorX, ancestorZ);
            if (textures.resident(candidate)) {
                standIns.put(slot, candidate);
                return candidate;
            }
        }
        return null;
    }

    private static DrawOp ancestorOp(final TileKey slot, final Plane plane, final TileKey ancestor) {
        final int levels = ancestor.lod() - slot.lod();
        final float[] uv = new float[4];
        TileMath.descendantUv(
            levels,
            slot.tileX() - (ancestor.tileX() << levels),
            slot.tileZ() - (ancestor.tileZ() << levels),
            uv);
        return new DrawOp(plane, ancestor, uv[0], uv[1], uv[2], uv[3],
            (long) slot.tileX() * TileMath.blocksPerTile(slot.lod()),
            (long) slot.tileZ() * TileMath.blocksPerTile(slot.lod()),
            TileMath.blocksPerTile(slot.lod()));
    }

    private static DrawOp exactOp(final TileKey slot, final Plane plane) {
        return new DrawOp(plane, slot, 0f, 0f, 1f, 1f,
            (long) slot.tileX() * TileMath.blocksPerTile(slot.lod()),
            (long) slot.tileZ() * TileMath.blocksPerTile(slot.lod()),
            TileMath.blocksPerTile(slot.lod()));
    }
}
