package dev.comfyfluffy.caustica.rt;

import org.joml.Vector3fc;

import java.lang.ref.WeakReference;

/**
 * Tells whether a frame shows something else than the one before it: a teleport, a respawn, another dimension or world,
 * the view from the other side (F5), or another time of day after a sleep or a command. What the denoisers, upscalers and frame generation carry from frame
 * to frame then depicts the old place or light and has to be dropped. They all ask here, so none of them can miss a cut.
 */
final class RtSceneCut {
    /** Farther than anything carries a player between two frames, elytra and minecarts included. */
    static final double JUMP_BLOCKS = 32.0;
    /** Farther than the sun gets between two frames, even with a day sped up a hundredfold. */
    static final double JUMP_DEGREES = 5.0;

    /** Cosine of a turn after which no part of the picture was in the one before, however wide the view: 120 degrees. */
    static final double TURN_COSINE = -0.5;

    private WeakReference<Object> world = new WeakReference<>(null);
    private double x;
    private double y;
    private double z;
    private float viewX;
    private float viewY;
    private float viewZ;
    private double sun;
    private boolean now = true;

    /**
     * Once per traced frame, before anything asks {@link #now}. A world that is gone counts as another one; {@code view}
     * is the direction the camera looks in, of length one.
     */
    void frame(Object world, double x, double y, double z, Vector3fc view, double sunDegrees) {
        double dx = x - this.x;
        double dy = y - this.y;
        double dz = z - this.z;
        now = this.world.get() != world || !(dx * dx + dy * dy + dz * dz <= JUMP_BLOCKS * JUMP_BLOCKS)
                || view.dot(viewX, viewY, viewZ) < TURN_COSINE
                || Math.abs(Math.IEEEremainder(sunDegrees - sun, 360.0)) > JUMP_DEGREES;
        if (this.world.get() != world) {
            this.world = new WeakReference<>(world);
        }
        this.x = x;
        this.y = y;
        this.z = z;
        viewX = view.x();
        viewY = view.y();
        viewZ = view.z();
        this.sun = sunDegrees;
    }

    /** Whether the frame being drawn follows a cut. */
    boolean now() {
        return now;
    }
}
