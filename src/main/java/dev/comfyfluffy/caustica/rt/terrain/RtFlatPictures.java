package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.rt.RtCoplanarQuads;

import java.util.List;
import java.util.function.Predicate;

/**
 * Tells pictures on a flat part from glass. Vanilla blends redstone dust and tripwire in one pass with stained
 * glass and ice, so by their layer they are glass too. But each face of glass is a way into or out of a volume,
 * and that is what a ray takes it for: a line of redstone was a row of dark, shiny tiles with no dust to be seen.
 */
final class RtFlatPictures {
    /** Faces closer together than this are the two sides of one part. */
    private static final float THICKNESS = 1.0e-3f;

    private RtFlatPictures() {
    }

    /**
     * Whether all of the see-through faces of a block model are pictures on flat parts, and clear in places
     * ({@code hasClearTexel}).
     *
     * @param quads the whole model, with the faces that neighbours hide
     */
    static <T extends RtCoplanarQuads.Quad> boolean only(List<T> quads, int n, Predicate<? super T> hasClearTexel) {
        boolean any = false;
        for (int i = 0; i < n; i++) {
            T quad = quads.get(i);
            if (!quad.translucent) {
                continue;
            }
            if (hasInside(quads, n, quad) || !hasClearTexel.test(quad)) {
                return false;
            }
            any = true;
        }
        return any;
    }

    /** Whether light that goes in through this face goes on inside, to leave through one farther back. */
    private static boolean hasInside(List<? extends RtCoplanarQuads.Quad> quads, int n, RtCoplanarQuads.Quad quad) {
        boolean inside = false;
        for (int i = 0; i < n; i++) {
            RtCoplanarQuads.Quad other = quads.get(i);
            if (!other.translucent || other.nx * quad.nx + other.ny * quad.ny + other.nz * quad.nz > -0.9f) {
                continue;
            }
            float x = 0.0f, y = 0.0f, z = 0.0f; // from the middle of the other face to the middle of this one
            for (int k = 0; k < 4; k++) {
                x += (quad.x[k] - other.x[k]) / 4;
                y += (quad.y[k] - other.y[k]) / 4;
                z += (quad.z[k] - other.z[k]) / 4;
            }
            if (Math.abs(x) + Math.abs(y) + Math.abs(z) < THICKNESS) {
                return false; // its other side
            }
            inside |= x * quad.nx + y * quad.ny + z * quad.nz > THICKNESS;
        }
        return inside;
    }
}
