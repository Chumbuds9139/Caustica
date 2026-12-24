package dev.comfyfluffy.caustica.rt.entity;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

class RtViewmodelMotionTest {
    /**
     * The shader finds the place of a point in the previous frame as {@code hit + camDelta - motionPrev}, with the hit
     * before the eye and {@code camDelta} the way of the eye. For a hand held still that has to be the same place.
     */
    @Test
    void handHeldStillStaysPutBeforeTheMovingEye() {
        float[] hand = {0.4f, -0.3f, -0.7f, 0.5f, -0.2f, -0.8f};
        float[] motion = RtViewmodel.displacements(hand, hand.clone(), 2, 0.07f, -0.01f, 0.2f);
        assertArrayEquals(new float[] {0.07f, -0.01f, 0.2f, 0f, 0.07f, -0.01f, 0.2f, 0f}, motion, 1.0e-6f);
    }

    @Test
    void swingAddsToTheWayOfTheEye() {
        float[] motion = RtViewmodel.displacements(new float[] {0.5f, 0f, -1f}, new float[] {0.3f, 0f, -1f}, 1,
                0.1f, 0f, 0f);
        assertArrayEquals(new float[] {0.3f, 0f, 0f, 0f}, motion, 1.0e-6f);
    }
}
