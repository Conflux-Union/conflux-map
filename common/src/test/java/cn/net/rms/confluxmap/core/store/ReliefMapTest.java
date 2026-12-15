package cn.net.rms.confluxmap.core.store;

import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.tile.ReliefMap;
import cn.net.rms.confluxmap.core.tile.ReliefGeometry;
import cn.net.rms.confluxmap.core.tile.ReliefGeometry.*;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ReliefMapTest {
    @Test void solidBlockToTheSouthwestCastsTheDefaultDioramaSunShadow() {
        var tileColumns = new ArrayList<>(Collections.nCopies(256, new Column(0, List.of())));
        var white = new Texture(new int[]{0xffaaaaaa}, 1);
        var top = new Face(new Vertex(0,1,0,0,0), new Vertex(1,1,0,1,0), new Vertex(0,1,1,0,1), white, false, false);
        tileColumns.set(4*16+4, new Column(0, List.of(new Block(0, -1, List.of(top)))));
        var camera = new ReliefMap.Camera(4.5, 4.5, 1, 0.125, 32, 32);
        var store = new ColumnStore();
        var lit = ReliefMap.render(camera, store, 0, 8, Map.of(0L, new Tile(List.copyOf(tileColumns))));
        tileColumns.set(5*16+3, new Column(5, List.of(), 0, new long[]{0b111111}));
        var detailed = new java.util.LinkedHashMap<Long, Tile>();
        detailed.put(0L, new Tile(List.copyOf(tileColumns)));
        var shadow = ReliefMap.render(camera, store, 0, 8, detailed);
        // Both tiles occupy the same cell in a modulo-16 lookup, but only the local one casts here.
        detailed.put(ReliefGeometry.key(16, -16), new Tile(Collections.nCopies(256, new Column(0, List.of()))));
        assertArrayEquals(shadow.colors, ReliefMap.render(camera, store, 0, 8, detailed).colors);
        int center = 16 * 32 + 16;
        assertEquals(lit.pick(16,16), shadow.pick(16,16));
        assertTrue((lit.colors[center] >> 16 & 255) - (shadow.colors[center] >> 16 & 255) > 35);
    }

    @Test void cutoutAndOpenSpaceShowTheSurfaceBehindTheFacade() {
        var stone = new Texture(new int[]{0xffeeeeee}, 1);
        var brick = new Texture(new int[]{0xffee3311, 0, 0xffee3311, 0}, 2);
        var top = new Face(new Vertex(0,1,0,0,0), new Vertex(1,1,0,1,0), new Vertex(0,1,1,0,1), stone, false, false);
        var wall = new Face(new Vertex(0,1,1,0,0), new Vertex(1,1,1,1,0), new Vertex(0,0,1,0,1), brick, false, true);
        var column = new ArrayList<>(Collections.nCopies(256, new Column(0,List.of())));
        for (int z = 0; z <= 8; z++)
            column.set(z * 16, new Column(0, List.of(new Block(0, -1, List.of(top)))));
        column.set(6 * 16, new Column(4, List.of(new Block(0, -1, List.of(top)), new Block(4, -1, List.of(wall)))));
        var camera = new ReliefMap.Camera(0.5, 5, 2, 1 / 32.0, 64, 256);
        var frame = ReliefMap.render(camera, new ColumnStore(), 0, 5, Map.of(ReliefGeometry.key(0,0), new Tile(column)));
        double side = camera.screenY(7,4.5);
        assertEquals(new ReliefMap.Point(0,6,4), frame.pick(camera.screenX(0.25), side));
        var through = frame.pick(camera.screenX(0.75), side);
        assertEquals(0, through.faceY());
        assertTrue(through.z() < 6);
        var underneath = frame.pick(camera.screenX(0.25), camera.screenY(7,3));
        assertEquals(0, underneath.faceY());
        assertTrue(underneath.z() < 6);
    }

    private static ChunkSnapshot chunk(int z, int elevation, int color) {
        int size = ChunkSnapshot.COLUMNS;
        short[] heights = new short[size];
        Arrays.fill(heights, (short) elevation);
        int[] base = new int[size];
        Arrays.fill(base, color);
        int[] tint = new int[size];
        Arrays.fill(tint, 0xFFFFFFFF);
        byte[] kind = new byte[size];
        Arrays.fill(kind, (byte) SurfaceKind.LAND.ordinal());
        return new ChunkSnapshot(-1, z, 1, heights, new String[size], new byte[size],
            base, tint, new int[size], kind, new byte[size]);
    }

    @Test void cachedCliffAcrossNegativeRegionBoundaryCanBePickedOnBothFaces() {
        var store = new ColumnStore();
        var camera = new ReliefMap.Camera(-8, 0, 61, 0.25, 96, 96);
        store.put(chunk(-1, 66, 0xFF559933), SampleSource.REAL_CACHED);
        store.put(chunk(0, 60, 0xFF5588AA), SampleSource.REAL_CACHED);
        var frame = ReliefMap.render(camera, store, -64, 320);
        double x = camera.screenX(-7.5);
        assertEquals(new ReliefMap.Point(-8, -1), frame.pick(x, camera.screenY(-0.5, 67)));
        assertEquals(new ReliefMap.Point(-8, -1), frame.pick(x, camera.screenY(0, 64)));
        assertEquals(new ReliefMap.Point(-8, 3), frame.pick(x, camera.screenY(3.5, 61)));
        assertNull(frame.pick(camera.screenX(1), 48));
        store.put(chunk(0, 71, 0xFF995522), SampleSource.REAL_LIVE);
        var updated = ReliefMap.render(camera, store, -64, 320);
        assertTrue(updated.pick(x, camera.screenY(-0.5, 67)).z() >= 0);
    }

    @Test void roundedExplorationEdgesPreserveKnownInteriorAndKeepUnknownPixelsUnpickable() {
        var store = new ColumnStore();
        store.put(chunk(-1, 60, 0xff559933), SampleSource.REAL_CACHED);
        var camera = new ReliefMap.Camera(-8, -8, 61, 0.25, 128, 128);
        var square = ReliefMap.render(camera, store, -64, 319);
        var rounded = ReliefMap.render(camera, store, -64, 319, Map.of(), new ReliefMap.Style(true, true, true));
        assertEquals(square.colors[64 * 128 + 64], rounded.colors[64 * 128 + 64]);
        assertEquals(square.pick(64, 64), rounded.pick(64, 64));
        assertFalse(Arrays.equals(square.colors, rounded.colors));
        for (int y = 0; y < 128; y++) for (int x = 0; x < 128; x++) {
            if ((rounded.colors[y * 128 + x] >>> 24) == 0) assertNull(rounded.pick(x, y));
        }
    }

    @Test void unknownEdgeAndPredictionProduceNoWallOrHit() {
        var store = new ColumnStore();
        var camera = new ReliefMap.Camera(-8, 0, 61, 0.25, 96, 96);
        store.put(chunk(-1, 66, 0xFF559933), SampleSource.REAL_LIVE);
        store.put(chunk(0, 60, 0xFF5588AA), SampleSource.PREDICTED);
        var frame = ReliefMap.render(camera, store, -64, 320);
        assertNull(frame.pick(48, camera.screenY(0, 64)));
        assertNull(frame.pick(48, camera.screenY(2, 61)));
        assertNull(frame.pick(-1, 0));
    }
}
