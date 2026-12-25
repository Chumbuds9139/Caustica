package dev.comfyfluffy.caustica.rt;

import java.lang.ref.WeakReference;

/**
 * Tells whether a frame shows something else than the one before it: a teleport, a respawn, another dimension or world,
 * or another time of day after a sleep or a command. What the denoisers, upscalers and frame generation carry from frame
 * to frame then depicts the old place or light and has to be dropped. They all ask here, so none of them can miss a cut.
 */
final class RtSceneCut {
    /** Farther than anything carries a player between two frames, elytra and minecarts included. */
    static final double JUMP_BLOCKS = 32.0;
    /** Farther than the sun gets between two frames, even with a day sped up a hundredfold. */
    static final double JUMP_DEGREES = 5.0;

    private WeakReference<Object> world = new WeakReference<>(null);
    private double x;
    private double y;
    private double z;
    private double sun;
    private boolean now = true;

    /** Once per traced frame, before anything asks {@link #now}. A world that is gone counts as another one. */
    void frame(Object world, double x, double y, double z, double sunDegrees) {
        double dx = x - this.x;
        double dy = y - this.y;
        double dz = z - this.z;
        now = this.world.get() != world || !(dx * dx + dy * dy + dz * dz <= JUMP_BLOCKS * JUMP_BLOCKS)
                || Math.abs(Math.IEEEremainder(sunDegrees - sun, 360.0)) > JUMP_DEGREES;
        if (this.world.get() != world) {
            this.world = new WeakReference<>(world);
        }
        this.x = x;
        this.y = y;
        this.z = z;
        this.sun = sunDegrees;
    }

    /** Whether the frame being drawn follows a cut. */
    boolean now() {
        return now;
    }
}
