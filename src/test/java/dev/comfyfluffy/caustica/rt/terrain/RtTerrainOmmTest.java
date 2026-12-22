package dev.comfyfluffy.caustica.rt.terrain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

final class RtTerrainOmmTest {
    /** Light passes the opaque texels of a flame, so there the any-hit shader is asked; its holes stay holes. */
    @Test
    void flamesAreAskedWhereTheyAreOpaque() {
        byte[] states = {0b01_00_11_01, 0b01_01_01_01, 0b01_01_01_01};
        RtTerrainOmm.askWhereOpaque(states, 0, 2);
        assertArrayEquals(new byte[]{(byte) 0b11_00_11_11, (byte) 0b11_11_11_11, 0b01_01_01_01}, states);
    }
}
