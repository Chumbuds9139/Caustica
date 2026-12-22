package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.rt.RtCoplanarQuads.Quad;
import net.minecraft.client.model.geom.builders.UVPair;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Quads of one block that share a place: what a ray should meet there. */
final class RtCoplanarQuadsTest {
    private static final float STEP = RtCoplanarQuads.OFFSET;

    /** A plant's plane as vanilla lists it: each side shows the picture unmirrored to whoever looks at it. */
    @Test
    void aFlatPartKeepsOneQuadForBothSides() {
        Quad north = side(false, 1), south = side(true, 1);
        RtCoplanarQuads.resolve(List.of(north, south), 2);

        assertTrue(north.twoSided);
        assertFalse(north.lightOnly);
        assertEquals(8.0f, north.z[0], 0.0f, "the quad that stays does not move");
        assertTrue(south.lightOnly, "a ray would see its mirrored picture through the other's holes");
        assertFalse(south.twoSided);
        assertEquals(8.0f + STEP, south.z[0], 1.0e-6f, "its light is cast from just outside the other");
        assertSamePlaces(north, south);
    }

    /** An open eyeblossom: a plant's plane with a glowing layer over each side. */
    @Test
    void aLayerOnAFlatPartShowsTheSamePictureFromBothSides() {
        Quad north = side(false, 1), south = side(true, 1), glowNorth = side(false, 2), glowSouth = side(true, 2);
        glowNorth.emission = glowSouth.emission = 1.0f;
        RtCoplanarQuads.resolve(List.of(north, south, glowNorth, glowSouth), 4);

        assertTrue(north.twoSided && south.lightOnly);
        assertFalse(glowNorth.lightOnly || glowSouth.lightOnly || glowNorth.twoSided || glowSouth.twoSided);
        assertEquals(8.0f - STEP, glowNorth.z[0], 1.0e-6f);
        assertEquals(8.0f + STEP, glowSouth.z[0], 1.0e-6f, "from behind, too, the layer is in front");
        assertSamePlaces(glowNorth, glowSouth);
    }

    /** A grass block's side: dirt with a tinted overlay, both facing out. */
    @Test
    void layersOfOneSideAreSpreadOutward() {
        Quad overlay = side(true, 2), dirt = side(true, 1);
        overlay.tinted = true;
        dirt.cutout = false;
        RtCoplanarQuads.resolve(List.of(overlay, dirt), 2);

        assertEquals(8.0f, dirt.z[0], 0.0f, "the base stays, whatever the order");
        assertEquals(8.0f + STEP, overlay.z[0], 1.0e-6f);
        assertFalse(dirt.twoSided || overlay.twoSided || dirt.lightOnly || overlay.lightOnly);
    }

    /** A sunflower's face and its back are different pictures; glass bends light at each of its faces. */
    @Test
    void sidesThatDoNotMatchBothStay() {
        Quad front = side(false, 1), back = side(true, 2);
        Quad pane = side(false, 1), paneBack = side(true, 1);
        pane.translucent = paneBack.translucent = true;
        for (List<Quad> pair : List.of(List.of(front, back), List.of(pane, paneBack))) {
            RtCoplanarQuads.resolve(pair, 2);
            for (Quad q : pair) {
                assertFalse(q.twoSided || q.lightOnly);
            }
            assertEquals(8.0f, pair.get(0).z[0], 0.0f);
            assertEquals(8.0f + STEP, pair.get(1).z[0], 1.0e-6f);
        }
        Quad small = side(true, 1); // the same texture, but only a corner of it
        small.uv[2] = UVPair.pack(0.5f, 0.5f);
        Quad whole = side(false, 1);
        RtCoplanarQuads.resolve(List.of(whole, small), 2);
        assertFalse(whole.twoSided || small.lightOnly);
    }

    /** Vanilla's two-petal models list one element twice. */
    @Test
    void anElementListedTwiceIsDrawnOnce() {
        Quad up = side(false, 1), down = side(true, 1), upAgain = side(false, 1), downAgain = side(true, 1);
        Quad elsewhere = side(false, 1);
        for (int k = 0; k < 4; k++) {
            elsewhere.z[k] = 3.0f;
        }
        List<Quad> quads = List.of(up, down, upAgain, elsewhere, downAgain);
        RtCoplanarQuads.resolve(quads, 5);
        assertEquals(2, quads.stream().filter(q -> !q.lightOnly).count());
        assertTrue(up.twoSided);
        assertFalse(elsewhere.twoSided || elsewhere.lightOnly);

        Quad lamp = side(false, 1), sameLamp = side(false, 1);
        lamp.emission = sameLamp.emission = 1.0f;
        RtCoplanarQuads.resolve(List.of(lamp, sameLamp), 2);
        assertEquals(1.0f, lamp.emission + sameLamp.emission, 0.0f, "one face, one lamp");
    }

    /** A unit face at z = 8 that looks north or south, with the whole texture upright and unmirrored on it. */
    private static Quad side(boolean south, int material) {
        Quad q = new Quad();
        q.cutout = true;
        q.materialId = material;
        q.nz = south ? 1 : -1;
        q.tr = q.tg = q.tb = 1;
        for (int k = 0; k < 4; k++) {
            // Corners 0..3 run top left, bottom left, bottom right, top right for whoever looks at the face.
            boolean right = k >= 2, bottom = k == 1 || k == 2;
            q.x[k] = right == south ? 1 : 0;
            q.y[k] = bottom ? 0 : 1;
            q.z[k] = 8;
            q.uv[k] = UVPair.pack(right ? 1 : 0, bottom ? 1 : 0);
        }
        return q;
    }

    /** Every corner of the one carries the texture coordinates the other has in the same place. */
    private static void assertSamePlaces(Quad a, Quad b) {
        for (int k = 0; k < 4; k++) {
            for (int m = 0; m < 4; m++) {
                if (a.x[k] == b.x[m] && a.y[k] == b.y[m]) {
                    assertEquals(a.uv[k], b.uv[m]);
                }
            }
        }
    }
}
