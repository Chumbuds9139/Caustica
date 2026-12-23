package dev.comfyfluffy.caustica.rt.entity;

import dev.comfyfluffy.caustica.rt.RtCoplanarQuads;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Baked block models in the entity path: held, dropped, falling and pushed blocks. */
final class RtEntityCaptureCoplanarTest {
    private static final int WHITE = 0xFFFFFFFF, GREEN = 0xFF55AA33;

    /** A grass block's side in a mob's hand: the tinted grass must be the layer in front, every time. */
    @Test
    void anOverlayLiesInFrontOfItsBase() {
        RtEntityCapture capture = new RtEntityCapture();
        add(capture, 5.0f, true, 1, WHITE, RtAccel.ENTITY_BUCKET_OPAQUE); // something captured before
        int model = capture.verts.size() / 3;
        add(capture, 8.0f, true, 2, WHITE, RtAccel.ENTITY_BUCKET_OPAQUE);
        add(capture, 8.0f, true, 3, GREEN, RtAccel.ENTITY_BUCKET_ANY_HIT);
        capture.resolveCoplanar(model, null);

        assertEquals(3, quads(capture));
        assertEquals(5.0f, z(capture, 0), 0.0f);
        assertEquals(8.0f, z(capture, 1), 0.0f);
        assertEquals(8.0f + RtCoplanarQuads.OFFSET, z(capture, 2), 1.0e-6f);
        assertEquals(RtAccel.ENTITY_BUCKET_ANY_HIT, capture.alphaBuckets.getInt(5));
    }

    /** A flower: its back face goes, and what was captured after it closes the gap. */
    @Test
    void oneQuadIsLeftOfTheTwoSidesOfAFlower() {
        RtEntityCapture capture = new RtEntityCapture();
        add(capture, 8.0f, false, 4, WHITE, RtAccel.ENTITY_BUCKET_ANY_HIT);
        add(capture, 8.0f, true, 4, WHITE, RtAccel.ENTITY_BUCKET_ANY_HIT);
        add(capture, 9.0f, true, 5, WHITE, RtAccel.ENTITY_BUCKET_OPAQUE);
        capture.resolveCoplanar(0, null);

        assertEquals(2, quads(capture));
        assertEquals(24, capture.verts.size());
        assertEquals(16, capture.uvList.size());
        assertEquals(48, capture.prim.size());
        assertEquals(4, capture.alphaBuckets.size());
        assertArrayEquals(new int[]{0, 1, 2, 0, 2, 3, 4, 5, 6, 4, 6, 7}, capture.idx.toIntArray());
        assertEquals(8.0f, z(capture, 0), 0.0f);
        assertEquals(9.0f, z(capture, 1), 0.0f);
        assertEquals(4, material(capture, 0));
        assertEquals(5, material(capture, 1));
        assertEquals(RtAccel.ENTITY_BUCKET_ANY_HIT, capture.alphaBuckets.getInt(1));
        assertEquals(RtAccel.ENTITY_BUCKET_OPAQUE, capture.alphaBuckets.getInt(2));
        capture.packGeometry(); // counts still add up
    }

    /** The glow around a redstone torch's head goes in every frame, and nothing goes where there is none. */
    @Test
    void theGlowAroundATorchIsLeftOutEveryTime() {
        Object torch = new Object(), lamp = new Object();
        for (int frame = 0; frame < 3; frame++) {
            RtEntityCapture capture = new RtEntityCapture();
            box(capture, 0.45f, 0.55f, 1.0f);
            capture.resolveCoplanar(0, lamp);
            assertEquals(6, quads(capture));
            int model = capture.verts.size() / 3;
            box(capture, 0.45f, 0.55f, 1.0f);
            box(capture, 0.40f, 0.60f, -1.0f);
            capture.resolveCoplanar(model, torch);
            assertEquals(6 + 6, quads(capture));
        }
        // The same name for something else: a repeater that has been switched on.
        RtEntityCapture capture = new RtEntityCapture();
        box(capture, 0.45f, 0.55f, 1.0f);
        box(capture, 0.40f, 0.60f, -1.0f);
        capture.resolveCoplanar(0, lamp);
        assertEquals(6, quads(capture));
    }

    /** The six faces of a cube; {@code facing} is 1 when they look outward and -1 when they look in. */
    private static void box(RtEntityCapture capture, float lo, float hi, float facing) {
        capture.currentMaterialId = 1;
        capture.currentAlphaBucket = RtAccel.ENTITY_BUCKET_OPAQUE;
        for (int axis = 0; axis < 3; axis++) {
            for (int side = 0; side < 2; side++) {
                float[][] corner = new float[3][4];
                for (int k = 0; k < 4; k++) {
                    corner[axis][k] = side == 0 ? lo : hi;
                    corner[(axis + 1) % 3][k] = k == 0 || k == 3 ? lo : hi;
                    corner[(axis + 2) % 3][k] = k < 2 ? lo : hi;
                }
                float[] normal = new float[3];
                normal[axis] = side == 0 ? -facing : facing;
                capture.addDirectQuad(corner[0], corner[1], corner[2], new float[]{0, 1, 1, 0}, new float[]{0, 0, 1, 1},
                        normal[0], normal[1], normal[2], WHITE);
            }
        }
    }

    private static void add(RtEntityCapture capture, float z, boolean south, int material, int color, int bucket) {
        float[] x = new float[4], y = new float[4], zs = {z, z, z, z}, u = new float[4], v = new float[4];
        for (int k = 0; k < 4; k++) {
            boolean right = k >= 2, bottom = k == 1 || k == 2;
            x[k] = right == south ? 1 : 0;
            y[k] = bottom ? 0 : 1;
            u[k] = right ? 1 : 0;
            v[k] = bottom ? 1 : 0;
        }
        capture.currentMaterialId = material;
        capture.currentAlphaBucket = bucket;
        capture.addDirectQuad(x, y, zs, u, v, 0f, 0f, 0f, color);
    }

    private static int quads(RtEntityCapture capture) {
        return capture.idx.size() / 6;
    }

    private static float z(RtEntityCapture capture, int quad) {
        return capture.verts.getFloat(12 * quad + 2);
    }

    private static int material(RtEntityCapture capture, int quad) {
        return Float.floatToRawIntBits(capture.prim.getFloat(24 * quad + 8));
    }
}
