package dev.comfyfluffy.caustica.rt.terrain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.comfyfluffy.caustica.rt.RtCoplanarQuads;
import java.util.function.IntBinaryOperator;
import org.junit.jupiter.api.Test;

class RtRailShapeTest {
    private static final int METAL = 0xFF8A8A8A, SHADE = 0xFF6E6C6A, WOOD = 0xFF7B5A33, GOLD = 0xFFE8B030, RED = 0xFF901010;

    /** Laid out as vanilla's: rails in the columns 2, 3 and 12, 13, sleepers two texels wide between two gaps of two. */
    private static int straight(int x, int y) {
        if (x == 2 || x == 13) return METAL;
        if (x == 3 || x == 12) return SHADE;
        return (y + 3) % 4 < 2 && x >= 1 && x <= 14 ? WOOD : 0;
    }

    private static int powered(int x, int y) {
        return x == 4 || x == 11 ? GOLD : (x == 7 || x == 8) && y > 2 && y < 15 ? RED : straight(x, y);
    }

    /** Rails around the lower right corner. */
    private static int bend(int x, int y) {
        double r = Math.hypot(15.5 - x, 15.5 - y);
        return r >= 2 && r < 4 || r >= 12 && r < 14 ? METAL
                : r >= 1 && r < 15 && ((int) (Math.toDegrees(Math.atan2(15.5 - y, 15.5 - x)) / 15.0) & 1) == 0 ? WOOD : 0;
    }

    private static byte[] kinds(IntBinaryOperator picture) {
        int[] pixels = new int[256];
        for (int i = 0; i < 256; i++) {
            pixels[i] = picture.applyAsInt(i & 15, i >> 4);
        }
        return RtRailShape.kinds(pixels, 16, 16);
    }

    @Test
    void metalFromEndToEndIsRailAndTheRestIsNot() {
        for (IntBinaryOperator picture : new IntBinaryOperator[] {RtRailShapeTest::straight, RtRailShapeTest::powered}) {
            byte[] kinds = kinds(picture);
            for (int y = 0; y < 16; y++) {
                for (int x = 0; x < 16; x++) {
                    int expected = x == 2 || x == 3 || x == 12 || x == 13 ? RtRailShape.RAIL
                            : picture.applyAsInt(x, y) != 0 ? RtRailShape.SLEEPER : RtRailShape.NOTHING;
                    assertEquals(expected, kinds[y * 16 + x], "texel " + x + ", " + y);
                }
            }
        }
    }

