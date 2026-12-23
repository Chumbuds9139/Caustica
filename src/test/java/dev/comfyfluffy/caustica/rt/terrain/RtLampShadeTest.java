package dev.comfyfluffy.caustica.rt.terrain;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.comfyfluffy.caustica.rt.RtCoplanarQuads.Quad;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** A lamp on the floor of a unit box, shining up, with more and more of the box around it. */
class RtLampShadeTest {
    private static final float[] ALL = {0, 1, 0, 1};
    private final Quad lamp = quad(0, 0, 0, 1, 0, 0, 0, 0, -1);

    @Test
    void nothingInTheWay() {
        Quad back = quad(0, 0, -1, 1, 0, 0, 0, 0, 1);
        assertEquals(1.0f, RtLampShade.share(lamp, ALL, List.of(lamp, back)), 0.0f, "the other side of the same part");
    }

    /** Between opposite faces of a cube goes a share of 0.1998. */
    @Test
    void wallsKeepLightIn() {
        List<Quad> walls = new ArrayList<>(List.of(
                quad(0, 0, 0, 0, 0, -1, 0, 1, 0), quad(1, 0, 0, 0, 0, -1, 0, 1, 0),
                quad(0, 0, 0, 1, 0, 0, 0, 1, 0), quad(0, 0, -1, 1, 0, 0, 0, 1, 0)));
        assertEquals(0.2f, RtLampShade.share(lamp, ALL, walls), 0.03f);
        // From the middle of the floor the opening is seen under a slightly wider angle.
        assertEquals(0.24f, RtLampShade.share(lamp, new float[]{0.4f, 0.6f, 0.4f, 0.6f}, walls), 0.03f);

        walls.add(quad(0, 1, 0, 1, 0, 0, 0, 0, -1));
        assertEquals(RtLampShade.LEAST, RtLampShade.share(lamp, ALL, walls), 0.0f, "with a lid on");
    }

    @Test
    void whatIsBehindOrBesideDoesNotCount() {
        assertEquals(1.0f, RtLampShade.share(lamp, ALL, List.of(quad(0, -0.5f, 0, 1, 0, 0, 0, 0, -1),
                quad(5, -1, 0, 0, 0, -1, 0, 1, 0))), 0.0f);
    }

    /** A corner and the edges 0-1 and 0-3. */
    private static Quad quad(float x, float y, float z, float ax, float ay, float az, float bx, float by, float bz) {
        Quad q = new Quad();
        for (int k = 0; k < 4; k++) {
            int a = k == 1 || k == 2 ? 1 : 0, b = k >= 2 ? 1 : 0;
            q.x[k] = x + a * ax + b * bx;
            q.y[k] = y + a * ay + b * by;
            q.z[k] = z + a * az + b * bz;
        }
        q.nx = ay * bz - az * by;
        q.ny = az * bx - ax * bz;
        q.nz = ax * by - ay * bx;
        return q;
    }
}
