package dev.comfyfluffy.caustica.rt.entity;

import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

final class RtEntityCaptureTest {
    private static final float[] X = {0f, 1f, 1f, 0f};
    private static final float[] Y = {0f, 0f, 1f, 1f};
    private static final float[] Z = {0f, 0f, 0f, 0f};
    private static final float[] U = {0f, 1f, 1f, 0f};
    private static final float[] V = {0f, 0f, 1f, 1f};

    @Test
    void packsTrianglesIntoFixedAlphaBucketOrder() {
        RtEntityCapture capture = new RtEntityCapture();
        addQuad(capture, RtAccel.ENTITY_BUCKET_ANY_HIT, 22);
        addQuad(capture, RtAccel.ENTITY_BUCKET_OPAQUE, 11);
        addQuad(capture, RtAccel.ENTITY_BUCKET_ANY_HIT, 33);

        RtEntityCapture.PackedGeometry packed = capture.packGeometry();

        assertArrayEquals(new int[] {2, 4}, packed.bucketTris());
        assertArrayEquals(new int[] {
                4, 5, 6, 4, 6, 7,
                0, 1, 2, 0, 2, 3,
                8, 9, 10, 8, 10, 11
        }, packed.indices().toIntArray());
        assertMaterialIds(packed, 11, 11, 22, 22, 33, 33);
    }

    @Test
    void resetClearsBucketMetadata() {
        RtEntityCapture capture = new RtEntityCapture();
        addQuad(capture, RtAccel.ENTITY_BUCKET_OPAQUE, 11);

        capture.reset();

        assertArrayEquals(new int[] {0, 0}, capture.packGeometry().bucketTris());
    }

    /** A red dye on white wool is as red as red wool, not pink. */
    @Test
    void dyesAreConvertedToLinearLight() {
        RtEntityCapture capture = new RtEntityCapture();
        capture.addDirectQuad(X, Y, Z, U, V, 0f, 0f, 1f, 0xFFB02E26);
        assertTint(capture, 0, 0.434f, 0.027f, 0.019f);
    }

    /** The grey a charged creeper's glow is multiplied with says how strongly it glows. */
    @Test
    void whatGlowsKeepsItsStrength() {
        RtEntityCapture capture = new RtEntityCapture();
        capture.addDirectQuad(X, Y, Z, U, V, 0f, 0f, 1f, 0xFF808080, 0.5f);
        assertTint(capture, 0, 0.502f, 0.502f, 0.502f);
    }

    /** The beam of an end crystal is black at one end and white at the other. */
    @Test
    void gradientsBecomeStrips() {
        RtEntityCapture capture = new RtEntityCapture();
        int[] corners = {0xFF000000, 0xFFFFFFFF, 0xFFFFFFFF, 0xFF000000};
        for (int i = 0; i < 4; i++) {
            capture.addVertex(X[i], Y[i], Z[i], corners[i], U[i], V[i], 0, 0, 0f, 0f, 1f);
        }
        assertEquals(RtEntityCapture.GRADIENT_STRIPS * 4 * 3, capture.verts.size());
        for (int s = 0; s < RtEntityCapture.GRADIENT_STRIPS; s++) {
            float from = (float) s / RtEntityCapture.GRADIENT_STRIPS, to = (float) (s + 1) / RtEntityCapture.GRADIENT_STRIPS;
            float[] x = {from, to, to, from};
            for (int i = 0; i < 4; i++) {
                assertEquals(x[i], capture.verts.getFloat((s * 4 + i) * 3), 1.0e-5f);
                assertEquals(Y[i], capture.verts.getFloat((s * 4 + i) * 3 + 1), 1.0e-5f);
                assertEquals(x[i], capture.uvList.getFloat((s * 4 + i) * 2), 1.0e-5f);
            }
        }
    }

    /** Whichever way it runs. */
    @Test
    void gradientsAcrossBecomeStripsToo() {
        RtEntityCapture capture = new RtEntityCapture();
        int[] corners = {0xFF000000, 0xFF000000, 0xFFFFFFFF, 0xFFFFFFFF};
        for (int i = 0; i < 4; i++) {
            capture.addVertex(X[i], Y[i], Z[i], corners[i], U[i], V[i], 0, 0, 0f, 0f, 1f);
        }
        float to = 1.0f / RtEntityCapture.GRADIENT_STRIPS;
        float[] y = {0f, 0f, to, to};
        for (int i = 0; i < 4; i++) {
            assertEquals(X[i], capture.verts.getFloat(i * 3), 1.0e-5f);
            assertEquals(y[i], capture.verts.getFloat(i * 3 + 1), 1.0e-5f);
        }
    }

