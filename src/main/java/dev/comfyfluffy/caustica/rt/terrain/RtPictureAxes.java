package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.rt.RtCoplanarQuads;
import net.minecraft.core.Direction;

/** Which way the picture on a quad lies: where its u grows ({@code right}) and where its v does ({@code down}). */
record RtPictureAxes(Direction right, Direction down) {
    /** The share of a direction that may go along the other two axes. */
    private static final float SLANT = 0.01f;

    /** Null for a picture that lies aslant and for one without an area. */
    static RtPictureAxes of(RtCoplanarQuads.Quad q) {
        float u0 = u(q.uv[0]), v0 = v(q.uv[0]);
        float du1 = u(q.uv[1]) - u0, dv1 = v(q.uv[1]) - v0;
        float du2 = u(q.uv[2]) - u0, dv2 = v(q.uv[2]) - v0;
        float area = du1 * dv2 - dv1 * du2;
        if (Math.abs(area) <= 1.0e-12f) {
            return null;
        }
        float s = Math.signum(area);
        float x1 = q.x[1] - q.x[0], y1 = q.y[1] - q.y[0], z1 = q.z[1] - q.z[0];
        float x2 = q.x[2] - q.x[0], y2 = q.y[2] - q.y[0], z2 = q.z[2] - q.z[0];
        Direction right = along((x1 * dv2 - x2 * dv1) * s, (y1 * dv2 - y2 * dv1) * s, (z1 * dv2 - z2 * dv1) * s);
        Direction down = along((x2 * du1 - x1 * du2) * s, (y2 * du1 - y1 * du2) * s, (z2 * du1 - z1 * du2) * s);
        return right != null && down != null ? new RtPictureAxes(right, down) : null;
    }

    /** UVPair.pack. */
    static long uv(float u, float v) {
        return (long) Float.floatToRawIntBits(u) << 32 | Float.floatToRawIntBits(v) & 0xFFFFFFFFL;
    }

    static float u(long uv) {
        return Float.intBitsToFloat((int) (uv >>> 32));
    }

    static float v(long uv) {
        return Float.intBitsToFloat((int) uv);
    }

    private static Direction along(float x, float y, float z) {
        float ax = Math.abs(x), ay = Math.abs(y), az = Math.abs(z);
        float slant = SLANT * (ax + ay + az);
        if (ay + az <= slant) {
            return x > 0.0f ? Direction.EAST : x < 0.0f ? Direction.WEST : null;
        }
        if (ax + az <= slant) {
            return y > 0.0f ? Direction.UP : Direction.DOWN;
        }
        if (ax + ay <= slant) {
            return z > 0.0f ? Direction.SOUTH : Direction.NORTH;
        }
        return null;
    }
}
