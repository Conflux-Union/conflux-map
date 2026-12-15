package cn.net.rms.confluxmap.core.tile;

import java.util.HashSet;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ReliefCoverageTest {
    @Test void viewportBoundsIncludeEveryCornerThroughTheWorldHeightRange() {
        for (int[] size : new int[][]{{352, 480}, {854, 480}, {1720, 720}}) {
            for (double scale : new double[]{0.25, 1.0, 4.0}) {
                var camera = new ReliefMap.Camera(-1024.25, 319.75, 37, scale, size[0], size[1]);
                var bounds = ReliefCoverage.forView(camera, -64, 319, true, 4);
                for (int x : new int[]{0, size[0] - 1}) {
                    for (int y : new int[]{0, size[1] - 1}) {
                        for (int height : new int[]{-64, 37, 320}) {
                            int chunkX = (int) Math.floor(camera.worldX(x + 0.5)) >> 4;
                            int chunkZ = (int) Math.floor(camera.worldZ(y + 0.5, height)) >> 4;
                            assertTrue(bounds.contains(ReliefGeometry.key(chunkX, chunkZ)));
                        }
                    }
                }
            }
        }
    }

    @Test void manualCaptureVisitsEachChunkOnceStartingAtTheCurrentCenter() {
        var camera = new ReliefMap.Camera(-0.5, 31.75, 80, 1, 860, 512);
        for (int radius : new int[]{4, 12, 24}) {
            var bounds = ReliefCoverage.forView(camera, -64, 319, false, radius);
            assertEquals(new ReliefCoverage(-1 - radius, -1 + radius, 1 - radius, 1 + radius, -1, 1), bounds);
            var scan = new ReliefCoverage.Scan(bounds);
            var visited = new HashSet<Long>();
            long first = scan.next();
            assertEquals(ReliefGeometry.key(-1, 1), first);
            visited.add(first);
            while (!scan.done()) {
                long next = scan.next();
                assertTrue(bounds.contains(next));
                assertTrue(visited.add(next));
            }
            assertEquals((2 * radius + 1) * (2 * radius + 1), visited.size());
        }
    }
}
