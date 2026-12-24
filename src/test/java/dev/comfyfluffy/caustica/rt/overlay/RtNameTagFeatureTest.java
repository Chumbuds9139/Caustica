package dev.comfyfluffy.caustica.rt.overlay;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class RtNameTagFeatureTest {
    @Test
    void namesBehindBlocksAreFaint() {
        assertEquals(0xFFFFFFFF, RtNameTagFeature.textColor(true, 0.25f));
        assertEquals(0x7F, RtNameTagFeature.textColor(false, 0.25f) >>> 24, 1);
        assertEquals(0xDF, RtNameTagFeature.textColor(false, 1f) >>> 24, 1); // a darker box, stronger text
        assertEquals(0xFFFFFF, RtNameTagFeature.textColor(false, 0f) & 0xFFFFFF);
    }
}
