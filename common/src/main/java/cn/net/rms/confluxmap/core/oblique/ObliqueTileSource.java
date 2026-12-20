package cn.net.rms.confluxmap.core.oblique;

import cn.net.rms.confluxmap.core.model.TileGridSpec;
import cn.net.rms.confluxmap.core.pyramid.AdmissionPolicy;
import cn.net.rms.confluxmap.core.pyramid.TileNode;
import cn.net.rms.confluxmap.core.pyramid.TileSource;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * {@link TileSource} producing time-invariant {@code 256x256} 2.5D Lite Mode terrain base tiles
 * through the shared {@code TilePyramid<ObliqueTileKey>} + {@code TileScheduler<ObliqueTileKey>}
 * machinery (Section 5.1 & 5.2).
 *
 * <p>Never depends on daylight time: base tiles are generated once per spatial/view key and
 * tinted on the GPU via native 2D vertex colors while decoupled {@code 128x128} shadows compute
 * asynchronously from the captured {@link ObliqueTileRasterizer.SurfaceHitBuffer}.
 */
public final class ObliqueTileSource implements TileSource<ObliqueTileKey> {
    private final ObliqueAdmission admission;
    private final Function<ObliqueTileKey, ObliqueColumnSource> viewProvider;
    private final BiConsumer<ObliqueTileKey, ObliqueTileRasterizer.SurfaceHitBuffer> hitBufferSink;
    private final LongSupplier sessionEpoch;
    private final ThreadLocal<ObliqueTileRasterizer.Scratch> scratchLocal =
        ThreadLocal.withInitial(ObliqueTileRasterizer.Scratch::new);

    public ObliqueTileSource(
        final ObliqueAdmission admission,
        final Function<ObliqueTileKey, ObliqueColumnSource> viewProvider,
        final BiConsumer<ObliqueTileKey, ObliqueTileRasterizer.SurfaceHitBuffer> hitBufferSink
    ) {
        this(admission, viewProvider, hitBufferSink, () -> 0L);
    }

    public ObliqueTileSource(
        final ObliqueAdmission admission,
        final Function<ObliqueTileKey, ObliqueColumnSource> viewProvider,
        final BiConsumer<ObliqueTileKey, ObliqueTileRasterizer.SurfaceHitBuffer> hitBufferSink,
        final LongSupplier sessionEpoch
    ) {
        this.admission = admission;
        this.viewProvider = viewProvider;
        this.hitBufferSink = hitBufferSink;
        this.sessionEpoch = sessionEpoch;
    }

    @Override
    public boolean serves(final ObliqueTileKey key) {
        return key != null && key.lod() >= 0 && key.lod() <= TileGridSpec.OBLIQUE_25D.maxLod();
    }

    @Override
    public boolean cheapFor(final TileNode<ObliqueTileKey> node) {
        return false;
    }

    @Override
    public boolean isCurrent(final TileNode<ObliqueTileKey> node) {
        return true;
    }

    @Override
    public TileUpdate compose(final TileNode<ObliqueTileKey> node) {
        final ObliqueTileKey key = node.key;
        final ObliqueColumnSource view = viewProvider.apply(key);
        if (view == null) {
            return null;
        }
        final ObliqueProjection projection = ObliqueProjection.liteDefault(key.yaw());
        final boolean captureHits = key.lod() <= ObliqueShadowCache.MAX_SHADOW_LOD;
        final long startEpoch = sessionEpoch.getAsLong();
        final ObliqueTileRasterizer.BaseTileResult result = ObliqueTileRasterizer.rasterizeBaseTile(
            key, projection, view, scratchLocal.get(), captureHits,
            () -> node.demand == 0 || sessionEpoch.getAsLong() != startEpoch
        );
        if (result == null || sessionEpoch.getAsLong() != startEpoch) {
            return null;
        }
        if (captureHits && result.hitBuffer() != null && hitBufferSink != null) {
            hitBufferSink.accept(key, result.hitBuffer());
        }
        return TileUpdate.fullTile(key, result.basePixels256());
    }

    @Override
    public AdmissionPolicy<ObliqueTileKey> admission() {
        return admission;
    }
}
