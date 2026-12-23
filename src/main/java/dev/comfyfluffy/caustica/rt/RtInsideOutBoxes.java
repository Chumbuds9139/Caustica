package dev.comfyfluffy.caustica.rt;

import java.util.List;

/**
 * Finds boxes that are turned inside out in a block model: every face looks inward and something stands in the
 * middle. Vanilla puts one round the head of a lit redstone torch, also on repeaters and comparators. A
 * rasterizer hides the backs of faces, so the near side of such a box is not drawn and its far side shows as a
 * red glow around the head. A ray meets a face from either side: the head was a plain red cube, and the box
 * shut in the light of the lamp inside it.
 */
public final class RtInsideOutBoxes {
    /** A box open on two sides still counts; two faces that look at each other are just a recess. */
    private static final int MIN_FACES = 4;
    private static final float SAME_POINT = 1.0e-4f;
    private static final float INSIDE = 1.0e-3f;

    private RtInsideOutBoxes() {
    }

    /**
     * Set {@link RtCoplanarQuads.Quad#insideOut} on the first {@code n} quads, true for those of such a box.
     *
     * @return whether there is one
     */
    public static boolean mark(List<? extends RtCoplanarQuads.Quad> quads, int n) {
        for (int i = 0; i < n; i++) {
            quads.get(i).insideOut = false;
        }
        if (n <= MIN_FACES || !anyFaceToFace(quads, n)) {
            return false;
        }
        boolean found = false;
        boolean[] done = new boolean[n];
        int[] part = new int[n];
        for (int first = 0; first < n; first++) {
            if (done[first] || !candidate(quads.get(first))) {
                continue;
            }
            // All faces that hang together with this one by common edges.
            int size = 1;
            part[0] = first;
            done[first] = true;
            for (int k = 0; k < size; k++) {
                for (int j = first + 1; j < n; j++) {
                    if (!done[j] && candidate(quads.get(j)) && shareEdge(quads.get(part[k]), quads.get(j))) {
                        done[j] = true;
                        part[size++] = j;
                    }
                }
            }
            if (size >= MIN_FACES && insideOut(quads, n, part, size)) {
                found = true;
                for (int k = 0; k < size; k++) {
                    quads.get(part[k]).insideOut = true;
                }
            }
        }
        return found;
    }

    private static boolean candidate(RtCoplanarQuads.Quad q) {
        return !q.translucent && !q.lightOnly;
    }

    /** The quick no for nearly every block: no two of its faces look at each other. */
    private static boolean anyFaceToFace(List<? extends RtCoplanarQuads.Quad> quads, int n) {
        for (int i = 0; i < n; i++) {
            RtCoplanarQuads.Quad a = quads.get(i);
            for (int j = i + 1; j < n; j++) {
                RtCoplanarQuads.Quad b = quads.get(j);
                if (a.nx * b.nx + a.ny * b.ny + a.nz * b.nz < -0.99f
                        && (b.x[0] - a.x[0]) * a.nx + (b.y[0] - a.y[0]) * a.ny + (b.z[0] - a.z[0]) * a.nz > INSIDE) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean shareEdge(RtCoplanarQuads.Quad a, RtCoplanarQuads.Quad b) {
        int common = 0;
        for (int k = 0; k < 4; k++) {
            for (int m = 0; m < 4; m++) {
                if (Math.abs(a.x[k] - b.x[m]) < SAME_POINT && Math.abs(a.y[k] - b.y[m]) < SAME_POINT
                        && Math.abs(a.z[k] - b.z[m]) < SAME_POINT) {
                    common++;
                    break;
                }
            }
        }
        return common >= 2;
    }

    /** Every face of the part looks at its middle, and a corner of some other quad lies inside it. */
    private static boolean insideOut(List<? extends RtCoplanarQuads.Quad> quads, int n, int[] part, int size) {
        float x0 = Float.MAX_VALUE, y0 = x0, z0 = x0, x1 = -x0, y1 = -x0, z1 = -x0;
        for (int i = 0; i < size; i++) {
            RtCoplanarQuads.Quad q = quads.get(part[i]);
            for (int k = 0; k < 4; k++) {
                x0 = Math.min(x0, q.x[k]);
                y0 = Math.min(y0, q.y[k]);
                z0 = Math.min(z0, q.z[k]);
                x1 = Math.max(x1, q.x[k]);
                y1 = Math.max(y1, q.y[k]);
                z1 = Math.max(z1, q.z[k]);
            }
        }
        float cx = (x0 + x1) / 2, cy = (y0 + y1) / 2, cz = (z0 + z1) / 2;
        for (int i = 0; i < size; i++) {
            RtCoplanarQuads.Quad q = quads.get(part[i]);
            if ((cx - q.x[0]) * q.nx + (cy - q.y[0]) * q.ny + (cz - q.z[0]) * q.nz <= INSIDE) {
                return false;
            }
        }
        for (int j = 0; j < n; j++) {
            boolean own = false;
            for (int i = 0; i < size && !own; i++) {
                own = part[i] == j;
            }
            RtCoplanarQuads.Quad q = quads.get(j);
            for (int k = 0; k < 4 && !own; k++) {
                if (q.x[k] > x0 + INSIDE && q.x[k] < x1 - INSIDE && q.y[k] > y0 + INSIDE && q.y[k] < y1 - INSIDE
                        && q.z[k] > z0 + INSIDE && q.z[k] < z1 - INSIDE) {
                    return true;
                }
            }
        }
        return false;
    }
}
