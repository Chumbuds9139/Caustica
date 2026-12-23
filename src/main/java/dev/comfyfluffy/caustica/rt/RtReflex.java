package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaMod;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.NVLowLatency2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkLatencySleepInfoNV;
import org.lwjgl.vulkan.VkLatencySleepModeInfoNV;
import org.lwjgl.vulkan.VkLatencySubmissionPresentIdNV;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreTypeCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreWaitInfo;
import org.lwjgl.vulkan.VkSetLatencyMarkerInfoNV;
import org.lwjgl.vulkan.VkSubmitInfo2;

import java.nio.LongBuffer;

/**
 * NVIDIA Reflex (Phase 1b): the per-frame sleep/pacing loop + latency markers, built on the timeline
 * semaphore signaled by {@code vkLatencySleepNV}. Phase 0 (extension + capability probe, see
 * {@link RtDeviceBringup}) and Phase 1a (swapchain {@code VkSwapchainLatencyCreateInfoNV}, see
 * {@code VulkanGpuSurfaceMixin}) are prerequisites this builds on.
 *
 * <p>{@code vkLatencySleepNV} does not itself block — per the extension, it schedules the driver to signal
 * a semaphore value once the paced frame-start time is reached, and the caller is expected to wait on that
 * value itself. That host-side {@code vkWaitSemaphores} in {@link #sleep} IS the actual pacing mechanism;
 * it must run once near the top of the frame, before input sampling/simulation (see
 * {@code MinecraftMixin#caustica$reflexSleep}).
 *
 * <p>The driver paces from what it sees of the frames before: which submissions belong to which frame
 * ({@link #tagSubmission}), and which present ends it. Each frame therefore has one number that its markers, its submissions
 * and its present all carry. It is the number the next present will get ({@link #nextPresentId}), because Vulkan wants every
 * present's number to be greater than the last and Minecraft can present outside the normal loop (for example
 * {@code Minecraft.setScreenAndShow}'s redraw when opening a world).
 *
 * <p>Sleep mode belongs to one swapchain object, so it is applied again after every {@link #swapchainCreated}, and to one state
 * of the setting: switching Reflex on takes effect with the next frame, and switching it off takes the mode off the
 * swapchain again, which the driver would otherwise keep pacing.
 */
public final class RtReflex {
    public static final RtReflex INSTANCE = new RtReflex();

    /** {@code VkLatencyMarkerNV} values (VK_NV_low_latency2); mirrored here to avoid importing the enum at call sites. */
    public static final int MARKER_SIMULATION_START = NVLowLatency2.VK_LATENCY_MARKER_SIMULATION_START_NV;
    public static final int MARKER_SIMULATION_END = NVLowLatency2.VK_LATENCY_MARKER_SIMULATION_END_NV;
    public static final int MARKER_RENDERSUBMIT_START = NVLowLatency2.VK_LATENCY_MARKER_RENDERSUBMIT_START_NV;
    public static final int MARKER_RENDERSUBMIT_END = NVLowLatency2.VK_LATENCY_MARKER_RENDERSUBMIT_END_NV;
    public static final int MARKER_PRESENT_START = NVLowLatency2.VK_LATENCY_MARKER_PRESENT_START_NV;
    public static final int MARKER_PRESENT_END = NVLowLatency2.VK_LATENCY_MARKER_PRESENT_END_NV;
    public static final int MARKER_OUT_OF_BAND_PRESENT_START = NVLowLatency2.VK_LATENCY_MARKER_OUT_OF_BAND_PRESENT_START_NV;
    public static final int MARKER_OUT_OF_BAND_PRESENT_END = NVLowLatency2.VK_LATENCY_MARKER_OUT_OF_BAND_PRESENT_END_NV;

    private static final long SLEEP_WAIT_TIMEOUT_NS = 200_000_000L; // 200ms: generous, never expected to hit

    private long timelineSemaphore;
    private long sleeps; // value the timeline semaphore reaches with the current sleep
    private long presentCounter;
    private long swapchain; // the window's current one; 0 = none
    private long sleepModeSwapchain; // swapchain applySleepMode was last successfully called for; 0 = none yet
    private boolean lastBoost;
    private int lastMinIntervalUs;
    private boolean failed;

