package cn.net.rms.confluxmap.core.store;

import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.tile.ReliefMap;
import cn.net.rms.confluxmap.relief.render.TurningSurface;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TurningSurfaceTest {
    private static final ReliefMap.Camera CAMERA = new ReliefMap.Camera(8.5, 8.5, 1, .125, 100, 96);

    private static ChunkSnapshot chunk(int x, int z, int tower) {
        var heights = new short[256];
        var colors = new int[256];
        var tints = new int[256];
        var kinds = new byte[256];
        Arrays.fill(colors,0xff408030);
        Arrays.fill(kinds,(byte)SurfaceKind.LAND.ordinal());
        Arrays.fill(tints,-1);
        if (tower >= 0) {
            heights[tower] = 7;
            colors[tower] = 0xffff0000;
        }
        return new ChunkSnapshot(x,z,1,heights,new String[256],new byte[256],colors,tints,new int[256],kinds,new byte[256]);
    }

    @Test void aTowerStaysUprightAtIntermediateBearingsAndItsVisibleFaceIsPickable() {
        var store = new ColumnStore();
        store.put(chunk(0,0,8*16+8), SampleSource.REAL_LIVE);
        var frame = new TurningSurface();
        for (int degrees : new int[]{0, 13, 37, 45, 89, 90, 126, 180, 269, 288, 359}) {
            assertTrue(frame.update(CAMERA, -Math.toRadians(degrees), store, -64,319));
            for (int y = 12; y <= 48; y++) {
                assertEquals(new ReliefMap.Point(8,8,7), frame.pick(50,y), "bearing " + degrees + " row " + y);
                assertTrue((frame.pixels()[100*y+50] & 255) > 100);
            }
            assertEquals(0,frame.pick(64,34).faceY());
        }
    }

    @Test void turningChangesWhichColumnOccludesTheCentre() {
        var store = new ColumnStore();
        store.put(chunk(0,0,10*16+6),SampleSource.REAL_CACHED);
        var frame = new TurningSurface();
        frame.update(CAMERA, -Math.PI/4,store,-64,319);
        assertEquals(new ReliefMap.Point(6,10,7),frame.pick(50,48));
        frame.update(CAMERA, -5*Math.PI/4,store,-64,319);
        assertEquals(new ReliefMap.Point(8,8,0),frame.pick(50,48));
    }

    @Test void daylightIsWorldLockedAndInvalidatesAcrossRegionEdgesWithoutChangingPicks() {
        var store = new ColumnStore();
        store.put(chunk(0,0,-1),SampleSource.REAL_LIVE);
        var frame = new TurningSurface();
        var camera = new ReliefMap.Camera(.5,8.5,1,.125,100,96);
        int centre = 48*100+50;
        double initial = -Math.toRadians(37);
        frame.update(camera,initial,store,-64,319,true);
        int sun = frame.pixels()[centre];
        assertNotEquals(0,sun);
        assertFalse(frame.update(camera,initial,store,-64,319,true));
        // The sun is in the southwest. (-2, 9) casts a shadow across X=0 onto (0, 8).
        store.put(chunk(-1,0,9*16+14),SampleSource.REAL_LIVE);
        assertTrue(frame.update(camera,initial,store,-64,319,true));
        int shade = frame.pixels()[centre];
        assertTrue((shade >>> 8 & 255) < (sun >>> 8 & 255));
        for (int angle : new int[]{17,37,143,270}) {
            var turned = new TurningSurface();
            turned.update(camera,-Math.toRadians(angle),store,-64,319,true);
            assertEquals(new ReliefMap.Point(0,8,0),turned.pick(50,48));
            assertEquals(shade,turned.pixels()[centre]);
        }
        assertTrue(frame.update(camera,initial,store,-64,319,false));
        assertEquals(new ReliefMap.Point(0,8,0),frame.pick(50,48));
        int unlit = frame.pixels()[centre];
        assertNotEquals(shade,unlit);
        assertTrue(frame.update(camera,initial,store,-64,319,true));
        assertEquals(shade,frame.pixels()[centre]);
        store.put(chunk(-1,0,-1),SampleSource.REAL_LIVE);
        assertTrue(frame.update(camera,initial,store,-64,319,true));
        assertEquals(sun,frame.pixels()[centre]);
        store.clear();
        frame.update(camera,initial,store,-64,319,true);
        assertFalse(frame.pick(50,48).hasFaceY());
        assertEquals(0,frame.pixels()[centre]);
    }

    @Test void aCliffKeepsTheSameLightWhenItsTopLeavesTheScreen() {
        var store = new ColumnStore();
        store.put(chunk(0,0,8*16+8),SampleSource.REAL_LIVE);
        var frame = new TurningSurface();
        frame.update(CAMERA,0,store,-64,319,true);
        int wall = frame.pixels()[48*100+50];
        var cropped = new ReliefMap.Camera(8.5,8.5,1,.125,100,36);
        frame.update(cropped,0,store,-64,319,true);
        assertEquals(new ReliefMap.Point(8,8,7),frame.pick(50,18));
        assertEquals(wall,frame.pixels()[18*100+50]);
    }

    @Test void lightingDoesNotChangePicksAtDifferentZoomLevelsOrAfterPanning() {
        var store = new ColumnStore();
        for (int x=-1; x<=0; x++) for (int z=-1; z<=0; z++)
            store.put(chunk(x,z,8*16+8),SampleSource.REAL_LIVE);
        var frame = new TurningSurface();
        var plain = new TurningSurface();
        for (double scale : new double[]{.25,1,2,4,.5}) {
            for (int center : new int[]{0,256,-256,0}) {
                var camera = new ReliefMap.Camera(center,0,1,scale,161,97);
                frame.update(camera,-.64,store,-64,319,true);
                plain.update(camera,-.64,store,-64,319,false);
                for (int y=0; y<97; y+=5) for (int x=0; x<161; x+=5)
                    assertEquals(plain.pick(x,y),frame.pick(x,y));
            }
        }
    }

    @Test void cacheTracksEditsEvictionsAndReloadAtTheSameBearing() {
        var store = new ColumnStore();
        var frame = new TurningSurface();
        double turn = -.25;
        frame.update(CAMERA,turn,store,0,16);
        assertFalse(frame.pick(50,48).hasFaceY());
        store.put(chunk(0,0,-1),SampleSource.REAL_LIVE);
        assertTrue(frame.update(CAMERA,turn,store,0,16));
        assertEquals(0,frame.pick(50,48).faceY());
        assertFalse(frame.update(CAMERA,turn,store,0,16));
        store.put(chunk(0,0,8*16+8),SampleSource.REAL_LIVE);
        assertTrue(frame.update(CAMERA,turn,store,0,16));
        assertEquals(7,frame.pick(50,48).faceY());
        store.clear();
        assertTrue(frame.update(CAMERA,turn,store,0,16));
        assertFalse(frame.pick(50,48).hasFaceY());
        assertEquals(0,frame.pixels()[48*100+50]);
    }

    @Test void zoomResizeAndPanRefreshBothTheVisibleFrameAndThePickBuffer() {
        var frame = new TurningSurface();
        var store = new ColumnStore();
        store.put(chunk(0,0,-1),SampleSource.REAL_LIVE);
        for (double scale : new double[]{.125,1,2,4}) {
            var full = new ReliefMap.Camera(8,8,1,scale,1280,720);
            assertTrue(frame.update(full,-.73,store,-64,319));
            assertEquals(0,frame.pick(640,360).faceY());
            assertEquals(720.0/1280,frame.fractionY(),1e-6);
            assertFalse(frame.update(full,-.73,store,-64,319));
            var moved = new ReliefMap.Camera(-512,-256,1,scale,360,720);
            assertTrue(frame.update(moved,-.73,store,-64,319));
            assertEquals(new ReliefMap.Point(-512,-256),frame.pick(180,360));
        }
    }

    @Test void flatGroundAcrossNegativeRegionSeamsHasNoHolesAndMatchesTheVoidPlane() {
        var store = new ColumnStore();
        for (int x = -1; x <= 0; x++) for (int z = -1; z <= 0; z++)
            store.put(chunk(x,z,-1), SampleSource.REAL_CACHED);
        var camera = new ReliefMap.Camera(-.25, .75, 1,.16,81,65);
        var frame = new TurningSurface();
        var empty = new TurningSurface();
        for (int angle : new int[]{0,37,90,129,180,230,270,330}) {
            frame.update(camera,Math.toRadians(angle),store,-64,320);
            empty.update(camera,Math.toRadians(angle),new ColumnStore(),-64,320);
            for (int y=0; y<65; y++) for (int x=0; x<81; x++) {
                var p = frame.pick(x+.5,y+.5);
                var q = empty.pick(x+.5,y+.5);
                assertEquals(0,p.faceY());
                assertFalse(q.hasFaceY());
                assertTrue(Math.abs(p.x()-q.x()) <= 1 && Math.abs(p.z()-q.z()) <= 1);
            }
        }
    }
}