    /** A glint is a property of the surface it runs over: the prim carries its flag, its texture and its size. */
    @Test
    void glintGoesOnTheSurfaceItself() {
        RtEntityCapture capture = new RtEntityCapture();
        capture.currentPrimFlags = RtEntityCapture.PRIM_FLAG_OVERLAY_RED;
        addQuad(capture, RtAccel.ENTITY_BUCKET_ANY_HIT, 1);
        capture.currentGlint = 7 | RtEntityCapture.GLINT_ENTITY;
        addQuad(capture, RtAccel.ENTITY_BUCKET_ANY_HIT, 2);
        capture.currentGlint = 0;
        addQuad(capture, RtAccel.ENTITY_BUCKET_ANY_HIT, 3);
        int red = RtEntityCapture.PRIM_FLAG_OVERLAY_RED, both = red | RtEntityCapture.PRIM_FLAG_GLINT;
        assertLane(capture, 9, red, red, both, both, red, red);
        assertLane(capture, 11, 0, 0, 0x10007, 0x10007, 0, 0);

        // The glint of trimmed armour is submitted after the armour it is meant for.
        capture.addGlint(4, 6, 9 | RtEntityCapture.GLINT_ARMOUR);
        assertLane(capture, 9, red, red, both, both, both, both);
        assertLane(capture, 11, 0, 0, 0x10007, 0x10007, 0x20009, 0x20009);
    }

    private static void assertLane(RtEntityCapture capture, int lane, int... expected) {
        int[] actual = new int[capture.prim.size() / 12];
        for (int i = 0; i < actual.length; i++) {
            actual[i] = Float.floatToRawIntBits(capture.prim.getFloat(12 * i + lane));
        }
        assertArrayEquals(expected, actual);
    }

    /** The grey of block crumbs and smoke stays, and a hue is right without them getting darker. */
    @Test
    void particlesKeepTheirBrightness() {
        RtEntityCapture capture = new RtEntityCapture();
        RtParticleCapture particles = new RtParticleCapture(capture);
        addParticle(particles, 0xFF999999);
        addParticle(particles, 0xFF009900);
        addParticle(particles, 0xFF4D9900);
        assertTint(capture, 0, 0.6f, 0.6f, 0.6f);
        assertTint(capture, 2, 0.0f, 0.6f, 0.0f);
        assertTint(capture, 4, 0.6f * 0.216f, 0.6f, 0.0f);
        capture.addDirectQuad(X, Y, Z, U, V, 0f, 0f, 1f, 0xFF999999);
        assertTint(capture, 6, 0.319f, 0.319f, 0.319f);
    }

    private static void addParticle(RtParticleCapture particles, int color) {
        for (int i = 0; i < 4; i++) {
            particles.addVertex(X[i], Y[i], Z[i]).setUv(U[i], V[i]).setColor(color).setLight(0);
        }
        particles.flush();
    }

    private static void assertTint(RtEntityCapture capture, int triangle, float r, float g, float b) {
        for (int t = triangle; t < triangle + 2; t++) {
            assertEquals(r, capture.prim.getFloat(t * 12 + 4), 2.0e-3f, "red");
            assertEquals(g, capture.prim.getFloat(t * 12 + 5), 2.0e-3f, "green");
            assertEquals(b, capture.prim.getFloat(t * 12 + 6), 2.0e-3f, "blue");
        }
    }

    private static void addQuad(RtEntityCapture capture, int bucket, int materialId) {
        capture.currentAlphaBucket = bucket;
        capture.currentMaterialId = materialId;
        capture.addDirectQuad(X, Y, Z, U, V, 0f, 0f, 1f, -1);
    }

    private static void assertMaterialIds(RtEntityCapture.PackedGeometry packed, int... expected) {
        assertEquals(expected.length * 12, packed.primitives().size());
        for (int triangle = 0; triangle < expected.length; triangle++) {
            int actual = Float.floatToRawIntBits(packed.primitives().getFloat(triangle * 12 + 8));
            assertEquals(expected[triangle], actual, "material id for packed triangle " + triangle);
        }
    }
}
