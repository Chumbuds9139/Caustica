package dev.comfyfluffy.caustica.rt.accel;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class RtImageTest {
    @Test
    void newImageWithTheHandleOfAnOldOneIsAnotherImage() {
        long view = 0x7fb0498fc400L;
        assertEquals(view, RtImage.identity(view)); // not one of ours
        RtImage.opened(view);
        long first = RtImage.identity(view);
        assertEquals(first, RtImage.identity(view));
        RtImage.closed(view);
        RtImage.opened(view);
        assertNotEquals(first, RtImage.identity(view));
        RtImage.closed(view);
        assertEquals(view, RtImage.identity(view));
        assertEquals(0L, RtImage.identity(0L));
    }
}
