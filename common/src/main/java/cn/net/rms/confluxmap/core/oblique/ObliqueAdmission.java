package cn.net.rms.confluxmap.core.oblique;

import cn.net.rms.confluxmap.core.pyramid.AdmissionPolicy;
import cn.net.rms.confluxmap.core.pyramid.DemandRegistry;
import cn.net.rms.confluxmap.core.pyramid.TileNode;

/**
 * Admission ordering for the 2.5D oblique tile pyramid: urgent/viewport tiles always beat
 * preload-ring tiles, and ties break outward from the oblique viewport center {@code (centerU, centerV)}.
 */
public final class ObliqueAdmission implements AdmissionPolicy<ObliqueTileKey> {
    private record Center(float u, float v) {
    }

    private volatile Center center = new Center(0.0f, 0.0f);

    public void setViewportCenter(final float centerU, final float centerV) {
        this.center = new Center(centerU, centerV);
    }

    @Override
    public int tier(final TileNode<ObliqueTileKey> node) {
        if ((node.demand & DemandRegistry.URGENT) != 0) {
            return 0;
        }
        if ((node.demand & DemandRegistry.VIEWPORT) != 0) {
            return 1;
        }
        return 2;
    }

    @Override
    public int compare(final TileNode<ObliqueTileKey> a, final TileNode<ObliqueTileKey> b) {
        int c = Integer.compare(tier(a), tier(b));
        if (c != 0) {
            return c;
        }
        final Center current = center;
        final float da = distSq(a.key, current.u(), current.v());
        final float db = distSq(b.key, current.u(), current.v());
        c = Float.compare(da, db);
        if (c != 0) {
            return c;
        }
        // Prefer finer LODs on distance ties so higher-detail tiles settle first.
        c = Integer.compare(a.key.lod(), b.key.lod());
        if (c != 0) {
            return c;
        }
        c = Integer.compare(a.key.vTile(), b.key.vTile());
        return c != 0 ? c : Integer.compare(a.key.uTile(), b.key.uTile());
    }

    private static float distSq(final ObliqueTileKey key, final float cu, final float cv) {
        final float half = key.spanUnits() * 0.5f;
        final float du = (key.originU() + half) - cu;
        final float dv = (key.originV() + half) - cv;
        return du * du + dv * dv;
    }
}
