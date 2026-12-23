package dev.comfyfluffy.caustica.rt.terrain;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.comfyfluffy.caustica.rt.RtCoplanarQuads.Quad;
import java.util.List;
import org.junit.jupiter.api.Test;

class RtFlatPicturesTest {
    private static final String HOLES = "clear in places", FILLED = "no clear texel";

    /** Redstone dust: the line and its white overlay, each with a face for either side. */
    @Test
    void dustOnTheFloorIsAPicture() {
        assertTrue(only(floor(0.25f, 1), floor(0.25f, -1), floor(0.25f, 1), floor(0.25f, -1)));
    }

    /** Dust that climbs a wall faces the dust on the floor at a right angle, not from behind. */
    @Test
    void dustThatClimbsAWallIsAPicture() {
        assertTrue(only(floor(0.25f, 1), floor(0.25f, -1), wall(0.25f, 1), wall(0.25f, -1)));
        // Up two walls: the sheets look away from each other as the faces of a pane do, but have backs.
        assertTrue(only(floor(0.25f, 1), floor(0.25f, -1),
                wall(0.25f, 1), wall(0.25f, -1), wall(15.75f, 1), wall(15.75f, -1)));
    }

    /** The hook of a tripwire is wood; only its string is drawn see-through. */
    @Test
    void solidPartsDoNotMatter() {
        Quad wood = floor(4, -1);
        wood.translucent = false;
        assertTrue(only(wood, floor(6, 1), floor(6, -1)));
    }

    /** A pane of clear glass has as many holes as redstone dust, but one can go in and come out. */
    @Test
    void whatHasAnInsideIsGlass() {
        assertFalse(only(floor(0, -1), floor(16, 1)));
        assertFalse(only(wall(7, -1), wall(9, 1)));
    }

    /** The surface of the water in a cauldron is a single face, but nowhere clear. */
    @Test
    void aSheetWithoutHolesStaysASurface() {
        assertFalse(only(textured(floor(15, 1), FILLED)));
        assertFalse(only(floor(0.25f, 1), textured(floor(0.25f, 1), FILLED)));
    }

    @Test
    void aModelWithoutSeeThroughFacesHasNone() {
        Quad stone = floor(16, 1);
        stone.translucent = false;
        assertFalse(only(stone));
        assertFalse(only());
    }

    private static boolean only(Quad... quads) {
        return RtFlatPictures.only(List.of(quads), quads.length, q -> q.texture == HOLES);
    }

    private static Quad floor(float y, float up) {
        Quad q = new Quad();
        for (int k = 0; k < 4; k++) {
            q.x[k] = k == 1 || k == 2 ? 1 : 0;
            q.y[k] = y / 16;
            q.z[k] = k >= 2 ? 1 : 0;
        }
        q.ny = up;
        q.translucent = true;
        return textured(q, HOLES);
    }

    private static Quad wall(float x, float east) {
        Quad q = new Quad();
        for (int k = 0; k < 4; k++) {
            q.x[k] = x / 16;
            q.y[k] = k == 1 || k == 2 ? 1 : 0;
            q.z[k] = k >= 2 ? 1 : 0;
        }
        q.nx = east;
        q.translucent = true;
        return textured(q, HOLES);
    }

    private static Quad textured(Quad q, String texture) {
        q.texture = texture;
        return q;
    }
}
