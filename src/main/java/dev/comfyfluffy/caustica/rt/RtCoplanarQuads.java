package dev.comfyfluffy.caustica.rt;

import java.util.List;

/**
 * Sorts out the quads of one block model that share a place (the same 4 corners, any winding). A rasterizer
 * draws them in order and hides the backs; a ray meets all of them at the same distance.
 *
 * <p><b>Layers</b> that face the same way (a grass block's side and its tinted overlay) each get a plane of
 * their own: the first opaque, untinted one stays, the others move outward along the normal by
 * {@link #OFFSET} each, so an overlay lies in front and its holes show the base.
 *
 * <p><b>Two sides</b> of a flat part (every plant, ladder and rail): vanilla lists a face for each side, seen
 * from that side only. Rays saw both, and the pictures of a plant's two faces mirror each other, so each
 * flower showed its mirror image through its own holes: a lily of the valley had 73 % more leaf than its
 * texture. One quad now stands for both sides, like a paper cut-out. A layer on top of it keeps a copy per
 * side, with the same picture, or the base would hide it from behind. Faces that do not match (a sunflower's
 * front and back) are layered as above.
 */
public final class RtCoplanarQuads {
    /** Outward nudge, in blocks, that keeps two layers apart. */
    public static final float OFFSET = 2.0e-4f;
    private static final float SAME_POINT = 1.0e-4f;
    /** Texture coordinates this close are the same: a tenth of a texel in an atlas 4096 wide. */
    private static final float SAME_UV = 2.0e-5f;

    private RtCoplanarQuads() {
    }

    /** One quad: its corners in winding order, a unit normal, and what tells its look from another's. */
    public static class Quad {
        public final float[] x = new float[4], y = new float[4], z = new float[4];
        public final long[] uv = new long[4]; // UVPair.pack
        public float nx, ny, nz;
        public boolean cutout;      // alpha-tested: an overlay candidate
        public boolean translucent; // glass and ice: light bends at each face, so both sides stay
        public boolean tinted;      // the tinted member of a base + overlay pair
        public float tr, tg, tb, emission;
        public int materialId;
        public int kind;            // whatever else must match (portal tags, texture slots)
        public Object texture;
        /** Result: stands for the face on its back as well. */
        public boolean twoSided;
        /** Result: another quad shows it. Not to be drawn, but if it glows its light counts. */
        public boolean lightOnly;
        /** Result of {@link RtInsideOutBoxes#mark}: to be seen from its front only. */
        public boolean insideOut;
        private int group;    // the first quad that shares this one's place
        private double middle; // the sum of all coordinates: a quick "not the same place"

        /** Move along the normal. */
        public final void push(float distance) {
            for (int k = 0; k < 4; k++) {
                x[k] += nx * distance;
                y[k] += ny * distance;
                z[k] += nz * distance;
            }
        }
    }

    /** Resolve the first {@code n} quads. The caller has cleared their two result fields. */
    public static void resolve(List<? extends Quad> quads, int n) {
        for (int i = 0; i < n; i++) {
            Quad q = quads.get(i);
            q.group = -1;
            q.middle = 0.0;
            for (int k = 0; k < 4; k++) {
                q.middle += (double) q.x[k] + q.y[k] + q.z[k];
            }
        }
        Quad[] members = null;
        for (int r = 0; r < n; r++) {
            Quad first = quads.get(r);
            if (first.group != -1) {
                continue;
            }
            first.group = r;
            int size = 1;
            for (int j = r + 1; j < n; j++) {
                Quad other = quads.get(j);
                if (other.group == -1 && Math.abs(first.middle - other.middle) < 12 * SAME_POINT
                        && coincident(first, other)) {
                    other.group = r;
                    if (repeats(quads, r, j)) { // vanilla's petals list the same element twice
                        other.lightOnly = true;
                        other.emission = 0.0f; // the first one's light is all there is
                    } else {
                        size++;
                    }
                }
            }
            if (size == 1) {
                continue;
            }
            if (members == null) {
                members = new Quad[n];
            }
            // Bases (opaque and untinted) first: the first of them stays put. Then the overlays.
            int count = 0;
            for (int pass = 0; pass < 2; pass++) {
                for (int k = r; k < n; k++) {
                    Quad q = quads.get(k);
                    if (q.group == r && !q.lightOnly && (q.cutout || q.tinted) == (pass == 1)) {
                        members[count++] = q;
                    }
                }
            }
            if (!mergeTwoSides(members, count)) {
                for (int rank = 1; rank < count; rank++) {
                    members[rank].push(OFFSET * rank);
                }
            }
        }
    }

