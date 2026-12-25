package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.rt.RtCoplanarQuads;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;

import java.util.List;

/**
 * How much of a lamp's light its own block lets out. The flames of a campfire stand between logs, sea pickles
 * glow deep in their cups, candles stand in each other's way: counted without that, such a block lit its
 * surroundings half as well as another one of its light level.
 */
final class RtLampShade {
    /** Points along each axis of the glowing rectangle, and directions from each. */
    private static final int POINTS = 3, DIRECTIONS = 24;
    private static final float GOLDEN_ANGLE = 2.3999632f;
    /** Rays start this far in front of the lamp, past a second face in the same place. */
    private static final float START = 1.0e-3f;
    /** A glow that hardly gets out at all is not made stronger without end. */
    static final float LEAST = 0.1f;

    private RtLampShade() {
    }

    /**
     * The share of the light of {@code lamp} that meets none of {@code solid}, at least {@link #LEAST}.
     *
     * @param glow  where on the lamp its light is: from and to along the edge 0-1, then along the edge 0-3
     * @param solid the faces of the block that stop light, from either side and except where their texture has
     *              holes
     */
    static float share(RtCoplanarQuads.Quad lamp, float[] glow, List<? extends RtCoplanarQuads.Quad> solid) {
        float ax = lamp.x[1] - lamp.x[0], ay = lamp.y[1] - lamp.y[0], az = lamp.z[1] - lamp.z[0];
        float bx = lamp.x[3] - lamp.x[0], by = lamp.y[3] - lamp.y[0], bz = lamp.z[3] - lamp.z[0];
        float length = (float) Math.sqrt(ax * ax + ay * ay + az * az);
        if (length == 0.0f) {
            return 1.0f;
        }
        // Two directions in the lamp's plane.
        float sx = ax / length, sy = ay / length, sz = az / length;
        float tx = lamp.ny * sz - lamp.nz * sy, ty = lamp.nz * sx - lamp.nx * sz, tz = lamp.nx * sy - lamp.ny * sx;
        int out = 0;
        for (int point = 0; point < POINTS * POINTS; point++) {
            float a = glow[0] + (glow[1] - glow[0]) * (point % POINTS + 0.5f) / POINTS;
            float b = glow[2] + (glow[3] - glow[2]) * (point / POINTS + 0.5f) / POINTS;
            float x = lamp.x[0] + a * ax + b * bx + START * lamp.nx;
            float y = lamp.y[0] + a * ay + b * by + START * lamp.ny;
            float z = lamp.z[0] + a * az + b * bz + START * lamp.nz;
            for (int k = 0; k < DIRECTIONS; k++) {
                // Spread over the hemisphere the way a glowing face sends its light: by the cosine.
                float inPlane = (float) Math.sqrt((k + 0.5f) / DIRECTIONS);
                float along = (float) Math.sqrt(1.0f - inPlane * inPlane);
                float angle = GOLDEN_ANGLE * k + point;
                float s = inPlane * (float) Math.cos(angle), t = inPlane * (float) Math.sin(angle);
                float dx = s * sx + t * tx + along * lamp.nx;
                float dy = s * sy + t * ty + along * lamp.ny;
                float dz = s * sz + t * tz + along * lamp.nz;
                boolean free = true;
                for (int i = 0; i < solid.size() && free; i++) {
                    free = !stops(solid.get(i), x, y, z, dx, dy, dz);
                }
                if (free) {
                    out++;
                }
            }
        }
        return Math.max(LEAST, out / (float) (POINTS * POINTS * DIRECTIONS));
    }

    private static boolean stops(RtCoplanarQuads.Quad q, float x, float y, float z, float dx, float dy, float dz) {
        float facing = dx * q.nx + dy * q.ny + dz * q.nz;
        if (Math.abs(facing) < 1.0e-6f) {
            return false;
        }
        float distance = ((q.x[0] - x) * q.nx + (q.y[0] - y) * q.ny + (q.z[0] - z) * q.nz) / facing;
        if (distance <= 0.0f) {
            return false;
        }
        // Where in the parallelogram of the edges 0-1 and 0-3 it arrives.
        float px = x + distance * dx - q.x[0], py = y + distance * dy - q.y[0], pz = z + distance * dz - q.z[0];
        float ax = q.x[1] - q.x[0], ay = q.y[1] - q.y[0], az = q.z[1] - q.z[0];
        float bx = q.x[3] - q.x[0], by = q.y[3] - q.y[0], bz = q.z[3] - q.z[0];
        float aa = ax * ax + ay * ay + az * az, bb = bx * bx + by * by + bz * bz, ab = ax * bx + ay * by + az * bz;
        float pa = px * ax + py * ay + pz * az, pb = px * bx + py * by + pz * bz;
        float det = aa * bb - ab * ab;
        if (det <= 0.0f) {
            return false;
        }
        float a = (pa * bb - pb * ab) / det, b = (pb * aa - pa * ab) / det;
        if (a < 0.0f || a > 1.0f || b < 0.0f || b > 1.0f) {
            return false;
        }
        return !q.cutout || !(q.texture instanceof TextureAtlasSprite sprite)
                || !RtTerrainOmm.isHole(sprite,
                        at(UVPair.unpackU(q.uv[0]), UVPair.unpackU(q.uv[1]), UVPair.unpackU(q.uv[3]), a, b),
                        at(UVPair.unpackV(q.uv[0]), UVPair.unpackV(q.uv[1]), UVPair.unpackV(q.uv[3]), a, b));
    }

    /** One texture coordinate at (a, b), from those of the corners 0, 1 and 3. */
    private static float at(float from, float to1, float to3, float a, float b) {
        return from + a * (to1 - from) + b * (to3 - from);
    }
}
