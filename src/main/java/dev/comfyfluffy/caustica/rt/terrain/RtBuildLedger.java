package dev.comfyfluffy.caustica.rt.terrain;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Which section builds are under way, and which of their results may still go on show. Render thread only.
 *
 * <p>A section that is edited while it is being rebuilt needs another build, but the one under way is not
 * waste: it is newer than what is on screen. Throwing it away used to freeze a section for as long as it
 * was edited faster than it could be built. At 25 frames per second that is one edit per tick, which is
 * what digging sand with a good shovel or a running redstone clock does.
 *
 * <p>So an edit only <em>overtakes</em> the build under way. An overtaken build is still published when it
 * arrives before the newer one. One overtaken build is kept per section, the oldest, because that one
 * arrives first: keeping the latest instead would let the next edit replace it before it ever arrives.
 *
 * @param <T> a build; two builds are the same if they are the same object
 */
final class RtBuildLedger<T> {
    /** What to do with a finished build. */
    enum Arrival {
        /** The newest build of its section. */
        NEWEST,
        /** An edit came after it, so a newer one is queued or under way; until then it is the best there is. */
        OVERTAKEN,
        /** The section left, or something newer is already on show. */
        UNWANTED
    }

    private final Long2ObjectOpenHashMap<T> newest = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<T> overtaken = new Long2ObjectOpenHashMap<>();
    /** Told about each build whose result is given up while it is still under way. */
    private final Consumer<T> givenUp;

    RtBuildLedger(Consumer<T> givenUp) {
        this.givenUp = givenUp;
    }

    /** Sections whose newest state is being built. */
    int size() {
        return newest.size();
    }

    /** Whether a build that covers every edit so far is under way. */
    boolean isCurrent(long key) {
        return newest.containsKey(key);
    }

    /** Whether any build is under way whose result may still be shown. */
    boolean isUnderWay(long key) {
        return newest.containsKey(key) || overtaken.containsKey(key);
    }

    void started(long key, T build) {
        T previous = newest.put(key, build);
        if (previous != null) {
            givenUp.accept(previous);
        }
    }

    /** The section was edited: a build under way no longer covers its newest state. */
    void edited(long key) {
        T build = newest.remove(key);
        if (build != null && overtaken.putIfAbsent(key, build) != null) {
            givenUp.accept(build);
        }
    }

    /** The section left the scene: nothing under way for it may be shown, even if it comes back. */
    void left(long key) {
        T build = overtaken.remove(key);
        if (build != null) {
            givenUp.accept(build);
        }
        build = newest.remove(key);
        if (build != null) {
            givenUp.accept(build);
        }
    }

    void retainOnly(LongOpenHashSet keep) {
        List<T> dropped = new ArrayList<>();
        retainOnly(overtaken, keep, dropped);
        retainOnly(newest, keep, dropped);
        dropped.forEach(givenUp); // only now: the listener may look at this ledger
    }

    private void retainOnly(Long2ObjectOpenHashMap<T> builds, LongOpenHashSet keep, List<T> dropped) {
        builds.long2ObjectEntrySet().removeIf(entry -> {
            if (keep.contains(entry.getLongKey())) {
                return false;
            }
            dropped.add(entry.getValue());
            return true;
        });
    }

    /** A build finished. Unless the answer is {@link Arrival#UNWANTED} its result is to be published. */
    Arrival arrived(long key, T build) {
        if (newest.get(key) == build) {
            newest.remove(key);
            T older = overtaken.remove(key);
            if (older != null) {
                givenUp.accept(older); // it lost the race; showing it now would be a step back
            }
            return Arrival.NEWEST;
        }
        if (overtaken.get(key) == build) {
            overtaken.remove(key);
            return Arrival.OVERTAKEN;
        }
        return Arrival.UNWANTED;
    }

    /** World reset: forget everything, without telling anyone. */
    void clear() {
        newest.clear();
        overtaken.clear();
    }
}
