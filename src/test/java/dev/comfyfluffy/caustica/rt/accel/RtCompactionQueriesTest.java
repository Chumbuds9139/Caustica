package dev.comfyfluffy.caustica.rt.accel;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RtCompactionQueriesTest {
    private static final class FakeDriver implements RtCompactionQueries.Driver {
        final List<Long> made = new ArrayList<>();
        final List<Long> destroyed = new ArrayList<>();

        @Override
        public long create() {
            long pool = 100L + made.size();
            made.add(pool);
            return pool;
        }

        @Override
        public void destroy(long pool) {
            destroyed.add(pool);
        }
    }

    @Test
    void oneAfterTheOtherNeedsOnePoolOnly() {
        FakeDriver driver = new FakeDriver();
        RtCompactionQueries queries = new RtCompactionQueries(driver);
        for (int i = 0; i < 5000; i++) {
            queries.take().giveBack();
        }
        assertEquals(1, driver.made.size());
        queries.close();
        assertEquals(driver.made, driver.destroyed);
    }

    @Test
    void noTwoBuildsHoldTheSameQuery() {
        FakeDriver driver = new FakeDriver();
        RtCompactionQueries queries = new RtCompactionQueries(driver);
        Set<String> held = new HashSet<>();
        for (int i = 0; i < 2 * RtCompactionQueries.PER_POOL + 1; i++) {
            RtCompactionQueries.Query query = queries.take();
            assertTrue(query.index >= 0 && query.index < RtCompactionQueries.PER_POOL);
            assertTrue(held.add(query.pool + "/" + query.index));
        }
        assertEquals(3, driver.made.size());
    }

    @Test
    void aQueryGivenBackTwiceIsLentOnce() {
        RtCompactionQueries queries = new RtCompactionQueries(new FakeDriver());
        RtCompactionQueries.Query query = queries.take();
        query.giveBack();
        query.giveBack();
        assertSame(query, queries.take());
        assertNotSame(query, queries.take());
    }
}
