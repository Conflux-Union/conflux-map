package cn.net.rms.confluxmap.mc.render;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import cn.net.rms.confluxmap.core.tile.TileUpdate;

/**
 * {@link TileTextureManager#coversFullTile} gates the transparent pre-fill of a fresh texture:
 * a NativeImage is undefined until written, so anything short of the whole tile still needs it.
 */
class TileTextureManagerCoverageTest {

    @Test
    void aRectSpanningTheWholeTileCoversIt() {
        assertTrue(
            TileTextureManager.coversFullTile(List.of(new TileUpdate.Rect(0, 0, 256, 256)))
        );
    }

    @Test
    void aRectShortOfTheWholeTileDoesNotCoverIt() {
        assertFalse(
            TileTextureManager.coversFullTile(List.of(new TileUpdate.Rect(0, 0, 256, 255)))
        );
        assertFalse(
            TileTextureManager.coversFullTile(List.of(new TileUpdate.Rect(0, 0, 255, 256)))
        );
        assertFalse(
            TileTextureManager.coversFullTile(List.of(new TileUpdate.Rect(1, 0, 256, 256)))
        );
        assertFalse(TileTextureManager.coversFullTile(List.of()));
    }
}
