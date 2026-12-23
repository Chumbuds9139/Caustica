package dev.comfyfluffy.caustica.rt.material;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The texels of a grass block's side that the hanging grass, a picture of its own, is in front of. */
final class RtHiddenTexelsTest {
    @Test
    void theOverlayHidesWhatIsBehindItsOpaqueTexels() {
        boolean[] hidden = RtBlockMaterials.hiddenBy((x, y) -> y == 0 || y == 1 && x == 2 ? 255 : 0, 4, 4, 4, 4);
        assertNotNull(hidden);
        for (int i = 0; i < 16; i++) {
            assertEquals(i < 4 || i == 6, hidden[i], "texel " + i);
        }
        // A picture of twice the resolution under the same overlay.
        boolean[] finer = RtBlockMaterials.hiddenBy((x, y) -> y == 0 ? 255 : 0, 4, 4, 8, 8);
        for (int i = 0; i < 64; i++) {
            assertEquals(i < 16, finer[i], "texel " + i);
        }
    }

    /** The lower half stands in for hidden texels, so nothing of it may be hidden. */
    @Test
    void anOverlayOfTheWholePictureHidesNothing() {
        assertNull(RtBlockMaterials.hiddenBy((x, y) -> 255, 4, 4, 4, 4));
        assertNull(RtBlockMaterials.hiddenBy((x, y) -> y == 2 ? 255 : 0, 4, 4, 4, 4));
        assertNull(RtBlockMaterials.hiddenBy((x, y) -> 0, 4, 4, 4, 4), "an empty one");
    }

    @Test
    void hiddenTexelsTakeTheMapsOfTheEarthBelow() {
        int texels = 4 * 4;
        float[] surface0 = new float[texels * 4], normalAo = new float[texels * 4], surface1 = new float[texels * 4];
        for (int i = 0; i < texels * 4; i++) {
            surface0[i] = i;
            normalAo[i] = 100 + i;
            surface1[i] = i % 4 == 3 ? 0 : 200 + i;
        }
        float[] untouched = normalAo.clone();
        boolean[] hidden = new boolean[texels];
        hidden[1] = true;
        RtBlockMaterials.showEarthBehind(hidden, surface0, normalAo, surface1);
        assertArrayEquals(new float[]{36, 37, 38, 39}, Arrays.copyOfRange(surface0, 4, 8)); // texel 9 is two rows below
        assertArrayEquals(new float[]{136, 137, 138, 139}, Arrays.copyOfRange(normalAo, 4, 8));
        assertArrayEquals(new float[]{236, 237, 238, 1}, Arrays.copyOfRange(surface1, 4, 8), "marked");
        for (int i = 0; i < texels * 4; i++) {
            if (i < 4 || i >= 8) {
                assertEquals(untouched[i], normalAo[i]);
            }
        }
        assertEquals(0.0f, surface1[3] + surface1[11]);
    }
}
