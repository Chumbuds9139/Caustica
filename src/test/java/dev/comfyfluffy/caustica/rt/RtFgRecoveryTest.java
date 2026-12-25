package dev.comfyfluffy.caustica.rt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RtFgRecoveryTest {
    private static final long SECOND = 1_000_000_000L;

    @Test
    void oneErrorCostsAFewSeconds() {
        RtFgRecovery recovery = new RtFgRecovery();
        assertFalse(recovery.goesOn(0L, "balanced"), "nothing to recover from");
        recovery.failed(10 * SECOND, "balanced");
        assertTrue(recovery.stopped());
        assertFalse(recovery.goesOn(12 * SECOND, "balanced"));
        assertTrue(recovery.goesOn(13 * SECOND, "balanced"));
        assertFalse(recovery.stopped());
    }

    @Test
    void anErrorThatStaysIsNotTriedForEver() {
        RtFgRecovery recovery = new RtFgRecovery();
        long now = 0L;
        int tries = 0;
        for (int second = 0; second < 3600; second++, now += SECOND) {
            if (!recovery.stopped() || recovery.goesOn(now, "balanced")) {
                recovery.failed(now, "balanced");
                tries++;
            }
        }
        assertEquals(4, tries);
        assertFalse(recovery.triesAgain());
        assertTrue(recovery.goesOn(now, "performance"), "the player chose something else");
        recovery.failed(now, "performance");
        assertTrue(recovery.triesAgain(), "and that gets all its tries");
    }

    @Test
    void anErrorLongAgoIsForgotten() {
        RtFgRecovery recovery = new RtFgRecovery();
        long now = 0L;
        for (int hour = 0; hour < 10; hour++) {
            recovery.failed(now, "balanced");
            assertTrue(recovery.goesOn(now + 4 * SECOND, "balanced"), "hour " + hour);
            now += 3600 * SECOND;
        }
    }
}
