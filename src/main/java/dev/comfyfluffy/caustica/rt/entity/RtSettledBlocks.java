package dev.comfyfluffy.caustica.rt.entity;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.util.function.LongConsumer;
import java.util.function.LongPredicate;

/**
 * Blocks that have just come to rest: sand that has landed, what a piston has pushed. The entity that carried one is
 * gone at once, but the terrain has the block only once its section has been built again, and for the frames between
 * there was nothing where the block is. Until then they are drawn where they came to rest.
 *
 * @param <T> what is needed to draw one
 */
final class RtSettledBlocks<T> {
    /** Longer than any build takes; vanilla gives up after the same time. */
    static final long LONGEST_NANOS = 1_000_000_000L;

    private record Settled<T>(T block, long since) {
    }

    private final Long2ObjectOpenHashMap<Settled<T>> blocks = new Long2ObjectOpenHashMap<>();
    /** The blocks that pistons were moving in the frame before, and those of this frame. */
    private LongOpenHashSet movedBefore = new LongOpenHashSet();
    private LongOpenHashSet moving = new LongOpenHashSet();
    private Object world;

    /** Forgets everything of another world. */
    void in(Object world) {
        if (this.world != world) {
            clear();
            this.world = world;
        }
    }

    void settled(long pos, T block, long now) {
        blocks.put(pos, new Settled<>(block, now));
    }

    /** A piston is moving the block that will be at {@code pos}. To be told in every frame. */
    void moving(long pos) {
        moving.add(pos);
    }

    /** Calls {@code arrival} for each block that a piston moved in the frame before and moves no longer. */
    void arrived(LongConsumer arrival) {
        for (LongIterator it = movedBefore.iterator(); it.hasNext(); ) {
            long pos = it.nextLong();
            if (!moving.contains(pos)) {
                arrival.accept(pos);
            }
        }
        LongOpenHashSet before = movedBefore;
        movedBefore = moving;
        moving = before;
        moving.clear();
    }

    interface Drawing<T> {
        void draw(long pos, T block);
    }

    /** Draws the blocks that the terrain does not have yet and forgets the others. */
    void draw(long now, LongPredicate stillMissing, Drawing<T> drawing) {
        for (ObjectIterator<Long2ObjectMap.Entry<Settled<T>>> it = blocks.long2ObjectEntrySet().iterator(); it.hasNext(); ) {
            Long2ObjectMap.Entry<Settled<T>> entry = it.next();
            if (now - entry.getValue().since() > LONGEST_NANOS || !stillMissing.test(entry.getLongKey())) {
                it.remove();
            } else {
                drawing.draw(entry.getLongKey(), entry.getValue().block());
            }
        }
    }

    boolean isEmpty() {
        return blocks.isEmpty();
    }

    void clear() {
        blocks.clear();
        movedBefore.clear();
        moving.clear();
        world = null;
    }
}
