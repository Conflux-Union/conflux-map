package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.relief.Projection;
import cn.net.rms.confluxmap.relief.bake.BlockLooks;
import cn.net.rms.confluxmap.relief.bake.TileBaker;
import cn.net.rms.confluxmap.relief.bake.TurnedSource;
import cn.net.rms.confluxmap.relief.data.TileStore;
import cn.net.rms.confluxmap.relief.render.MapLevel;
import java.io.IOException;
import java.util.HashMap;
import java.util.concurrent.CancellationException;

/** Capture render-thread state now. Trace the visible cave tiles only when the export needs them. */
final class ReliefCacheSnapshot {
    private ReliefCacheSnapshot() {}

    static MapCacheExportScreen.CaveSource loaded(MapLevel map) {
        if (map == null) return null;
        var keys = map.loadedCaves();
        if (keys.isEmpty()) return null;
        var facing = Projection.facing();
        var source = new TurnedSource(map.world(), facing);
        boolean fog = map.fogOfWar();
        return (cancelled, progress) -> {
            var looks = BlockLooks.get();
            if (looks == null) throw new IOException("Block textures are not ready");
            var slices = new HashMap<String, byte[]>();
            int done = 0;
            for (var key : keys) {
                if (cancelled.getAsBoolean()) throw new CancellationException();
                var tile = TileBaker.bake(key, source, looks, null, fog);
                if (tile.isFull()) {
                    String path = "cave-" + facing.id() + "/" + key.layer() + "/" + key.tileU() + "_" + key.tileV() + ".omt";
                    slices.put(path, TileStore.caveBytes(tile.mips()[0]));
                }
                progress.accept(++done, keys.size());
            }
            return slices;
        };
    }
}
