package cn.net.rms.confluxmap.core.tile;

import cn.net.rms.confluxmap.core.util.Argb;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ReliefDaylightTest {
    @Test void clearWaterShowsSandInTheShallowsAndConvergesToDeepBlue() {
        int sand = 0xffe0d298, blue = 0xff4276c8;
        int shallow = ReliefDaylight.water(sand, blue, 0.5);
        int deep = ReliefDaylight.water(sand, blue, 12);
        assertTrue(Argb.red(shallow) > Argb.red(deep) + 50);
        assertTrue(Argb.green(shallow) > Argb.green(deep));
        assertTrue(Argb.blue(deep) > Argb.red(deep));
        assertEquals(ReliefDaylight.water(0xffffffff, blue, Double.POSITIVE_INFINITY),
            ReliefDaylight.water(0xff000000, blue, Double.POSITIVE_INFINITY));
    }
}
