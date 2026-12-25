package dev.comfyfluffy.caustica.rt.pipeline;

import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RtDofPipelineTest {
    /** The formula of {@code dof.comp}. */
    private static float radius(float focalLength, float fNumber, float focus, float distance) {
        return RtDofPipeline.lens(focalLength, fNumber, 1080) * Math.abs(1f - focus / distance) / (focus - focalLength);
    }

    @Test
    void theBlurIsThatOfARealLens() {
        assertEquals(0f, radius(0.05f, 2.8f, 16f, 16f), 1.0e-6f);
        // A 50 mm lens at f/2.8, focused on 16 m: far lights are discs of 0.056 mm on 24 mm of film.
        assertEquals(1.26f, radius(0.05f, 2.8f, 16f, 1.0e9f), 0.01f);
        assertEquals(7f, radius(0.05f, 2.8f, 16f, 2f) / radius(0.05f, 2.8f, 16f, 1.0e9f), 0.01f);
    }

    @Test
    void aSmallerNumberAndALongerLensBlurMore() {
        assertTrue(radius(0.05f, 1.4f, 8f, 100f) > radius(0.05f, 2.8f, 8f, 100f));
        assertTrue(radius(0.2f, 2.8f, 8f, 100f) > radius(0.05f, 2.8f, 8f, 100f));
    }

    @Test
    void distancesComeOutOfTheDepthBuffer() {
        Matrix4f projection = new Matrix4f().setPerspective(1.2f, 16f / 9f, 1000f, 0.05f, true); // reversed depth
        for (float distance : new float[]{0.3f, 5f, 80f, 600f}) {
            float depth = (projection.m22() * -distance + projection.m32()) / distance;
            assertEquals(distance, projection.m32() / (depth + projection.m22()), distance * 2.0e-2f);
        }
    }

    @Test
    void focusFollowsAndForgets() {
        assertEquals(1f, RtDofPipeline.focusStep(Double.MAX_VALUE));
        assertEquals(0f, RtDofPipeline.focusStep(0.0));
        float tenFrames = 1f;
        for (int i = 0; i < 10; i++) {
            tenFrames *= 1f - RtDofPipeline.focusStep(0.012);
        }
        assertEquals(1f - RtDofPipeline.focusStep(0.12), tenFrames, 1.0e-5f, "does not depend on the frame rate");
    }
}
