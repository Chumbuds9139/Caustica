package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.rt.RtCoplanarQuads;
import net.minecraft.core.Direction;

/**
 * Cuts the face of a glass block or pane into its clear middle and what is left of its frame, which vanilla draws
 * around every block. Where the glass goes on there is none, so a window of many blocks has one frame around it.
 */
final class RtConnectedGlass {
    /** Where the glass goes on past a border of the face, and past a corner between two such borders. */
    interface Joins {
        boolean side(Direction toward);

        boolean corner(Direction one, Direction other);
    }

    /** Takes one part: the quad that is being cut has its corners now. */
    interface Parts {
        /** @param filter what the part does to light that passes: {@link RtGlassLook#middleFilter} */
        void next(float filter);
    }

    /** A border this close to one of a texel lies on it, in texels. */
    private static final float SNAP = 1.0e-2f;

    // The face that is being cut, in shares of its sprite.
    private final float[] s = new float[4], t = new float[4];
    private final float[] cutS = new float[4], cutT = new float[4];
    /** What each of the nine fields (corners, borders, middle) shows. */
    private final int[] field = new int[9];
    /** The middle, the frame along the upper or lower border, or that along the left or right one. */
    private static final int CLEAR = 0, LEVEL = 1, UPRIGHT = 2, DONE = 3;
    private final float[] x = new float[4], y = new float[4], z = new float[4];

    /**
     * Turn {@code q} into each of its parts in turn. False, with nothing done, for a face that is not a picture of this
     * glass: the edge of a pane, or a quad that lies aslant on its texture.
     *
     * @param joins   null to leave out the whole frame
     * @param u0      where the sprite lies in the atlas: from {@code u0, v0} to {@code u1, v1}
     */
    boolean cut(RtCoplanarQuads.Quad q, RtPictureAxes axes, RtGlassLook look, Joins joins,
                float u0, float v0, float u1, float v1, Parts out) {
        float s0 = Float.MAX_VALUE, s1 = -Float.MAX_VALUE, t0 = Float.MAX_VALUE, t1 = -Float.MAX_VALUE;
        for (int k = 0; k < 4; k++) {
            s[k] = snap((RtPictureAxes.u(q.uv[k]) - u0) / (u1 - u0), look.width);
            t[k] = snap((RtPictureAxes.v(q.uv[k]) - v0) / (v1 - v0), look.height);
            s0 = Math.min(s0, s[k]);
            s1 = Math.max(s1, s[k]);
            t0 = Math.min(t0, t[k]);
            t1 = Math.max(t1, t[k]);
        }
        if (s0 < 0.0f || s1 > 1.0f || t0 < 0.0f || t1 > 1.0f || s0 >= s1 || t0 >= t1
                || !look.mostlyClear(s0, t0, s1, t1)) {
            return false;
        }
        int origin = -1, alongS = -1, alongT = -1, opposite = -1;
        for (int k = 0; k < 4; k++) {
            if (s[k] == s0 && t[k] == t0) origin = k;
            else if (s[k] == s1 && t[k] == t0) alongS = k;
            else if (s[k] == s0 && t[k] == t1) alongT = k;
            else if (s[k] == s1 && t[k] == t1) opposite = k;
        }
        if (origin < 0 || alongS < 0 || alongT < 0 || opposite < 0) {
            return false;
        }
        cuts(cutS, s0, look.left, 1.0f - look.right, s1);
        cuts(cutT, t0, look.top, 1.0f - look.bottom, t1);
        System.arraycopy(q.x, 0, x, 0, 4);
        System.arraycopy(q.y, 0, y, 0, 4);
        System.arraycopy(q.z, 0, z, 0, 4);
        markFields(axes, joins);
        for (int row = 0; row < 3; row++) {
            for (int column = 0; column < 3; column++) {
                int shows = field[row * 3 + column];
                if (shows == DONE || empty(column, row)) {
                    continue;
                }
                int lastColumn = column;
                while (lastColumn < 2 && goesOn(shows, lastColumn + 1, row)) {
                    lastColumn++;
                }
                int lastRow = row;
                while (lastRow < 2 && goesOn(shows, column, lastColumn, lastRow + 1)) {
                    lastRow++;
                }
                for (int r = row; r <= lastRow; r++) {
                    java.util.Arrays.fill(field, r * 3 + column, r * 3 + lastColumn + 1, DONE);
                }
                float fromS = cutS[column], fromT = cutT[row], toS = cutS[lastColumn + 1], toT = cutT[lastRow + 1];
                for (int k = 0; k < 4; k++) {
                    boolean far = s[k] == s1, low = t[k] == t1;
                    float atS = far ? toS : fromS, atT = low ? toT : fromT;
                    float a = (atS - s0) / (s1 - s0), b = (atT - t0) / (t1 - t0);
                    q.x[k] = at(x, origin, alongS, alongT, a, b);
                    q.y[k] = at(y, origin, alongS, alongT, a, b);
                    q.z[k] = at(z, origin, alongS, alongT, a, b);
                    // Where the picture is to be the same all along: half a texel of it, the same way round.
                    if (shows != UPRIGHT) {
                        atS = (shows == CLEAR ? look.clearU : row == 0 ? look.plainTop : look.plainBottom)
                                + (far ? 0.25f : -0.25f) / look.width;
                    }
                    if (shows != LEVEL) {
                        atT = (shows == CLEAR ? look.clearV : column == 0 ? look.plainLeft : look.plainRight)
                                + (low ? 0.25f : -0.25f) / look.height;
                    }
                    q.uv[k] = RtPictureAxes.uv(u0 + atS * (u1 - u0), v0 + atT * (v1 - v0));
                }
                out.next(shows == CLEAR ? look.middleFilter : look.frameFilter);
            }
        }
        return true;
    }

