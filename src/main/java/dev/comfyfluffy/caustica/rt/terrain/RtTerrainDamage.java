package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.CausticaMod;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.util.Locale;

/**
 * Sections that the graphics card has stored wrongly. The corners of a triangle come from the acceleration structure and
 * its normal from the mesher's records. Where the two do not fit, the hit shaders tell
 * ({@code HIT_FAULT_TERRAIN_DAMAGED} in {@code world_common.slang}): such a triangle is slanted, with a hole beside it, and
 * stays so until something changes in its section. So the section is built again, and what was wrong goes to the log.
 *
 * <p>Render thread only, but for {@link #compare}.
 */
final class RtTerrainDamage {
    private static final int RECORD_FLOATS = RtSectionTable.SectionGeom.TERRAIN_PRIM_BYTES / Float.BYTES;
    private static final int RECORD_FLAGS = 9;
    /** Cosine between the normal and what the corners say, above which the two fit. The shader's 0.9 leaves a margin. */
    private static final float FITS = 0.97f;
    /** How often a section is built again. */
    private static final int REPAIRS = 3;
    /** After so many repairs that did not help, no more are made. */
    private static final int IN_VAIN = 8;

    /** What a ray met: which triangle of the section, and its corners, each with a component of the normal behind it. */
    record Seen(int triangle, float[] corners) {
        /** How that differs from the section's mesh. */
        String against(float[] positions, int[] indices) {
            if (3L * triangle + 2 >= indices.length) {
                return "the section has changed since";
            }
            StringBuilder text = new StringBuilder();
            for (int k = 0; k < 3; k++) {
                int at = 3 * indices[3 * triangle + k];
                if (positions[at] != corners[4 * k] || positions[at + 1] != corners[4 * k + 1]
                        || positions[at + 2] != corners[4 * k + 2]) {
                    text.append(text.isEmpty() ? "" : "; ").append("corner ").append(k).append(" was ")
                            .append(place(corners, 4 * k)).append(" instead of ").append(place(positions, at));
                }
            }
            return text.isEmpty() ? "its corners were right, so its normal was not" : text.toString();
        }

        @Override
        public String toString() {
            return "triangle " + triangle + " " + place(corners, 0) + " " + place(corners, 4) + " " + place(corners, 8)
                    + " with the normal (" + corners[3] + ", " + corners[7] + ", " + corners[11] + ")";
        }

        private static String place(float[] of, int at) {
            return "(" + of[at] + ", " + of[at + 1] + ", " + of[at + 2] + ")";
        }
    }

    private final Long2IntOpenHashMap repairs = new Long2IntOpenHashMap();
    private final Long2ObjectOpenHashMap<Seen> seen = new Long2ObjectOpenHashMap<>();
    private int inVain;
    private int sections;
    private String last;
    private volatile String lastDifference;

    /**
     * Tell the shaders which triangles do not fit their normal in the first place. Both halves of a face have that of the
     * first, and the surface of lava can be bent.
     */
    static void markBent(float[] positions, int[] indices, float[] records) {
        for (int i = 0, r = 0; i < indices.length; i += 3, r += RECORD_FLOATS) {
            int a = 3 * indices[i], b = 3 * indices[i + 1], c = 3 * indices[i + 2];
            float x1 = positions[b] - positions[a], y1 = positions[b + 1] - positions[a + 1];
            float z1 = positions[b + 2] - positions[a + 2];
            float x2 = positions[c] - positions[a], y2 = positions[c + 1] - positions[a + 1];
            float z2 = positions[c + 2] - positions[a + 2];
            float x = y1 * z2 - z1 * y2, y = z1 * x2 - x1 * z2, z = x1 * y2 - y1 * x2;
            float along = Math.abs(x * records[r] + y * records[r + 1] + z * records[r + 2]);
            if (!(along > FITS * (float) Math.sqrt(x * x + y * y + z * z))) {
                records[r + RECORD_FLAGS] = Float.intBitsToFloat(
                        Float.floatToRawIntBits(records[r + RECORD_FLAGS]) | RtTerrainMesher.TERRAIN_PRIM_BENT);
            }
        }
    }

    /**
     * A ray met a damaged triangle in this section, for the first time since it was built.
     *
     * @param made    how the structure came to be ({@code RtAccel.made})
     * @param seconds since it was built
     * @return whether to build the section again
     */
    boolean found(long key, Seen what, String made, double seconds) {
        sections++;
        int before = repairs.addTo(key, 1);
        if (before > 0) {
            inVain++;
        }
        if (before >= REPAIRS || inVain >= IN_VAIN) {
            return false;
        }
        seen.put(key, what);
        last = String.format(Locale.ROOT, "%s, %.1f s old", made, seconds);
        lastDifference = null;
        CausticaMod.LOGGER.warn("The graphics card has a damaged triangle in the terrain section at {}, {}, {} "
                        + "(structure: {}): {}. The section is built again.", RtTerrain.sectionX(key) << 4,
                RtTerrain.sectionY(key) << 4, RtTerrain.sectionZ(key) << 4, last, what);
        return true;
    }

    /** Whether the section may have a compact copy for its structure. Not after damage: the copy may be what did it. */
    boolean mayCompact(long key) {
        return !repairs.containsKey(key);
    }

    /** What was wrong with the section that is about to be built again, or null. */
    Seen take(long key) {
        return seen.remove(key);
    }

    /** The section is built again: write down what was wrong. On a worker. */
    void compare(Seen what, float[] positions, int[] indices) {
        String difference = what.against(positions, indices);
        lastDifference = difference;
        CausticaMod.LOGGER.warn("Damaged triangle {}: {}", what.triangle(), difference);
    }

    void clear() {
        repairs.clear();
        seen.clear();
        inVain = 0;
    }

    /** For the F8 report; empty if there is nothing to tell. */
    String report() {
        if (sections == 0) {
            return "";
        }
        String difference = lastDifference;
        return "damaged terrain since the game started: " + sections + " sections, built again. The last one was "
                + last + (difference == null ? "" : ": " + difference) + '\n';
    }
}
