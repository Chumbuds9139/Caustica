package dev.comfyfluffy.caustica.rt;

import org.junit.jupiter.api.Test;

import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtLateFrameWatchTest {
    private static final long MS = 1_000_000L;

    @Test
    void theTreeStartsInTheGameLoopAndSkipsWhatLibrariesDoInside() {
        RtLateFrameWatch.Place place = new RtLateFrameWatch.Place();
        place.add(stack("jdk.internal.misc.Unsafe.park", "java.util.concurrent.locks.LockSupport.park",
                "com.example.map.Writer.write", "com.example.map.Map.draw", "net.minecraft.client.Minecraft.renderFrame",
                "net.minecraft.client.Minecraft.run", "net.minecraft.client.main.Main.main"), 60 * MS);
        place.add(stack("com.example.map.Map.draw", "net.minecraft.client.Minecraft.renderFrame",
                "net.minecraft.client.Minecraft.run", "net.minecraft.client.main.Main.main"), 30 * MS);
        place.add(stack("net.minecraft.client.Minecraft.tick", "net.minecraft.client.Minecraft.run",
                "net.minecraft.client.main.Main.main"), 10 * MS);
        assertEquals("""
                     90  Minecraft.renderFrame > Map.draw
                       60  Writer.write > LockSupport.park
                     10  Minecraft.tick
                """, place.text(20));
        assertEquals("LockSupport.park", place.hotSpot());
        assertEquals(1, place.text(1).lines().count());
    }

    @Test
    void treesAddUp() {
        RtLateFrameWatch.Place all = new RtLateFrameWatch.Place();
        for (int i = 0; i < 3; i++) {
            RtLateFrameWatch.Place one = new RtLateFrameWatch.Place();
            one.add(stack("a.B.c", "a.B.d"), 10 * MS);
            all.add(one);
        }
        assertEquals("     30  B.d > B.c\n", all.text(5));
        assertNull(new RtLateFrameWatch.Place().hotSpot());
        assertEquals("", new RtLateFrameWatch.Place().text(5));
    }

    @Test
    void onlyALateFrameIsLookedAt() {
        RtLateFrameWatch watch = new RtLateFrameWatch();
        assertNull(watch.next(System.nanoTime() + 5_000 * MS));
        for (int i = 0; i < 20; i++) {
            assertNull(watch.next(System.nanoTime() + 5_000 * MS), "on time");
        }
        watch.next(System.nanoTime() + 5 * MS);
        slowWork(System.nanoTime() + 300 * MS);
        RtLateFrameWatch.Place seen = watch.next(0L);
        assertTrue(seen != null && seen.nanos > 20 * MS && seen.nanos < 2_000 * MS);
        assertTrue(seen.text(50).contains("RtLateFrameWatchTest.slowWork"), seen.text(50));
        LockSupport.parkNanos(20 * MS);
        assertNull(watch.next(0L), "nobody asked");
        assertFalse(Thread.currentThread().isInterrupted());
    }

    private static void slowWork(long until) {
        while (System.nanoTime() < until) {
            LockSupport.parkNanos(MS);
        }
    }

    private static StackTraceElement[] stack(String... methods) {
        StackTraceElement[] stack = new StackTraceElement[methods.length];
        for (int i = 0; i < methods.length; i++) {
            int dot = methods[i].lastIndexOf('.');
            stack[i] = new StackTraceElement(methods[i].substring(0, dot), methods[i].substring(dot + 1), null, -1);
        }
        return stack;
    }
}
