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
    /** Lock-free staging and commit callbacks for captured {@link ObliqueTileRasterizer.SurfaceHitBuffer}s. */
    public interface HitBufferLifecycle {
        void stage(
            TileNode<ObliqueTileKey> node,
            ObliqueTileRasterizer.SurfaceHitBuffer hitBuffer,
            long startSessionEpoch,
            long startShadowEpoch
        );

        void onCommitAccepted(TileNode<ObliqueTileKey> node);

        void onCommitDropped(TileNode<ObliqueTileKey> node);

        void afterCommitAccepted(TileNode<ObliqueTileKey> node);
    }

    private final ObliqueAdmission admission;
    private final Function<ObliqueTileKey, ObliqueColumnSource> viewProvider;
    private final BiConsumer<ObliqueTileKey, ObliqueTileRasterizer.SurfaceHitBuffer> hitBufferSink;
    private final HitBufferLifecycle hitLifecycle;
    private final LongSupplier sessionEpoch;
    private final LongSupplier shadowEpoch;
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
        this.hitLifecycle = null;
        this.sessionEpoch = sessionEpoch;
        this.shadowEpoch = () -> 0L;
    }

    public ObliqueTileSource(
        final ObliqueAdmission admission,
        final Function<ObliqueTileKey, ObliqueColumnSource> viewProvider,
        final HitBufferLifecycle hitLifecycle,
        final LongSupplier sessionEpoch,
        final LongSupplier shadowEpoch
    ) {
        this.admission = admission;
        this.viewProvider = viewProvider;
        this.hitBufferSink = null;
        this.hitLifecycle = hitLifecycle;
        this.sessionEpoch = sessionEpoch;
        this.shadowEpoch = shadowEpoch;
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
        final long startSessionEpoch = sessionEpoch.getAsLong();
        final long startShadowEpoch = shadowEpoch.getAsLong();
        final ObliqueTileRasterizer.BaseTileResult result = ObliqueTileRasterizer.rasterizeBaseTile(
            key, projection, view, scratchLocal.get(), captureHits,
            () -> node.demand == 0
                || sessionEpoch.getAsLong() != startSessionEpoch
                || shadowEpoch.getAsLong() != startShadowEpoch
        );
        if (result == null
            || sessionEpoch.getAsLong() != startSessionEpoch
            || shadowEpoch.getAsLong() != startShadowEpoch) {
            return null;
        }
        final TileUpdate update = TileUpdate.fullTile(key, result.basePixels256());
        if (captureHits && result.hitBuffer() != null) {
            if (hitLifecycle != null) {
                hitLifecycle.stage(node, result.hitBuffer(), startSessionEpoch, startShadowEpoch);
            } else if (hitBufferSink != null) {
                hitBufferSink.accept(key, result.hitBuffer());
            }
        }
        return update;
    }

    @Override
    public void onCommitAccepted(final TileNode<ObliqueTileKey> node) {
        if (hitLifecycle != null) {
            hitLifecycle.onCommitAccepted(node);
        }
    }

    @Override
    public void onCommitDropped(final TileNode<ObliqueTileKey> node) {
        if (hitLifecycle != null) {
            hitLifecycle.onCommitDropped(node);
        }
    }

    @Override
    public void afterCommitAccepted(final TileNode<ObliqueTileKey> node) {
        if (hitLifecycle != null) {
            hitLifecycle.afterCommitAccepted(node);
        }
    }

    @Override
    public AdmissionPolicy<ObliqueTileKey> admission() {
        return admission;
    }
}