    private static float snap(float share, int texels) {
        float at = share * texels;
        float near = Math.round(at);
        return Math.abs(at - near) < SNAP ? near / texels : share;
    }

    private static void cuts(float[] cuts, float from, float one, float two, float to) {
        cuts[0] = from;
        cuts[1] = Math.clamp(one, from, to);
        cuts[2] = Math.clamp(two, cuts[1], to);
        cuts[3] = to;
    }

    private void markFields(RtPictureAxes axes, Joins joins) {
        java.util.Arrays.fill(field, CLEAR);
        if (joins == null) {
            return;
        }
        Direction right = axes.right(), down = axes.down();
        Direction left = right.getOpposite(), up = down.getOpposite();
        field[1] = joins.side(up) ? CLEAR : LEVEL;
        field[3] = joins.side(left) ? CLEAR : UPRIGHT;
        field[5] = joins.side(right) ? CLEAR : UPRIGHT;
        field[7] = joins.side(down) ? CLEAR : LEVEL;
        field[0] = corner(field[1], field[3], joins, left, up);
        field[2] = corner(field[1], field[5], joins, right, up);
        field[6] = corner(field[7], field[3], joins, left, down);
        field[8] = corner(field[7], field[5], joins, right, down);
    }

    /** One of the borders that meet here goes on to the end. Without any, two frames of other blocks may meet here. */
    private static int corner(int level, int upright, Joins joins, Direction aside, Direction along) {
        return level != CLEAR ? level : upright != CLEAR ? upright : joins.corner(aside, along) ? CLEAR : LEVEL;
    }

    private boolean empty(int column, int row) {
        return cutS[column + 1] <= cutS[column] || cutT[row + 1] <= cutT[row];
    }

    /** Whether this field belongs to a part that shows that. One without an area belongs to any. */
    private boolean goesOn(int shows, int column, int row) {
        return empty(column, row) || field[row * 3 + column] == shows;
    }

    private boolean goesOn(int shows, int column, int lastColumn, int row) {
        for (int c = column; c <= lastColumn; c++) {
            if (!goesOn(shows, c, row)) {
                return false;
            }
        }
        return true;
    }

    private static float at(float[] corners, int origin, int alongS, int alongT, float a, float b) {
        float from = corners[origin];
        return from + a * (corners[alongS] - from) + b * (corners[alongT] - from);
    }
}
