package dev.comfyfluffy.caustica.rt.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.joml.Matrix4f;
import org.joml.Vector4d;
import org.junit.jupiter.api.Test;

class RtFgCameraTest {
    private static final double WIDTH = 960;
    private static final double HEIGHT = 540;
    private static final float NEAR = 0.05f;
    private static final float FAR = 768f;

    private static Matrix4f projection(float fovDegrees) {
        // As Minecraft makes it: reversed depth, so near and far change places.
        return new Matrix4f().setPerspective((float) Math.toRadians(fovDegrees), (float) (WIDTH / HEIGHT), FAR, NEAR, true);
    }

    private static Matrix4f view(float yaw, float pitch) {
        return new Matrix4f().rotateX(pitch).rotateY(yaw);
    }

    /** One of the block's matrices applied the way NGX does: a row vector times rows. */
    private static double[] times(float[] values, int matrix, double... v) {
        double[] out = new double[4];
        for (int column = 0; column < 4; column++) {
            for (int row = 0; row < 4; row++) {
                out[column] += v[row] * values[matrix + row * 4 + column];
            }
        }
        return out;
    }

    /** Pixels from the first row down, as DLSS-G counts them, of a point in its clip space. */
    private static double[] pixel(double[] clip) {
        return new double[] {(clip[0] / clip[3] * 0.5 + 0.5) * WIDTH, (0.5 - clip[1] / clip[3] * 0.5) * HEIGHT};
    }

    /** The first row of the traced picture is the bottom of the view: a pixel of it and its depth, from Minecraft's clip space. */
    private static double[] traced(Matrix4f viewProjection, double x, double y, double z) {
        Vector4d clip = new Vector4d(x, y, z, 1.0).mul(viewProjection);
        return new double[] {(clip.x / clip.w * 0.5 + 0.5) * WIDTH, (clip.y / clip.w * 0.5 + 0.5) * HEIGHT, clip.z / clip.w};
    }

    @Test
    void takesAPixelToWhereItWasInTheLastFrame() {
        Matrix4f projection = projection(70f);
        Matrix4f rotation = view(0.4f, 0.2f);
        Matrix4f current = new Matrix4f(projection).mul(rotation);
        Matrix4f previous = new Matrix4f(projection(72f)).mul(view(0.37f, 0.23f));
        double movedX = 0.21, movedY = -0.05, movedZ = 0.33;
        RtFgCamera camera = new RtFgCamera();
        assertTrue(camera.update(projection, rotation, previous, movedX, movedY, movedZ, 100, 64, -20, 0.1f, -0.2f));
        // Points in front of the camera, near and far, relative to where it is now.
        double[][] points = {{1.5, -1.0, -4.0}, {-9.0, 3.0, -30.0}, {-60.0, 20.0, -200.0}, {0.2, 0.1, -0.9}};
        for (double[] p : points) {
            double[] now = traced(current, p[0], p[1], p[2]);
            double[] before = traced(previous, p[0] + movedX, p[1] + movedY, p[2] + movedZ);
            double[] clip = {now[0] / WIDTH * 2 - 1, 1 - now[1] / HEIGHT * 2, now[2], 1.0};
            double[] there = times(camera.values(), 32, clip);
            assertEquals(before[0], pixel(there)[0], 0.02);
            assertEquals(before[1], pixel(there)[1], 0.02);
            assertEquals(before[2], there[2] / there[3], 1.0e-5);
            double[] back = times(camera.values(), 48, there);
            assertEquals(now[0], pixel(back)[0], 0.02);
            assertEquals(now[1], pixel(back)[1], 0.02);
        }
    }

    @Test
    void viewAndClipMatchTheAxes() {
        Matrix4f projection = projection(80f);
        Matrix4f rotation = view(-1.1f, 0.5f);
        Matrix4f viewProjection = new Matrix4f(projection).mul(rotation);
        RtFgCamera camera = new RtFgCamera();
        assertTrue(camera.update(projection, rotation, viewProjection, 0, 0, 0, 7.5, 70.25, -3.5, 0f, 0f));
        float[] v = camera.values();
        double[] point = {3.0, -2.0, -8.0};
        double[] seen = traced(viewProjection, point[0], point[1], point[2]);
        // The same point along the axes the block names; z points at the viewer in this kind of view space.
        double up = point[0] * v[67] + point[1] * v[68] + point[2] * v[69];
        double right = point[0] * v[70] + point[1] * v[71] + point[2] * v[72];
        double forward = point[0] * v[73] + point[1] * v[74] + point[2] * v[75];
        double[] clip = times(v, 0, right, up, -forward, 1.0);
        assertEquals(seen[0], pixel(clip)[0], 0.01);
        assertEquals(seen[1], pixel(clip)[1], 0.01);
        assertEquals(seen[2], clip[2] / clip[3], 1.0e-6);
        double[] back = times(v, 16, clip);
        assertEquals(right, back[0] / back[3], 1.0e-3);
        assertEquals(up, back[1] / back[3], 1.0e-3);
        assertEquals(-forward, back[2] / back[3], 1.0e-3);
        assertEquals(7.5f, v[64]);
        assertEquals(70.25f, v[65]);
        assertEquals(-3.5f, v[66]);
        assertEquals(NEAR, v[76], 1.0e-4);
        assertEquals(FAR, v[77], 1.0);
        assertEquals(Math.toRadians(80), v[78], 1.0e-4);
        assertEquals(WIDTH / HEIGHT, v[79], 1.0e-4);
    }

    @Test
    void aStillCameraStaysWhereItIs() {
        Matrix4f projection = projection(70f);
        Matrix4f rotation = view(2.0f, -0.7f);
        RtFgCamera camera = new RtFgCamera();
        assertTrue(camera.update(projection, rotation, new Matrix4f(projection).mul(rotation), 0, 0, 0, 0, 0, 0, 0f, 0f));
        double[] there = times(camera.values(), 32, 0.3, -0.6, 0.001, 1.0);
        assertEquals(0.3, there[0] / there[3], 1.0e-5);
        assertEquals(-0.6, there[1] / there[3], 1.0e-5);
        assertEquals(0.001, there[2] / there[3], 1.0e-7);
    }

    @Test
    void anOddFrameIsHandedOverAsStandingStill() {
        RtFgCamera camera = new RtFgCamera();
        assertFalse(camera.update(new Matrix4f().zero(), new Matrix4f(), new Matrix4f(), 0, 0, 0, 0, 0, 0, 0f, 0f));
        for (float value : camera.values()) {
            assertTrue(Float.isFinite(value));
        }
        double[] there = times(camera.values(), 32, 0.3, -0.6, 0.5, 1.0);
        assertEquals(0.3, there[0] / there[3], 1.0e-6);
        assertEquals(-0.6, there[1] / there[3], 1.0e-6);
    }
}
