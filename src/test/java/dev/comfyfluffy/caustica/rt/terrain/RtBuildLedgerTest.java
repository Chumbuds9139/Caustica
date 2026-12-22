package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.rt.terrain.RtBuildLedger.Arrival;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RtBuildLedgerTest {
    private static final long KEY = 7L;

    private final List<String> givenUp = new ArrayList<>();
    private final RtBuildLedger<String> ledger = new RtBuildLedger<>(givenUp::add);

    @Test
    void aBuildNobodyEditedIsTheNewest() {
        ledger.started(KEY, "a");
        assertTrue(ledger.isCurrent(KEY));
        assertEquals(1, ledger.size());
        assertEquals(Arrival.NEWEST, ledger.arrived(KEY, "a"));
        assertFalse(ledger.isCurrent(KEY));
        assertEquals(0, ledger.size());
        assertEquals(List.of(), givenUp);
    }

    @Test
    void anEditDoesNotWasteTheBuildUnderWay() {
        ledger.started(KEY, "a");
        ledger.edited(KEY);
        assertFalse(ledger.isCurrent(KEY), "the edit still has to be built");
        ledger.started(KEY, "b");
        assertEquals(Arrival.OVERTAKEN, ledger.arrived(KEY, "a"));
        assertEquals(Arrival.NEWEST, ledger.arrived(KEY, "b"));
        assertEquals(List.of(), givenUp);
    }

    @Test
    void anOlderBuildThatArrivesLastIsNotAStepBack() {
        ledger.started(KEY, "a");
        ledger.edited(KEY);
        ledger.started(KEY, "b");
        assertEquals(Arrival.NEWEST, ledger.arrived(KEY, "b"));
        assertEquals(List.of("a"), givenUp);
        assertEquals(Arrival.UNWANTED, ledger.arrived(KEY, "a"));
    }

    @Test
    void theOldestOfSeveralIsKeptBecauseItArrivesFirst() {
        ledger.started(KEY, "a");
        ledger.edited(KEY);
        ledger.started(KEY, "b");
        ledger.edited(KEY);
        assertEquals(List.of("b"), givenUp);
        ledger.started(KEY, "c");
        assertEquals(Arrival.OVERTAKEN, ledger.arrived(KEY, "a"));
        assertEquals(Arrival.UNWANTED, ledger.arrived(KEY, "b"));
        assertEquals(Arrival.NEWEST, ledger.arrived(KEY, "c"));
    }

    @Test
    void aSectionThatLeftShowsNothingEvenIfItComesBack() {
        ledger.started(KEY, "a");
        ledger.edited(KEY);
        ledger.started(KEY, "b");
        ledger.left(KEY);
        assertEquals(List.of("a", "b"), givenUp);
        ledger.started(KEY, "c");
        assertEquals(Arrival.UNWANTED, ledger.arrived(KEY, "a"));
        assertEquals(Arrival.UNWANTED, ledger.arrived(KEY, "b"));
        assertEquals(Arrival.NEWEST, ledger.arrived(KEY, "c"));
    }

    @Test
    void retainOnlyDropsBothKindsOutsideTheWindow() {
        ledger.started(1L, "one-old");
        ledger.edited(1L);
        ledger.started(1L, "one-new");
        ledger.started(2L, "two");
        ledger.retainOnly(LongOpenHashSet.of(2L));
        assertEquals(List.of("one-old", "one-new"), givenUp);
        assertTrue(ledger.isCurrent(2L));
        assertEquals(1, ledger.size());
        assertEquals(Arrival.UNWANTED, ledger.arrived(1L, "one-new"));
    }

    /** One edit per tick at 25 frames per second, with builds that take a little over a frame. */
    @Test
    void aSectionEditedFasterThanItIsBuiltStillGetsUpdates() {
        record Build(int readyAt) { }
        RtBuildLedger<Build> builds = new RtBuildLedger<>(build -> { });
        ArrayDeque<Build> underWay = new ArrayDeque<>();
        int shown = 0;
        int longestWait = 0;
        int lastShown = 0;
        int nextTick = 0;
        for (int now = 0; now < 10_000; now += 40) {
            boolean edited = false;
            while (nextTick <= now) {
                nextTick += 50;
                edited = true;
            }
            if (edited) {
                builds.edited(KEY);
            }
            while (!underWay.isEmpty() && underWay.peek().readyAt() <= now) {
                if (builds.arrived(KEY, underWay.poll()) != Arrival.UNWANTED) {
                    shown++;
                    lastShown = now;
                }
            }
            longestWait = Math.max(longestWait, now - lastShown);
            if (edited) {
                Build build = new Build(now + 60);
                underWay.add(build);
                builds.started(KEY, build);
            }
        }
        assertTrue(shown > 100, "published " + shown + " of about 200 edits in ten seconds");
        assertTrue(longestWait <= 160, "longest wait " + longestWait + " ms");
    }
}
