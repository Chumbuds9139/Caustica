package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.rt.RtCoplanarQuads.Quad;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which faces of a block model are a glow to look through, in the shapes vanilla's models have. */
final class RtInsideOutBoxesTest {
    /** A lit redstone torch: the stick, and a box around its head whose faces look at the head. */
    @Test
    void theGlowAroundATorchIsFound() {
        List<Quad> stick = box(7, 0, 7, 9, 10, 9, true), glow = box(6.5f, 7.5f, 6.5f, 9.5f, 10.5f, 9.5f, false);
        List<Quad> model = new ArrayList<>(stick);
        model.addAll(glow);
        model.addAll(box(0, -2, 0, 16, -1, 16, true)); // a repeater's slab
        RtInsideOutBoxes.mark(model, model.size());
        assertTrue(glow.stream().allMatch(q -> q.insideOut));
        assertEquals(glow.size(), model.stream().filter(q -> q.insideOut).count());

        RtInsideOutBoxes.mark(stick, stick.size()); // the quads are reused from block to block
        assertFalse(stick.stream().anyMatch(q -> q.insideOut));
        RtInsideOutBoxes.mark(glow, glow.size()); // nothing in it
        assertFalse(glow.stream().anyMatch(q -> q.insideOut));
    }

    /** Hollow blocks (spawners, vaults, cauldrons) show their inside, and that inside is a wall. */
    @Test
    void theInsideOfAHollowBlockStays() {
        List<Quad> spawner = new ArrayList<>(box(0, 0, 0, 16, 16, 16, true));
        spawner.addAll(box(0, 0, 0, 16, 16, 16, false));
        RtInsideOutBoxes.mark(spawner, spawner.size());
        assertFalse(spawner.stream().anyMatch(q -> q.insideOut));

        List<Quad> cauldron = new ArrayList<>(box(0, 3, 0, 16, 16, 16, true));
        cauldron.addAll(box(2, 4, 2, 14, 16, 14, false));
        cauldron.addAll(box(2, 15, 2, 14, 15, 14, true)); // its lava touches the walls
        RtInsideOutBoxes.mark(cauldron, cauldron.size());
        assertFalse(cauldron.stream().anyMatch(q -> q.insideOut));
    }

    /** The six faces of a box in sixteenths of a block, looking out or in. */
    private static List<Quad> box(float x0, float y0, float z0, float x1, float y1, float z1, boolean out) {
        List<Quad> faces = new ArrayList<>();
        float[] lo = {x0 / 16, y0 / 16, z0 / 16}, hi = {x1 / 16, y1 / 16, z1 / 16};
        for (int axis = 0; axis < 3; axis++) {
            for (int side = -1; side <= 1; side += 2) {
                Quad q = new Quad();
                float[][] at = {q.x, q.y, q.z};
                for (int k = 0; k < 4; k++) {
                    int a = (axis + 1) % 3, b = (axis + 2) % 3;
                    at[axis][k] = side < 0 ? lo[axis] : hi[axis];
                    at[a][k] = k == 1 || k == 2 ? hi[a] : lo[a];
                    at[b][k] = k >= 2 ? hi[b] : lo[b];
                }
                int looks = out ? side : -side;
                q.nx = axis == 0 ? looks : 0;
                q.ny = axis == 1 ? looks : 0;
                q.nz = axis == 2 ? looks : 0;
                faces.add(q);
            }
        }
        return faces;
    }
}
