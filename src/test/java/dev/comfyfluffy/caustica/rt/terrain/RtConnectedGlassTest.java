package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.rt.RtCoplanarQuads;
import net.minecraft.core.Direction;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.IntBinaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtConnectedGlassTest {
    private static final int FRAME = 0xFFD0EAE9, SPECK = 0xFFA8D0D9, CLEAR = 0x00808080, GLINT = 0xFFD0EAE8;
    /** Vanilla's glass: a frame one texel wide with specks in it, and glints in the middle. */
    private static final IntBinaryOperator GLASS = (x, y) ->
            x == 0 || y == 0 || x == 15 || y == 15 ? x == y || y == 15 && x % 7 == 3 ? SPECK : FRAME
                    : x + y == 6 && x > 1 && x < 5 ? GLINT : CLEAR;
    /** Where the sprite lies in the atlas. */
    private static final float U0 = 0.25f, V0 = 0.5f, SIZE = 1.0f / 64;

    private record Part(float[] x, float[] y, float[] z, float[] s, float[] t, boolean frame) {
        float area() {
            return (max(x) - min(x)) * (max(y) - min(y));
        }

        boolean covers(float atX, float atY) {
            return atX > min(x) && atX < max(x) && atY > min(y) && atY < max(y);
        }
    }

    private static float min(float[] a) {
        return Math.min(Math.min(a[0], a[1]), Math.min(a[2], a[3]));
    }

    private static float max(float[] a) {
        return Math.max(Math.max(a[0], a[1]), Math.max(a[2], a[3]));
    }

    /** The south side of the block at 0, 0, 0, seen from the south: u grows to the east and v downwards. */
    private static RtCoplanarQuads.Quad face(float s0, float s1) {
        RtCoplanarQuads.Quad q = new RtCoplanarQuads.Quad();
        float[] s = {s0, s0, s1, s1}, t = {0, 1, 1, 0};
        for (int k = 0; k < 4; k++) {
            q.x[k] = s[k];
            q.y[k] = 1 - t[k];
            q.z[k] = 1;
            q.uv[k] = RtPictureAxes.uv(U0 + s[k] * SIZE, V0 + t[k] * SIZE);
        }
        q.nz = 1;
        return q;
    }

    private static List<Part> cut(RtCoplanarQuads.Quad q, RtGlassLook look, RtConnectedGlass.Joins joins) {
        List<Part> parts = new ArrayList<>();
        boolean cut = new RtConnectedGlass().cut(q, RtPictureAxes.of(q), look, joins, U0, V0, U0 + SIZE, V0 + SIZE, filter -> {
            float[] s = new float[4], t = new float[4];
            for (int k = 0; k < 4; k++) {
                s[k] = (RtPictureAxes.u(q.uv[k]) - U0) / SIZE;
                t[k] = (RtPictureAxes.v(q.uv[k]) - V0) / SIZE;
            }
            assertTrue(filter == look.frameFilter || filter == look.middleFilter);
            parts.add(new Part(q.x.clone(), q.y.clone(), q.z.clone(), s, t, filter == look.frameFilter));
        });
        assertEquals(cut, !parts.isEmpty());
        return parts;
    }

    private static RtConnectedGlass.Joins joined(Set<Direction> sides, boolean corners) {
        return new RtConnectedGlass.Joins() {
            @Override
            public boolean side(Direction toward) {
                return sides.contains(toward);
            }

            @Override
            public boolean corner(Direction one, Direction other) {
                return corners;
            }
        };
    }

    private static final Set<Direction> ALONE = EnumSet.noneOf(Direction.class);
    private static final Set<Direction> INSIDE =
            EnumSet.of(Direction.EAST, Direction.WEST, Direction.UP, Direction.DOWN);

    @Test
    void theTextureIsAClearMiddleWithAFrameAroundIt() {
        RtGlassLook look = RtGlassLook.of(GLASS, 16, 16);
        assertNotNull(look);
        for (float width : new float[]{look.left, look.top, look.right, look.bottom}) {
            assertEquals(1 / 16.0f, width);
        }
        assertEquals(CLEAR, GLASS.applyAsInt((int) (look.clearU * 16), (int) (look.clearV * 16)));
        assertEquals(FRAME, GLASS.applyAsInt((int) (look.plainBottom * 16), 15));
        assertEquals(FRAME, GLASS.applyAsInt(0, (int) (look.plainLeft * 16)));
        assertNotEquals(look.frameFilter, look.middleFilter);
        assertEquals(0, Float.floatToRawIntBits(look.middleFilter) >>> 21 & 127, "nothing to filter light with");
        assertEquals(127, Float.floatToRawIntBits(look.frameFilter) >>> 21 & 127);
        assertFalse(Float.isNaN(look.frameFilter), "a float that is not a number may change on its way");
    }

    @Test
    void aPictureWithoutAPlainMiddleStaysAsItIs() {
        assertNull(RtGlassLook.of((x, y) -> 0x66000000 | (x * 16 + y) * 0x010101, 16, 16));
        assertNull(RtGlassLook.of((x, y) -> x < 6 ? FRAME : CLEAR, 16, 16), "half of a picture is not a frame");
        RtGlassLook plain = RtGlassLook.of((x, y) -> 0x66993333, 16, 16);
        assertNotNull(plain);
        assertEquals(0.0f, plain.left + plain.top + plain.right + plain.bottom);
    }

    /** Every point of the face is covered once, by the frame near the borders and by one clear colour elsewhere. */
    @Test
    void aBlockOnItsOwnHasAFrameAllAround() {
        List<Part> parts = cut(face(0, 1), RtGlassLook.of(GLASS, 16, 16), joined(ALONE, false));
        assertEquals(5, parts.size());
        for (int i = 0; i < 64; i++) {
            for (int j = 0; j < 64; j++) {
                float x = (i + 0.5f) / 64, y = (j + 0.5f) / 64;
                List<Part> here = parts.stream().filter(part -> part.covers(x, y)).toList();
                assertEquals(1, here.size());
                boolean border = Math.min(Math.min(x, 1 - x), Math.min(y, 1 - y)) < 1 / 16.0f;
                assertEquals(border, here.get(0).frame());
            }
        }
        for (Part part : parts) {
            boolean level = max(part.x()) - min(part.x()) > 0.5f;
            for (int k = 0; k < 4; k++) {
                if (part.frame()) { // across the frame it is the picture's own, along it one place without specks
                    assertEquals(level ? 1 - part.y()[k] : part.x()[k], level ? part.t()[k] : part.s()[k], 1.0e-5f);
                }
                float s = (min(part.s()) + max(part.s())) / 2, t = (min(part.t()) + max(part.t())) / 2;
                assertEquals(part.frame() ? FRAME : CLEAR, GLASS.applyAsInt((int) (s * 16), (int) (t * 16)));
            }
            RtCoplanarQuads.Quad q = new RtCoplanarQuads.Quad();
            for (int k = 0; k < 4; k++) {
                q.x[k] = part.x()[k];
                q.y[k] = part.y()[k];
                q.z[k] = part.z()[k];
                q.uv[k] = RtPictureAxes.uv(part.s()[k], part.t()[k]);
            }
            assertEquals(new RtPictureAxes(Direction.EAST, Direction.DOWN), RtPictureAxes.of(q));
        }
    }

    @Test
    void insideAWindowThereIsNoFrame() {
        RtGlassLook look = RtGlassLook.of(GLASS, 16, 16);
        List<Part> parts = cut(face(0, 1), look, joined(INSIDE, true));
        assertEquals(1, parts.size());
        assertFalse(parts.get(0).frame());
        assertEquals(1.0f, parts.get(0).area());

        // Where two frames meet at a corner that this block has no border at, it fills in the corner.
        List<Part> corners = cut(face(0, 1), look, joined(INSIDE, false)).stream().filter(Part::frame).toList();
        assertEquals(4, corners.size());
        for (Part corner : corners) {
            assertEquals(1 / 256.0f, corner.area());
        }

        // The lower border of a window: one strip, right across.
        List<Part> lower = cut(face(0, 1), look, joined(EnumSet.complementOf(EnumSet.of(Direction.DOWN)), true));
        assertEquals(2, lower.size());
        Part strip = lower.stream().filter(Part::frame).findFirst().orElseThrow();
        assertEquals(1 / 16.0f, strip.area());
        assertEquals(0.0f, min(strip.y()));

        List<Part> hidden = cut(face(0, 1), look, null);
        assertEquals(1, hidden.size(), "hidden frames");
        assertFalse(hidden.get(0).frame());
    }

    /** A pane's face is made of an arm that shows a side of the picture and a post that shows the middle of it. */
    @Test
    void theArmOfAPaneHasItsPartOfTheFrame() {
        RtGlassLook look = RtGlassLook.of(GLASS, 16, 16);
        List<Part> arm = cut(face(9 / 16.0f, 1), look, joined(ALONE, false));
        assertEquals(4, arm.size());
        assertTrue(arm.stream().filter(part -> part.covers(0.6f, 0.5f)).noneMatch(Part::frame), "none towards the post");
        assertTrue(arm.stream().filter(part -> part.covers(0.99f, 0.5f)).allMatch(Part::frame));
        assertEquals(3, cut(face(7 / 16.0f, 9 / 16.0f), look, joined(ALONE, false)).size());
    }

    /** The narrow sides of a pane show a stripe of a picture that is empty beside it. */
    @Test
    void theEdgeOfAPaneIsLeftAlone() {
        RtGlassLook edge = RtGlassLook.of((x, y) -> x == 7 || x == 8 ? FRAME : 0, 16, 16);
        assertNotNull(edge);
        RtCoplanarQuads.Quad q = face(7 / 16.0f, 9 / 16.0f);
        float[] before = q.x.clone();
        assertTrue(cut(q, edge, joined(ALONE, false)).isEmpty());
        assertEquals(before[2], q.x[2]);
    }

    @Test
    void picturesMayLieAnyWayRound() {
        RtCoplanarQuads.Quad q = face(0, 1);
        long first = q.uv[0];
        System.arraycopy(q.uv, 1, q.uv, 0, 3);
        q.uv[3] = first;
        assertEquals(new RtPictureAxes(Direction.DOWN, Direction.WEST), RtPictureAxes.of(q));
        RtGlassLook look = RtGlassLook.of(GLASS, 16, 16);
        // Joined below, the picture's right border: only that strip is gone.
        List<Part> parts = cut(q, look, joined(EnumSet.of(Direction.DOWN), false));
        assertTrue(parts.stream().filter(part -> part.covers(0.5f, 0.01f)).noneMatch(Part::frame));
        assertTrue(parts.stream().filter(part -> part.covers(0.5f, 0.99f)).allMatch(Part::frame));
        assertTrue(parts.stream().filter(part -> part.covers(0.01f, 0.5f)).allMatch(Part::frame));

        q.uv[1] = q.uv[0];
        q.uv[2] = q.uv[0];
        assertNull(RtPictureAxes.of(q), "a picture without an area has no directions");
    }
}