    /**
     * One quad for both sides, when each face of this group that looks one way has a partner of the same
     * look that looks the other way. False, with nothing changed, when it does not.
     */
    private static boolean mergeTwoSides(Quad[] members, int count) {
        Quad base = members[0];
        Quad[] backs = new Quad[count]; // the partner of members[i], for those that face as the base does
        int pairs = 0;
        for (int i = 0; i < count; i++) {
            if (sameSide(base, members[i])) {
                continue;
            }
            int front = 0;
            while (front < count && !(backs[front] == null && sameSide(base, members[front])
                    && sameLook(members[front], members[i]))) {
                front++;
            }
            if (front == count) {
                return false;
            }
            backs[front] = members[i];
            pairs++;
        }
        if (pairs * 2 != count) {
            return false;
        }
        int rank = 0;
        for (int i = 0; i < count; i++) {
            Quad front = members[i];
            Quad back = backs[i];
            if (back == null) {
                continue;
            }
            for (int k = 0; k < 4; k++) {
                back.uv[k] = front.uv[nearestCorner(front, back, k)];
            }
            if (rank == 0) {
                front.twoSided = true;
                back.lightOnly = true;
                back.push(OFFSET); // where its light is cast from: just off the quad that stays
            } else {
                front.push(OFFSET * rank);
                back.push(OFFSET * rank);
            }
            rank++;
        }
        return true;
    }

    /** Quad {@code j} of group {@code r} shows exactly what an earlier one of the group already shows. */
    private static boolean repeats(List<? extends Quad> quads, int r, int j) {
        Quad q = quads.get(j);
        for (int i = r; i < j; i++) {
            Quad earlier = quads.get(i);
            if (earlier.group == r && sameSide(earlier, q) && sameLook(earlier, q) && samePicture(earlier, q)) {
                return true;
            }
        }
        return false;
    }

    private static boolean samePicture(Quad a, Quad b) {
        for (int k = 0; k < 4; k++) {
            if (!sameUv(a.uv[nearestCorner(a, b, k)], b.uv[k])) {
                return false;
            }
        }
        return true;
    }

    private static boolean sameSide(Quad a, Quad b) {
        return a.nx * b.nx + a.ny * b.ny + a.nz * b.nz >= 0.0f;
    }

    /** The same part of the same texture in the same colours, whichever way round. */
    private static boolean sameLook(Quad a, Quad b) {
        if (a.texture != b.texture || a.materialId != b.materialId || a.kind != b.kind || a.cutout != b.cutout
                || a.translucent || b.translucent || a.emission != b.emission
                || a.tr != b.tr || a.tg != b.tg || a.tb != b.tb) {
            return false;
        }
        int taken = 0;
        for (int k = 0; k < 4; k++) {
            int m = 0;
            while (m < 4 && ((taken & 1 << m) != 0 || !sameUv(a.uv[k], b.uv[m]))) {
                m++;
            }
            if (m == 4) {
                return false;
            }
            taken |= 1 << m;
        }
        return true;
    }

    private static boolean sameUv(long a, long b) {
        return Math.abs(Float.intBitsToFloat((int) (a >>> 32)) - Float.intBitsToFloat((int) (b >>> 32))) < SAME_UV
                && Math.abs(Float.intBitsToFloat((int) a) - Float.intBitsToFloat((int) b)) < SAME_UV;
    }

    /** Which corner of {@code q} lies where corner {@code k} of {@code other} does. */
    private static int nearestCorner(Quad q, Quad other, int k) {
        int best = 0;
        float bestDistance = Float.MAX_VALUE;
        for (int m = 0; m < 4; m++) {
            float dx = q.x[m] - other.x[k], dy = q.y[m] - other.y[k], dz = q.z[m] - other.z[k];
            float distance = dx * dx + dy * dy + dz * dz;
            if (distance < bestDistance) {
                bestDistance = distance;
                best = m;
            }
        }
        return best;
    }

    /** True if every corner of {@code a} coincides with a corner of {@code b} (same quad, any winding). */
    private static boolean coincident(Quad a, Quad b) {
        for (int k = 0; k < 4; k++) {
            boolean found = false;
            for (int m = 0; m < 4; m++) {
                if (Math.abs(a.x[k] - b.x[m]) < SAME_POINT && Math.abs(a.y[k] - b.y[m]) < SAME_POINT
                        && Math.abs(a.z[k] - b.z[m]) < SAME_POINT) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                return false;
            }
        }
        return true;
    }
}
