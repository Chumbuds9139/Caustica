package dev.comfyfluffy.caustica.rt.pipeline;

import org.joml.Matrix4d;
import org.joml.Matrix4fc;

/**
 * What DLSS Frame Generation has to know about the camera besides the pictures. NVIDIA's guide lists all of it as required
 * input: with it DLSS-G tells what moved by itself from what only moved because the camera did.
 *
 * <p>The numbers are kept in the order {@code ngxshim_evaluate_dlssg_v2} reads them: view to clip, clip to view, clip to the last
 * frame's clip and back (each matrix for row vectors, row by row), then the camera's position, up, right and forward
 * direction, near and far plane, vertical field of view in radians, width by height, and the jitter in pixels.
 *
 * <p>Minecraft's pictures are upside down until the last copy to the screen: their first row is the bottom of the view.
 * DLSS-G takes the first row for the top, so the y axis is turned around here, in clip space and in the camera's own.
 */
public final class RtFgCamera {
    /** Length of {@link #values}. */
    public static final int FLOATS = 82;
    private static final int VIEW_TO_CLIP = 0;
    private static final int CLIP_TO_VIEW = 16;
    private static final int CLIP_TO_PREVIOUS = 32;
    private static final int PREVIOUS_TO_CLIP = 48;
    private static final int POSITION = 64;
    private static final int UP = 67;
    private static final int RIGHT = 70;
    private static final int FORWARD = 73;
    private static final int NEAR = 76;
    private static final int FAR = 77;
    private static final int FOV = 78;
    private static final int ASPECT = 79;
    private static final int JITTER = 80;

    private final float[] values = new float[FLOATS];
    private final Matrix4d viewProjection = new Matrix4d();
    private final Matrix4d previous = new Matrix4d();
    private final Matrix4d work = new Matrix4d();

    /**
     * Describe the frame that was just drawn.
     *
     * @param projection             camera space to clip space, without jitter; reversed depth
     * @param viewRotation           world directions to camera space
     * @param previousViewProjection the last frame's {@code projection * viewRotation}
     * @param movedX                 how far the camera moved since the last frame
     * @param jitterX                the jitter the upscaler is told, in pixels of the traced picture
     * @return false when a matrix cannot be inverted. Then the picture is described as standing still, and DLSS-G has to
     *         forget what came before
     */
    public boolean update(Matrix4fc projection, Matrix4fc viewRotation, Matrix4fc previousViewProjection,
                          double movedX, double movedY, double movedZ, double x, double y, double z,
                          float jitterX, float jitterY) {
        // Doubles: a point far away is all but on the far plane, and floats would lose it on the way there and back.
        put(VIEW_TO_CLIP, flipped(work.set(projection)));
        put(CLIP_TO_VIEW, flipped(work.set(projection).invert()));
        // The same way the motion vectors take: out of this frame's view, along with the camera, into the last frame's view.
        viewProjection.set(projection).mul(work.set(viewRotation));
        previous.set(previousViewProjection).translate(movedX, movedY, movedZ);
        put(CLIP_TO_PREVIOUS, flipped(work.set(viewProjection).invert().mulLocal(previous)));
        put(PREVIOUS_TO_CLIP, flipped(work.set(previous).invert().mulLocal(viewProjection)));

        values[POSITION] = (float) x;
        values[POSITION + 1] = (float) y;
        values[POSITION + 2] = (float) z;
        // The rows of the rotation are the camera's axes in the world: right, up and backward.
        direction(RIGHT, viewRotation.m00(), viewRotation.m10(), viewRotation.m20());
        direction(UP, -viewRotation.m01(), -viewRotation.m11(), -viewRotation.m21());
        direction(FORWARD, -viewRotation.m02(), -viewRotation.m12(), -viewRotation.m22());
        values[NEAR] = projection.m32() / (1.0f + projection.m22());
        values[FAR] = projection.m32() / projection.m22();
        values[FOV] = (float) (2.0 * Math.atan(1.0 / Math.abs(projection.m11())));
        values[ASPECT] = Math.abs(projection.m11() / projection.m00());
        values[JITTER] = jitterX;
        values[JITTER + 1] = jitterY;
        for (float value : values) {
            if (!Float.isFinite(value)) {
                standStill();
                return false;
            }
        }
        return true;
    }

    /** The numbers, {@value #FLOATS} of them. Not to be changed. */
    public float[] values() {
        return values;
    }

    private void standStill() {
        java.util.Arrays.fill(values, 0.0f);
        for (int matrix = VIEW_TO_CLIP; matrix <= PREVIOUS_TO_CLIP; matrix += 16) {
            put(matrix, work.identity());
        }
        values[UP + 1] = -1.0f;
        values[RIGHT] = 1.0f;
        values[FORWARD + 2] = -1.0f;
        values[NEAR] = 0.05f;
        values[FAR] = 1000.0f;
        values[FOV] = 1.0f;
        values[ASPECT] = 1.0f;
    }

    /** The same transformation between spaces whose y axes point the other way. */
    private static Matrix4d flipped(Matrix4d m) {
        return m.scaleLocal(1.0, -1.0, 1.0).scale(1.0, -1.0, 1.0);
    }

    private void direction(int at, float x, float y, float z) {
        values[at] = x;
        values[at + 1] = y;
        values[at + 2] = z;
    }

    /** JOML's columns are the rows of the same matrix for row vectors, which is what NGX wants. */
    private void put(int at, Matrix4d m) {
        for (int column = 0; column < 4; column++) {
            for (int row = 0; row < 4; row++) {
                values[at + column * 4 + row] = (float) m.get(column, row);
            }
        }
    }
}
