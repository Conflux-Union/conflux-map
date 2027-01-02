package cn.net.rms.confluxmap.core.export;

import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.loadstate.ChunkLoadOverlayStyle.Palette;
import cn.net.rms.confluxmap.core.net.ChunkLoadBand;
import cn.net.rms.confluxmap.core.net.LoadStateDeltaS2C;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.core.util.ChunkKeys;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Immutable chunk-load-state color plane captured for one export. */
public final class MapExportLoadState {
    private static final MapExportLoadState EMPTY = new MapExportLoadState(List.of());

    private final Map<Long, ChunkLoadBand> bands;
    private final Palette palette;

    public MapExportLoadState(final List<LoadStateDeltaS2C.Entry> entries) {
        this(entries, ConfluxConfig.DEFAULT_CHUNK_LOAD_TRANSPARENCY);
    }

    public MapExportLoadState(final List<LoadStateDeltaS2C.Entry> entries, final int transparency) {
        palette = Palette.forTransparency(transparency);
        final Map<Long, ChunkLoadBand> copy = new HashMap<>();
        for (final LoadStateDeltaS2C.Entry entry : entries) {
            if (entry.band() != ChunkLoadBand.UNLOADED) {
                copy.put(ChunkKeys.pack(entry.chunkX(), entry.chunkZ()), entry.band());
            }
        }
        bands = Map.copyOf(copy);
    }

    public static MapExportLoadState empty() {
        return EMPTY;
    }

    public int overlayAt(
        final int blockX,
        final int blockZ,
        final MapExportResolution resolution
    ) {
        return overlayAt(blockX, blockZ, resolution, palette);
    }

    Palette palette() {
        return palette;
    }

    // Server-paged tiles supply the bands, while the export snapshot owns the color settings.
    int overlayAt(final int blockX, final int blockZ, final MapExportResolution resolution,
                  final Palette colors) {
        final ChunkLoadBand band = bands.get(ChunkKeys.pack(blockX >> 4, blockZ >> 4));
        if (band == null) {
            return Argb.TRANSPARENT;
        }
        final int fill = colors.fill(band);
        final int chunkPixels = 16 >> resolution.lod();
        if (chunkPixels < 4) {
            return fill;
        }
        final int pixelX = (blockX >> resolution.lod()) & (chunkPixels - 1);
        final int pixelZ = (blockZ >> resolution.lod()) & (chunkPixels - 1);
        return pixelX == 0 || pixelZ == 0 || pixelX == chunkPixels - 1 || pixelZ == chunkPixels - 1
            ? Argb.over(colors.outline(), fill)
            : fill;
    }
}