    @Test
    void railsGoAroundABend() {
        byte[] kinds = kinds(RtRailShapeTest::bend);
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) {
                int pixel = bend(x, y);
                assertEquals(pixel == METAL ? RtRailShape.RAIL : pixel == WOOD ? RtRailShape.SLEEPER : RtRailShape.NOTHING,
                        kinds[y * 16 + x], "texel " + x + ", " + y);
            }
        }
    }

    /** The upper sides cover each texel once at its height, and there is a side down to the ground at each step. */
    @Test
    void theSkinIsClosedButForItsGround() {
        for (IntBinaryOperator picture : new IntBinaryOperator[] {RtRailShapeTest::straight, RtRailShapeTest::powered,
                RtRailShapeTest::bend}) {
            for (float slope : new float[] {0.0f, 1.0f}) {
                RtRailShape shape = RtRailShape.of(picture, 16, 16);
                assertNotNull(shape);
                assertTrue(shape.faces() < 200, shape.faces() + " faces");
                double[] sums = new double[2];
                RtCoplanarQuads.Quad q = quad(slope);
                assertTrue(shape.raise(q, 0.0f, 0.0f, 0.25f, 0.5f, () -> {
                    double area = area(q);
                    if (Math.abs(q.ny) > 0.1f) {
                        sums[0] += Math.abs(q.ny) * area * (q.y[0] - slope * q.x[0]);
                    } else {
                        sums[1] += area;
                    }
                    for (int k = 0; k < 4; k++) {
                        float u = RtPictureAxes.u(q.uv[k]) * 4.0f * 16.0f, v = RtPictureAxes.v(q.uv[k]) * 2.0f * 16.0f;
                        assertTrue(u > 0.0f && u < 16.0f && v > 0.0f && v < 16.0f);
                        assertTrue(q.y[k] - slope * q.x[k] > -1.0e-5f && q.y[k] - slope * q.x[k] < 0.12501f);
                    }
                    // Every texel it shows is there.
                    float u = 0, v = 0;
                    for (int k = 0; k < 4; k++) {
                        u += RtPictureAxes.u(q.uv[k]) * 16.0f;
                        v += RtPictureAxes.v(q.uv[k]) * 8.0f;
                    }
                    assertTrue(picture.applyAsInt((int) u, (int) v) != 0, "a hole at " + u + ", " + v);
                }));
                byte[] kinds = kinds(picture);
                double volume = 0;
                for (byte kind : kinds) {
                    volume += kind == RtRailShape.RAIL ? 0.125 / 256 : kind == RtRailShape.SLEEPER ? 0.0625 / 256 : 0;
                }
                assertEquals(volume, sums[0], 1.0e-5);
                if (slope == 0.0f) {
                    assertEquals(sides(kinds), sums[1], 1.0e-4);
                }
                assertEquals(1.0f / 16.0f, q.y[0], 1.0e-6f, "the quad is left as it was");
            }
        }
    }

    private static double sides(byte[] kinds) {
        double area = 0;
        for (int i = 0; i < 256; i++) {
            for (int[] d : new int[][] {{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
                int x = (i & 15) + d[0], y = (i >> 4) + d[1];
                int next = (x | y) < 0 || x > 15 || y > 15 ? RtRailShape.NOTHING : kinds[y * 16 + x];
                area += kinds[i] > next ? kinds[i] / 256.0 : 0;
            }
        }
        return area;
    }

    /** From (0, 0, 0) to (1, slope, 1), a sixteenth above the ground, u along x and v along z, in the atlas's first part. */
    private static RtCoplanarQuads.Quad quad(float slope) {
        RtCoplanarQuads.Quad q = new RtCoplanarQuads.Quad();
        float[][] c = {{0, 0}, {0, 1}, {1, 1}, {1, 0}};
        for (int k = 0; k < 4; k++) {
            q.x[k] = c[k][0];
            q.y[k] = 0.0625f + slope * c[k][0];
            q.z[k] = c[k][1];
            q.uv[k] = RtPictureAxes.uv(c[k][0] * 0.25f, c[k][1] * 0.5f);
        }
        float length = (float) Math.sqrt(1.0f + slope * slope);
        q.nx = -slope / length;
        q.ny = 1.0f / length;
        return q;
    }

    private static double area(RtCoplanarQuads.Quad q) {
        double ax = q.x[1] - q.x[0], ay = q.y[1] - q.y[0], az = q.z[1] - q.z[0];
        double bx = q.x[3] - q.x[0], by = q.y[3] - q.y[0], bz = q.z[3] - q.z[0];
        return Math.sqrt(Math.pow(ay * bz - az * by, 2) + Math.pow(az * bx - ax * bz, 2) + Math.pow(ax * by - ay * bx, 2));
    }

    @Test
    void otherModelsAndPicturesStayAsTheyAre() {
        assertNull(RtRailShape.of((x, y) -> 0, 16, 16));
        // A picture so detailed that its little steps would be thousands of faces.
        assertNull(RtRailShape.of((x, y) -> (x + y) % 2 == 0 ? METAL : 0, 64, 64));
        RtRailShape shape = RtRailShape.of(RtRailShapeTest::straight, 16, 16);
        RtCoplanarQuads.Quad part = quad(0.0f);
        part.uv[2] = RtPictureAxes.uv(0.2f, 0.4f); // not the whole picture
        assertFalse(shape.raise(part, 0.0f, 0.0f, 0.25f, 0.5f, () -> {
            throw new AssertionError();
        }));
        RtCoplanarQuads.Quad upright = quad(0.0f);
        upright.ny = 0.0f;
        assertFalse(shape.raise(upright, 0.0f, 0.0f, 0.25f, 0.5f, () -> {
            throw new AssertionError();
        }));
    }
}
