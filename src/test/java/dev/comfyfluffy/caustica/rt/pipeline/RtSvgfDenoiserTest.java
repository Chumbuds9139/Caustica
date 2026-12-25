package dev.comfyfluffy.caustica.rt.pipeline;

import org.joml.Matrix4f;
import org.joml.Vector3d;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RtSvgfDenoiserTest {
    /** The camera of a frame: world relative to it, to clip space, with the bob of a walk in it as in the game. */
    private static Matrix4f camera(double yaw, double pitch, double fov, double bob) {
        return new Matrix4f().perspective((float) Math.toRadians(fov), 16.0f / 9.0f, 512.0f, 0.05f, true)
                .translate((float) bob, (float) -Math.abs(bob), 0.0f).rotateZ((float) bob).rotateX((float) (bob * 0.5))
                .rotateX((float) Math.toRadians(pitch)).rotateY((float) Math.toRadians(yaw + 180.0));
    }

    private static void check(Matrix4f now, Matrix4f before, Vector3d moved) {
        Vector4f factors = RtSvgfDenoiser.previousDepth(now, before, moved.x, moved.y, moved.z, new Vector4f());
        Matrix4f back = new Matrix4f(now).invert();
        for (float x = -0.95f; x < 1.0f; x += 0.38f) {
            for (float y = -0.95f; y < 1.0f; y += 0.38f) {
                for (float clipZ : new float[] {0.02f, 0.005f, 0.0008f}) {
                    Vector4f point = new Vector4f(x, y, clipZ, 1.0f).mul(back);
                    point.div(point.w);
                    float depth = new Vector4f(point).mul(now).w;
                    float expected = new Vector4f(point.x + (float) moved.x, point.y + (float) moved.y,
                            point.z + (float) moved.z, 1.0f).mul(before).w;
                    float predicted = depth * (factors.x * x + factors.y * y + factors.z) + factors.w;
                    assertEquals(expected, predicted, 0.002f * Math.max(1.0f, depth), "at " + x + ", " + y);
                }
            }
        }
    }

    @Test
    void standingStillKeepsTheDepth() {
        Vector4f factors = RtSvgfDenoiser.previousDepth(camera(30.0, 10.0, 70.0, 0.0), camera(30.0, 10.0, 70.0, 0.0),
                0.0, 0.0, 0.0, new Vector4f());
        assertEquals(0.0f, factors.x, 1.0e-5f);
        assertEquals(0.0f, factors.y, 1.0e-5f);
        assertEquals(1.0f, factors.z, 1.0e-5f);
        assertEquals(0.0f, factors.w, 1.0e-5f);
    }

    /** What was a block farther ahead is a block closer now, not the other way round. */
    @Test
    void walkingForwardWasFartherAway() {
        Vector4f factors = RtSvgfDenoiser.previousDepth(camera(0.0, 0.0, 70.0, 0.0), camera(0.0, 0.0, 70.0, 0.0),
                0.0, 0.0, 1.0, new Vector4f()); // yaw 0 looks along +z
        assertEquals(1.0f, factors.z, 1.0e-5f);
        assertEquals(1.0f, factors.w, 1.0e-5f);
    }

    @Test
    void turningWalkingAndZoomingAreAllPredicted() {
        check(camera(36.0, 12.0, 70.0, 0.0), camera(30.0, 10.0, 70.0, 0.0), new Vector3d());
        check(camera(90.0, -40.0, 70.0, 0.0), camera(80.0, -30.0, 70.0, 0.0), new Vector3d(0.3, -0.1, 0.2));
        check(camera(5.0, 0.0, 70.0, 0.04), camera(0.0, 0.0, 77.0, -0.03), new Vector3d(0.0, 0.05, 0.28));
    }

    @Test
    void aBrokenCameraChangesNothing() {
        assertEquals(new Vector4f(0.0f, 0.0f, 1.0f, 0.0f), RtSvgfDenoiser.previousDepth(new Matrix4f().zero(),
                new Matrix4f(), 0.0, 0.0, 0.0, new Vector4f()));
    }
}
