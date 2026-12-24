package dev.comfyfluffy.caustica.rt;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanQueue;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaMod;
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongToIntFunction;
import org.lwjgl.sdl.SDLEvents;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.NVLowLatency2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkOutOfBandQueueTypeInfoNV;
import org.lwjgl.vulkan.VkPresentIdKHR;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSemaphoreWaitInfo;

/**
 * Shows the pictures of a frame at an even distance: the generated one when the graphics card is done with the frame, the
 * rendered one half a frame later ({@link RtFramePacing} says when). Both are finished at the same moment, so presenting them
 * right after each other, as {@link RtFramePresenter} does by itself, shows the generated picture for a single refresh
 * and the rendered one for the rest of the frame on any screen faster than the output.
 *
 * <p>Presents wait for everything submitted to their queue before them. The graphics queue already works on the next
 * frame by the time the rendered picture is due, so this thread presents on a queue of its own
 * ({@link RtDeviceBringup#reservePresentQueue}), and the render thread never waits for it.
 *
 * <p>Vulkan wants a swapchain and a queue used by one thread at a time. {@link #host} guards both; the render thread takes
 * it to acquire pictures ({@link #acquire}) and to wait for the whole device ({@link #exclusively}). Everything the thread
 * has been given is on its way to the screen once {@link #drain} returns, which the render thread calls before it
 * presents by itself or takes the swapchain down.
 */
public final class RtPresentThread {
    public static final RtPresentThread INSTANCE = new RtPresentThread();

    /** Sleeping is only good to a millisecond or two; the rest of a wait is spent spinning. */
    private static final long SPIN_NANOS = 2_000_000L;
    /** One wait for the graphics card, short enough to notice a {@link #drain}. */
    private static final long READY_SLICE_NANOS = 10_000_000L;
    /** The render thread waits for this one no longer than this before it looks after the window again. */
    private static final long PATIENCE_MILLIS = 20L;
    private static final int VK_SUBOPTIMAL = 1000001003;

    /**
     * The pictures of one frame in the order they go on the screen, the rendered one last.
     *
     * @param waits         for each picture, the semaphore the graphics card signals when it is drawn
     * @param timeline      Minecraft's submit counter on the graphics card, which reaches {@code readyAt} when the whole frame is
     *                      done
     * @param presentId     the rendered picture's Reflex id, 0 without Reflex
     */
    record Frame(VkDevice device, VkQueue queue, long swapchain, int[] images, long[] waits, long timeline, long readyAt,
                 long presentId) {
    }

    /** Guards the swapchain and the present queue. Fair, so neither thread can keep the other out. */
    private final ReentrantLock host = new ReentrantLock(true);
    /** Frames waiting to be shown; also the monitor for the fields below it. */
    private final ArrayDeque<Frame> frames = new ArrayDeque<>();
    private Thread thread;
    private boolean busy;
    private boolean stopping;
    /** Show everything at once: somebody waits in {@link #drain}. */
    private volatile boolean hurry;
    /** The worst result Minecraft has not heard about yet: out of date, suboptimal or an error. */
    private int result = VK10.VK_SUCCESS;

    private VkQueue queue;
    /** Render thread only: presents were handed over since the queue was last known to be done with them all. */
    private boolean queueUsed;
    private boolean surfaceSupported;
    private volatile boolean failed;

    private final RtFramePacing pacing = new RtFramePacing();
    private long shownRendered;
    // How long the generated and the rendered pictures were the newest ones, for the log and the F8 report.
    private final Object gapLock = new Object();
    private double generatedMs;
    private double renderedMs;
    private int gaps;

    private RtPresentThread() {
    }

    /** Whether pictures can go out at an even distance on this device and window, and the player wants it. */
    public boolean usable() {
        return CausticaConfig.Rt.Fg.EVEN_PACING.value() && !failed && surfaceSupported;
    }

    /** Whether this device has the queue at all; the option is shown only then. */
    public static boolean available() {
        return RtDeviceBringup.presentQueueReserved();
    }

