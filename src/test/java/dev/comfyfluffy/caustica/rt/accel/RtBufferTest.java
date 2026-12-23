package dev.comfyfluffy.caustica.rt.accel;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RtBufferTest {
    @Test
    void theFirstAlignedAddressIsTheNextMultiple() {
        assertEquals(0L, RtBuffer.firstAligned(0x1_0000_0100L, 256L));
        assertEquals(255L, RtBuffer.firstAligned(0x1_0000_0101L, 256L));
        assertEquals(1L, RtBuffer.firstAligned(0x1_0000_01ffL, 256L));
        assertEquals(0L, RtBuffer.firstAligned(0x1_0000_01ffL, 1L));
        assertEquals(0L, RtBuffer.firstAligned(0x1_0000_01ffL, 0L));
    }

    @Test
    void whatWasAskedForFitsBehindTheFirstAlignedAddress() {
        for (long alignment = 1L; alignment <= 1L << 16; alignment <<= 1) {
            for (long address = 0xffff_ff00L; address < 0xffff_ff00L + 512L; address += 7L) {
                long start = RtBuffer.firstAligned(address, alignment);
                assertEquals(0L, (address + start) % alignment);
                assertTrue(start >= 0L && start <= alignment - 1L);
            }
        }
    }
}
