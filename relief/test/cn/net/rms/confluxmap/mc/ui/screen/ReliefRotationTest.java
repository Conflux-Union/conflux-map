package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.core.tile.ReliefMap;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ReliefRotationTest {
    @Test void rotateBeforePitchAndUndoInReverseOrderForEveryStartingFacing() {
        var rotation = new ReliefRotation();
        for (int q = 0; q < 4; q++) {
            rotation.setEnabled(true);
            rotation.step(q, true);
            rotation.begin();
            rotation.drag(37,360);
            rotation.liveProjection(true);
            double angle = Math.toRadians(-90*q-37);
            double x = rotation.across(-14,21);
            double y = rotation.along(-14,21) * ReliefMap.Z_SCALE;
            assertEquals(-14*Math.cos(angle) - 21*Math.sin(angle), x, 1e-8);
            assertEquals((-14*Math.sin(angle) + 21*Math.cos(angle))*ReliefMap.Z_SCALE,y,1e-8);
            assertEquals(x,rotation.projectedX(x,y-30));
            assertEquals(y-30,rotation.projectedY(x,y-30));
            assertEquals(-14,rotation.worldX(x,y,ReliefMap.Z_SCALE),1e-8);
            assertEquals(21,rotation.worldZ(x,y,ReliefMap.Z_SCALE),1e-8);
            rotation.setEnabled(false);
            assertFalse(rotation.liveProjection());
        }
    }
}