    /** The window has a new swapchain: ask whether its surface takes pictures from the present queue. */
    public void swapchainCreated(VulkanDevice device, long surface) {
        surfaceSupported = false;
        if (!RtDeviceBringup.presentQueueReserved()) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var supported = stack.callocInt(1);
            int r = KHRSurface.vkGetPhysicalDeviceSurfaceSupportKHR(device.vkDevice().getPhysicalDevice(),
                    RtDeviceBringup.presentQueueFamilyIndex(), surface, supported);
            surfaceSupported = r == VK10.VK_SUCCESS && supported.get(0) != 0;
        }
        if (surfaceSupported && queue == null) {
            queue = new VulkanQueue(device, RtDeviceBringup.presentQueueFamilyIndex(),
                    RtDeviceBringup.presentQueueIndex()).vkQueue();
            if (RtDeviceBringup.reflexEnabled()) {
                // Its presents belong to no frame of the render thread's: Reflex must not wait for them.
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    NVLowLatency2.vkQueueNotifyOutOfBandNV(queue, VkOutOfBandQueueTypeInfoNV.calloc(stack).sType$Default()
                            .queueType(NVLowLatency2.VK_OUT_OF_BAND_QUEUE_TYPE_PRESENT_NV));
                }
            }
        }
        if (!surfaceSupported) {
            CausticaMod.LOGGER.info("The window takes no pictures from queue family {}: generated and rendered pictures are "
                    + "shown back to back", RtDeviceBringup.presentQueueFamilyIndex());
        }
    }

    /** The queue for a {@link Frame}. */
    VkQueue queue() {
        return queue;
    }

    /**
     * Hand over a frame's pictures. Render thread only, after the frame was submitted. Returns what a present would:
     * the worst result since the last call, so a swapchain that is out of date is noticed one frame later.
     */
    int show(Frame frame) {
        queueUsed = true;
        synchronized (frames) {
            if (thread == null) {
                stopping = false;
                thread = new Thread(this::run, "Caustica present");
                thread.setDaemon(true);
                thread.setPriority(Thread.MAX_PRIORITY);
                thread.start();
            }
            frames.add(frame);
            frames.notifyAll();
            int r = result;
            result = VK10.VK_SUCCESS;
            return r;
        }
    }

    private boolean idle() {
        synchronized (frames) {
            return frames.isEmpty() && !busy;
        }
    }

    /** Show what is still waiting at once, and return when the graphics card has taken it. Render thread only. */
    public void drain() {
        if (!queueUsed) {
            return;
        }
        boolean interrupted = false;
        hurry = true;
        LockSupport.unpark(thread);
        while (!idle()) {
            try {
                synchronized (frames) {
                    if (!frames.isEmpty() || busy) {
                        frames.wait(PATIENCE_MILLIS);
                    }
                }
            } catch (InterruptedException e) {
                interrupted = true;
            }
            answerWindow();
        }
        hurry = false;
        // What follows is a present on another queue or the end of this swapchain and its semaphores: these presents
        // must have happened by then, not only have been asked for.
        exclusively(() -> {
            synchronized (RtContext.queueLock(queue)) {
                VK10.vkQueueWaitIdle(queue);
            }
        });
        queueUsed = false;
        pacing.reset();
        shownRendered = 0L;
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** The swapchain is about to be destroyed: {@link #drain}, and forget what its presents returned. */
    public void swapchainGoing() {
        drain();
        synchronized (frames) {
            result = VK10.VK_SUCCESS;
        }
    }

    /** End the thread (device teardown). */
    public void stop() {
        drain();
        synchronized (frames) {
            stopping = true;
            frames.notifyAll();
        }
        queue = null;
        surfaceSupported = false;
        failed = false;
    }

    /** Run something that needs the swapchain or every queue of the device to itself. */
    void exclusively(Runnable work) {
        boolean interrupted = false;
        while (true) {
            try {
                if (host.tryLock(PATIENCE_MILLIS, TimeUnit.MILLISECONDS)) {
                    break;
                }
                answerWindow();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        try {
            work.run();
        } finally {
            host.unlock();
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * On Windows a present may have to change the window (to or from full screen), which waits for the thread that owns it.
     * That is the render thread: while it waits for a present, it must go on answering. What the player does meanwhile stays in
     * the queue for Minecraft.
     */
    private static void answerWindow() {
        if (RenderSystem.isOnRenderThread()) {
            SDLEvents.SDL_PumpEvents();
        }
    }

    /**
     * Acquire a swapchain picture on the render thread. {@code acquire} takes a timeout and returns the Vulkan result. While
     * this thread still has pictures to show, the wait is made of short tries, because one long one would keep it from
     * presenting the very picture that is waited for.
     */
    public int acquire(long timeoutNanos, LongToIntFunction acquire) {
        long started = System.nanoTime();
        try {
            return acquireUntil(started + timeoutNanos, acquire);
        } finally {
            RtSlowFrames.INSTANCE.waited(RtSlowFrames.Part.SCREEN, System.nanoTime() - started);
        }
    }

    private int acquireUntil(long end, LongToIntFunction acquire) {
        while (!idle()) {
            int[] r = new int[1];
            exclusively(() -> r[0] = acquire.applyAsInt(0L));
            if (r[0] != VK10.VK_NOT_READY && r[0] != VK10.VK_TIMEOUT) {
                return r[0];
            }
            if (System.nanoTime() >= end) {
                return VK10.VK_TIMEOUT;
            }
            LockSupport.parkNanos(200_000L);
        }
        // Only the render thread hands frames over, so from here on the swapchain is its own.
        int r = acquire.applyAsInt(Math.max(0L, end - System.nanoTime()));
        return r == VK10.VK_NOT_READY ? VK10.VK_TIMEOUT : r;
    }

    private void run() {
        while (true) {
            Frame frame;
            synchronized (frames) {
                busy = false;
                frames.notifyAll();
                while (frames.isEmpty()) {
                    if (stopping) {
                        thread = null;
                        return;
                    }
                    try {
                        frames.wait();
                    } catch (InterruptedException ignored) {
                        // Nobody interrupts this thread on purpose.
                    }
                }
                frame = frames.remove();
                busy = true;
            }
            try {
                showEvenly(frame);
            } catch (Throwable t) {
                failed = true;
                CausticaMod.LOGGER.error("Showing generated pictures evenly failed; they are shown back to back from now on", t);
                // A picture that was never presented is lost to its swapchain: have Minecraft make a new one.
                note(KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR);
            }
        }
    }

    private void showEvenly(Frame frame) {
        int pictures = frame.images.length;
        boolean ready = awaitReady(frame);
        long first = System.nanoTime();
        if (ready) {
            pacing.frameReady(first);
        } else {
            pacing.reset();
        }
        for (int i = 0; i < pictures; i++) {
            waitUntil(first + pacing.hold(i, pictures));
            present(frame, i);
        }
        noteGaps(first, System.nanoTime(), pictures);
    }

    /** Wait until the graphics card is done with the frame. False when it gave up waiting or was told to hurry. */
    private boolean awaitReady(Frame frame) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSemaphoreWaitInfo wait = VkSemaphoreWaitInfo.calloc(stack).sType$Default()
                    .semaphoreCount(1)
                    .pSemaphores(stack.longs(frame.timeline))
                    .pValues(stack.longs(frame.readyAt));
            while (!hurry) {
                int r = VK12.vkWaitSemaphores(frame.device, wait, READY_SLICE_NANOS);
                if (r == VK10.VK_SUCCESS) {
                    return true;
                }
                if (r != VK10.VK_TIMEOUT) {
                    note(r);
                    return false;
                }
            }
            return false;
        }
    }

    /** Wait for the moment a picture is due, or until the next frame is ready as well: then this one is late. */
    private void waitUntil(long due) {
        while (!hurry) {
            long left = due - System.nanoTime();
            if (left <= 0L || nextFrameReady()) {
                return;
            }
            if (left > SPIN_NANOS) {
                LockSupport.parkNanos(Math.min(left - SPIN_NANOS, SPIN_NANOS));
            } else {
                Thread.onSpinWait();
            }
        }
    }

    private boolean nextFrameReady() {
        Frame next;
        synchronized (frames) {
            next = frames.peek();
        }
        if (next == null) {
            return false;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var value = stack.callocLong(1);
            return VK12.vkGetSemaphoreCounterValue(next.device, next.timeline, value) == VK10.VK_SUCCESS
                    && value.get(0) >= next.readyAt;
        }
    }

    private void present(Frame frame, int picture) {
        boolean rendered = picture == frame.images.length - 1;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPresentInfoKHR info = VkPresentInfoKHR.calloc(stack).sType$Default()
                    .pWaitSemaphores(stack.longs(frame.waits[picture]))
                    .swapchainCount(1)
                    .pSwapchains(stack.longs(frame.swapchain))
                    .pImageIndices(stack.ints(frame.images[picture]));
            if (rendered && frame.presentId != 0L && RtDeviceBringup.presentIdEnabled()) {
                info.pNext(VkPresentIdKHR.calloc(stack).sType$Default()
                        .swapchainCount(1)
                        .pPresentIds(stack.longs(frame.presentId)).address());
            }
            if (frame.presentId != 0L) {
                RtReflex.INSTANCE.marker(frame.device, frame.swapchain, RtReflex.MARKER_OUT_OF_BAND_PRESENT_START, frame.presentId);
            }
            exclusively(() -> {
                synchronized (RtContext.queueLock(frame.queue)) {
                    note(KHRSwapchain.vkQueuePresentKHR(frame.queue, info));
                }
            });
            if (frame.presentId != 0L) {
                RtReflex.INSTANCE.marker(frame.device, frame.swapchain, RtReflex.MARKER_OUT_OF_BAND_PRESENT_END, frame.presentId);
            }
        }
    }

    /** Keep a present's result for Minecraft. An error outranks "suboptimal", which outranks success. */
    private void note(int r) {
        synchronized (frames) {
            if (r < 0 && result >= 0 || r == VK_SUBOPTIMAL && result == VK10.VK_SUCCESS) {
                result = r;
            }
        }
    }

    private void noteGaps(long firstShown, long renderedShown, int pictures) {
        if (pictures > 1 && shownRendered != 0L && firstShown - shownRendered < RtFramePacing.PAUSE_NANOS) {
            synchronized (gapLock) {
                renderedMs += (firstShown - shownRendered) / 1.0e6;
                generatedMs += (renderedShown - firstShown) / 1.0e6 / (pictures - 1);
                gaps++;
            }
        }
        shownRendered = renderedShown;
    }

    /**
     * How long, on average since the last call, a generated and a rendered picture were the newest ones, e.g. "15.1/15.4 ms".
     * Null when nothing was shown this way.
     */
    String takeGaps() {
        synchronized (gapLock) {
            if (gaps == 0) {
                return null;
            }
            String text = String.format(Locale.ROOT, "%.1f/%.1f ms", generatedMs / gaps, renderedMs / gaps);
            generatedMs = renderedMs = 0.0;
            gaps = 0;
            return text;
        }
    }
}