    private RtReflex() {
    }

    public static boolean enabled() {
        return CausticaConfig.Rt.Reflex.ENABLED.value() && RtDeviceBringup.reflexEnabled();
    }

    /** The number of the frame that is being made: the one its present will carry. */
    public long nextPresentId() {
        return presentCounter + 1L;
    }

    /**
     * The present is about to happen: returns its number and moves on to the next frame's. Call exactly once per
     * {@code vkQueuePresentKHR}, so no number is ever used twice.
     */
    public long advancePresentId() {
        return ++presentCounter;
    }

    /** The window has a new swapchain. */
    public void swapchainCreated(VkDevice device, long created) {
        swapchain = created;
        sleepModeSwapchain = 0L;
        applySleepMode(device);
    }

    /** The window's swapchain is about to be destroyed: nothing here may use it any more. */
    public void swapchainGoing() {
        swapchain = 0L;
        sleepModeSwapchain = 0L;
    }

    /** The swapchain {@link #applySleepMode} last successfully applied to, or 0 if none (not yet ready). */
    public long appliedSwapchain() {
        return sleepModeSwapchain;
    }

    /**
     * Apply (or refresh) the sleep-mode config on the window's swapchain. Cheap no-op when already applied for
     * this exact swapchain handle with unchanged boost/interval config, so {@link #sleep} calls it every frame.
     */
    private void applySleepMode(VkDevice device) {
        if (!enabled() || failed || swapchain == 0L) {
            return;
        }
        boolean boost = CausticaConfig.Rt.Reflex.LOW_LATENCY_BOOST.value();
        int minIntervalUs = CausticaConfig.Rt.Reflex.MINIMUM_INTERVAL_US.value();
        if (swapchain == sleepModeSwapchain && boost == lastBoost && minIntervalUs == lastMinIntervalUs) {
            return;
        }
        try {
            ensureSemaphore(device);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkLatencySleepModeInfoNV info = VkLatencySleepModeInfoNV.calloc(stack).sType$Default()
                        .lowLatencyMode(true).lowLatencyBoost(boost).minimumIntervalUs(minIntervalUs);
                int r = NVLowLatency2.vkSetLatencySleepModeNV(device, swapchain, info);
                if (r != VK10.VK_SUCCESS) {
                    throw new IllegalStateException("vkSetLatencySleepModeNV failed: " + r);
                }
            }
            sleepModeSwapchain = swapchain;
            lastBoost = boost;
            lastMinIntervalUs = minIntervalUs;
            CausticaMod.LOGGER.info("Reflex: sleep mode applied (boost={}, minIntervalUs={})", boost, minIntervalUs);
        } catch (Throwable t) {
            failed = true;
            CausticaMod.LOGGER.error("Reflex: applySleepMode failed; Reflex disabled for session", t);
        }
    }

    /** Reflex was switched off: the driver must stop pacing this swapchain. */
    private void removeSleepMode(VkDevice device) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            int r = NVLowLatency2.vkSetLatencySleepModeNV(device, sleepModeSwapchain,
                    VkLatencySleepModeInfoNV.calloc(stack).sType$Default());
            CausticaMod.LOGGER.info("Reflex: sleep mode removed (result {})", r);
        }
        sleepModeSwapchain = 0L;
    }

    /**
     * Per-frame pacing: ask the driver to signal the timeline semaphore at the paced frame-start time, then block
     * this (the game) thread until it does. Call once, near the top of the frame, before input
     * sampling/simulation. Follows the setting: returns immediately while Reflex is off.
     */
    public void sleep(VkDevice device) {
        if (!enabled() || failed || swapchain == 0L) {
            if (sleepModeSwapchain != 0L) {
                removeSleepMode(device);
            }
            return;
        }
        applySleepMode(device);
        if (failed || swapchain != sleepModeSwapchain || timelineSemaphore == 0L) {
            return;
        }
        sleeps++;
        long started = System.nanoTime();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkLatencySleepInfoNV sleepInfo = VkLatencySleepInfoNV.calloc(stack).sType$Default()
                    .signalSemaphore(timelineSemaphore).value(sleeps);
            int r = NVLowLatency2.vkLatencySleepNV(device, swapchain, sleepInfo);
            if (r != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkLatencySleepNV failed: " + r);
            }
            VkSemaphoreWaitInfo waitInfo = VkSemaphoreWaitInfo.calloc(stack).sType$Default()
                    .semaphoreCount(1)
                    .pSemaphores(stack.longs(timelineSemaphore)).pValues(stack.longs(sleeps));
            r = VK12.vkWaitSemaphores(device, waitInfo, SLEEP_WAIT_TIMEOUT_NS);
            if (r != VK10.VK_SUCCESS) {
                // A single missed wait just skips pacing for this frame — not fatal, worth knowing about if
                // it happens constantly (would mean the driver never signals, which needs investigating).
                CausticaMod.LOGGER.warn("Reflex: vkWaitSemaphores({}) returned {}; pacing skipped this frame",
                        sleeps, r);
            }
            // The driver holds the frame back until the graphics card has nearly caught up, so this is time spent
            // waiting for it like the wait after a submit, which it makes shorter.
            long waited = System.nanoTime() - started;
            RtLoadGovernor.INSTANCE.noteGpuWait(waited);
            RtSlowFrames.INSTANCE.waited(RtSlowFrames.Part.REFLEX, waited);
        } catch (Throwable t) {
            failed = true;
            CausticaMod.LOGGER.error("Reflex: sleep failed; Reflex disabled for session", t);
        }
    }

    /** Set a marker of the frame that is being made, on the render thread and before its present. */
    public void marker(VkDevice device, int marker) {
        marker(device, sleepModeSwapchain, marker, nextPresentId());
    }

    /**
     * Say which frame the work in {@code submits} belongs to. The driver paces frames only by submissions that carry
     * this. For the render thread's submissions to the graphics queue; {@code stack} must outlive the submit.
     */
    public void tagSubmission(VkSubmitInfo2.Buffer submits, MemoryStack stack) {
        if (!enabled() || failed || sleepModeSwapchain == 0L) {
            return;
        }
        for (int i = submits.position(); i < submits.limit(); i++) {
            VkSubmitInfo2 submit = submits.get(i);
            submit.pNext(VkLatencySubmissionPresentIdNV.calloc(stack).sType$Default()
                    .pNext(submit.pNext())
                    .presentID(nextPresentId()).address());
        }
    }

    /**
     * Set a latency marker of the frame with the number {@code id}. Any thread. Markers are pure diagnostics for the
     * driver's latency analysis (incl. NVIDIA overlays) — a failure here never disables pacing.
     */
    public void marker(VkDevice device, long swapchain, int marker, long id) {
        if (!enabled() || failed || swapchain == 0L || swapchain != sleepModeSwapchain) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSetLatencyMarkerInfoNV info = VkSetLatencyMarkerInfoNV.calloc(stack).sType$Default()
                    .presentID(id).marker(marker);
            NVLowLatency2.vkSetLatencyMarkerNV(device, swapchain, info);
        } catch (Throwable t) {
            CausticaMod.LOGGER.warn("Reflex: vkSetLatencyMarkerNV({}) threw; ignoring", marker, t);
        }
    }

    private void ensureSemaphore(VkDevice device) {
        if (timelineSemaphore != 0L) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSemaphoreTypeCreateInfo typeInfo = VkSemaphoreTypeCreateInfo.calloc(stack).sType$Default()
                    .semaphoreType(VK12.VK_SEMAPHORE_TYPE_TIMELINE).initialValue(0L);
            VkSemaphoreCreateInfo sci = VkSemaphoreCreateInfo.calloc(stack).sType$Default().pNext(typeInfo);
            LongBuffer p = stack.mallocLong(1);
            if (VK10.vkCreateSemaphore(device, sci, null, p) != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkCreateSemaphore(reflex timeline) failed");
            }
            timelineSemaphore = p.get(0);
        }
    }

    /** Device teardown: destroy the timeline semaphore + reset all per-swapchain/per-session state. */
    public void destroy(VkDevice device) {
        if (timelineSemaphore != 0L) {
            VK10.vkDestroySemaphore(device, timelineSemaphore, null);
            timelineSemaphore = 0L;
        }
        swapchain = 0L;
        sleepModeSwapchain = 0L;
        sleeps = 0L;
        presentCounter = 0L;
        failed = false;
    }
}
