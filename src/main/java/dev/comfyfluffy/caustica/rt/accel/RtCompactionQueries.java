package dev.comfyfluffy.caustica.rt.accel;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;

import java.nio.LongBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_QUERY_TYPE_ACCELERATION_STRUCTURE_COMPACTED_SIZE_KHR;

/**
 * The questions to the graphics card how small a terrain structure can be copied, one per build. They are lent from a pool that
 * stays: making and destroying a pool per section meant hundreds of both a second while terrain streams.
 */
public final class RtCompactionQueries {
    static final int PER_POOL = 256;

    /** Makes and destroys pools of {@link #PER_POOL} queries. */
    interface Driver {
        long create();

        void destroy(long pool);
    }

    /** One query, held by one build at a time. */
    final class Query {
        final long pool;
        final int index;
        private boolean lent;

        private Query(long pool, int index) {
            this.pool = pool;
            this.index = index;
        }

        /** Only once the graphics card is done with it. */
        void giveBack() {
            synchronized (RtCompactionQueries.this) {
                if (lent) {
                    lent = false;
                    free.addFirst(this);
                }
            }
        }
    }

    private final Driver driver;
    private final List<Long> pools = new ArrayList<>();
    private final ArrayDeque<Query> free = new ArrayDeque<>();

    RtCompactionQueries(Driver driver) {
        this.driver = driver;
    }

    public static RtCompactionQueries create(RtContext ctx) {
        return new RtCompactionQueries(new Driver() {
            @Override
            public long create() {
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    VkQueryPoolCreateInfo info = VkQueryPoolCreateInfo.calloc(stack).sType$Default()
                            .queryType(VK_QUERY_TYPE_ACCELERATION_STRUCTURE_COMPACTED_SIZE_KHR).queryCount(PER_POOL);
                    LongBuffer pool = stack.mallocLong(1);
                    RtContext.check(VK10.vkCreateQueryPool(ctx.vk(), info, null, pool), "vkCreateQueryPool(compacted sizes)");
                    RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_QUERY_POOL, pool.get(0), "terrain BLAS compacted sizes");
                    return pool.get(0);
                }
            }

            @Override
            public void destroy(long pool) {
                VK10.vkDestroyQueryPool(ctx.vk(), pool, null);
            }
        });
    }

    synchronized Query take() {
        if (free.isEmpty()) {
            long pool = driver.create();
            pools.add(pool);
            for (int i = 0; i < PER_POOL; i++) {
                free.addLast(new Query(pool, i));
            }
        }
        Query query = free.removeFirst();
        query.lent = true;
        return query;
    }

    /** Once the device is idle. */
    public synchronized void close() {
        pools.forEach(driver::destroy);
        pools.clear();
        free.clear();
    }
}
