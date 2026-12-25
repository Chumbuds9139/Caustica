package dev.comfyfluffy.caustica.rt.terrain;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RtLightUploadTest {
    private static final long MB = 1L << 20;

    @Test
    void walkingOnTakesNoNewMemory() {
        long size = 0L;
        int taken = 0;
        for (int step = 0; step < 100; step++) {
            long bytes = 40 * MB + (step * 37 % 100) * MB / 10; // 40 to 50 MB, up and down
            if (!RtLightGridManager.fits(size, bytes)) {
                size = RtLightGridManager.roomFor(bytes);
                taken++;
            }
        }
        assertTrue(taken == 1, "taken " + taken + " times");
    }

    @Test
    void memoryOfABrightPlaceIsGivenBackInADarkOne() {
        long size = RtLightGridManager.roomFor(40 * MB);
        assertTrue(RtLightGridManager.fits(size, 20 * MB));
        assertFalse(RtLightGridManager.fits(size, 2 * MB));
        assertFalse(RtLightGridManager.fits(size, size + 1));
        assertTrue(RtLightGridManager.fits(RtLightGridManager.roomFor(MB), 100L), "a small one is not worth it");
    }
}
