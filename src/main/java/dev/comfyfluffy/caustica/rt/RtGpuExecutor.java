package dev.comfyfluffy.caustica.rt;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanQueue;
import dev.comfyfluffy.caustica.rt.accel.RtAccelRegistry;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkCommandBufferSubmitInfo;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreSubmitInfo;
import org.lwjgl.vulkan.VkSemaphoreTypeCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreWaitInfo;
import org.lwjgl.vulkan.VkSubmitInfo2;

import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.lwjgl.vulkan.KHRSynchronization2.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR;
import static org.lwjgl.vulkan.KHRSynchronization2.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR;
import static org.lwjgl.vulkan.KHRSynchronization2.VK_PIPELINE_STAGE_2_RAY_TRACING_SHADER_BIT_KHR;

/**
 * Single-owner asynchronous GPU submission lane on a queue reserved by Caustica at device creation.
 * Minecraft never fetches or submits to this queue index, so the executor can satisfy Vulkan's external
 * queue-synchronization rule without coordinating a host mutex with Blaze3D.
 */
public final class RtGpuExecutor {
    /** What a job is for. The F8 report tells them apart. */
    public enum Work {
        TERRAIN("terrain"),
        DISTANT_TERRAIN("distant terrain"),
        LAMPS("lamp tables");

        final String text;

        Work(String text) {
            this.text = text;
        }
    }

    private static final int MAX_BUILD_BATCH = 32;
    private static final Job STOP = new Job(null, null, null, null, null, null);
    private static final Job WAKE = new Job(null, null, null, null, null, null);
    private static final long TERRAIN_READ_STAGES =
            VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR
                    | VK_PIPELINE_STAGE_2_RAY_TRACING_SHADER_BIT_KHR;

    private final RtContext ctx;
    private final VulkanQueue computeQueue;
    private final long buildTimeline;
    private final long graphicsTimeline;
    private final LinkedBlockingQueue<Job> jobs = new LinkedBlockingQueue<>();
    private final AtomicLong nextBuildValue = new AtomicLong();
    private final AtomicLong pendingPublishWaitValue = new AtomicLong();
    private final AtomicLong nextGraphicsValue = new AtomicLong();
    private final AtomicLong latestGraphicsUseValue = new AtomicLong();
    // Every build value up to this one has finished: completed on the GPU, cancelled before recording, or
    // failed. Advanced per batch, never per job, so a cancelled job cannot overtake an earlier one.
    private final AtomicLong finishedBuildValue = new AtomicLong();
    // Guards the timeline semaphores against being queried from another thread while shutdown destroys them.
    private final Object timelineLock = new Object();
    private boolean timelinesDestroyed;
    private final ArrayList<DestroyJob> destroyJobs = new ArrayList<>();
    private final Object submissionLock = new Object();
    private long submittedBuildValue;
    private final Thread thread;
    private long commandPool;
    /** The time a batch starts at and that each kind of work in it is done at, or 0 where the queue has no clock. */
    private long timerPool;
    private volatile boolean closed;
    private volatile Throwable executorFailure;

    RtGpuExecutor(RtContext ctx) {
        this.ctx = ctx;
        this.computeQueue = ctx.computeQueue();
        this.buildTimeline = createTimeline("RT terrain build timeline");
        this.graphicsTimeline = createTimeline("RT graphics-use timeline");
        createCommandPool();
        createTimerPool();
        RtAccelRegistry.trackGraphics(this::completedGraphicsValue, latestGraphicsUseValue::get);
        this.thread = new Thread(this::run, "Caustica GPU executor");
        this.thread.setDaemon(true);
        this.thread.start();
    }

    /**
     * Enqueue GPU recording. On success, {@code afterSuccess} runs after timeline completion; then
     * {@code finished} receives exactly one terminal success/failure notification on this thread.
     */
    public Build submit(Work work, Consumer<VkCommandBuffer> record, Runnable afterSuccess,
                        BiConsumer<Build, Throwable> finished) {
        return submit(work, () -> false, record, afterSuccess, finished);
    }

    /**
     * Enqueue cancellable GPU recording. Cancellation is sampled immediately before a queued job enters
     * a command-buffer batch; already-recording or submitted work still completes normally.
     */
    public synchronized Build submit(Work work, BooleanSupplier cancelled, Consumer<VkCommandBuffer> record,
                                     Runnable afterSuccess, BiConsumer<Build, Throwable> finished) {
        checkExecutorFailure();
        if (closed) {
            throw new IllegalStateException("RT GPU executor is closed");
        }
        long value = nextBuildValue.incrementAndGet();
        Build build = new Build(value);
        jobs.add(new Job(work, cancelled, record, afterSuccess, finished, build));
        return build;
    }

    /** Mark a build visible to publication; the next graphics frame use waits on it. */
    public void markPublished(Build build) {
        assertRenderThread();
        pendingPublishWaitValue.accumulateAndGet(build.value, Math::max);
    }

    /** Attach published-build waits and reserve the completion token shared by this frame's RT resources. */
    public GraphicsUse beginGraphicsUse(VulkanCommandEncoder encoder) {
        assertRenderThread();
        checkExecutorFailure();
        long waitValue = pendingPublishWaitValue.get();
        if (waitValue != 0L) {
            // vkQueuePresentKHR requires every transitive signal dependency of its binary wait to have
            // already been submitted. A Build is assigned its timeline value when queued on this Java
            // executor, so do not expose that future value to the graphics/present chain prematurely.
            awaitBuildSubmission(waitValue);
            encoder.waitSemaphore(buildTimeline, waitValue, TERRAIN_READ_STAGES);
        }
        return new GraphicsUse(nextGraphicsValue.incrementAndGet());
    }

    /** Signal the frame token after its final terrain, TLAS, entity, and overlay consumer. */
    public void endGraphicsUse(VulkanCommandEncoder encoder, GraphicsUse graphicsUse) {
        assertRenderThread();
        encoder.signalSemaphore(graphicsTimeline, graphicsUse.value, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR);
        latestGraphicsUseValue.accumulateAndGet(graphicsUse.value, Math::max);
        if (hasPendingDestroys()) {
            jobs.offer(WAKE);
        }
    }

    /** Create a waiter that shares one completed-value snapshot across several resource reuse checks. */
    public GraphicsUseWaiter graphicsUseWaiter() {
        assertRenderThread();
        checkExecutorFailure();
        return new GraphicsUseWaiter(queryTimeline(graphicsTimeline));
    }

    /** Latest recorded frame token that can reference currently published RT state. */
    public GraphicsUse latestGraphicsUse() {
        assertRenderThread();
        return new GraphicsUse(latestGraphicsUseValue.get());
    }

    /**
     * The graphics-timeline value the GPU has finished, from any thread. {@link Long#MAX_VALUE} once
     * shutdown has idled the device and destroyed the timeline: everything has finished by then.
     */
    public long completedGraphicsValue() {
        synchronized (timelineLock) {
            return timelinesDestroyed ? Long.MAX_VALUE : queryTimeline(graphicsTimeline);
        }
    }

    /** The newest frame value handed out, including a frame still being recorded. Any thread. */
    public long reservedGraphicsValue() {
        return nextGraphicsValue.get();
    }

    /** The newest build value handed out, including builds still queued. Any thread. */
    public long assignedBuildValue() {
        return nextBuildValue.get();
    }

    /** Every build value up to this one has finished on the GPU or will never run. Any thread. */
    public long finishedBuildValue() {
        return finishedBuildValue.get();
    }

    /** Rethrow a latched executor failure on the calling thread. */
    public void throwIfFailed() {
        checkExecutorFailure();
    }

    /** Destroy an owner once the specified frame token has completed. */
    public void retireAfterGraphics(GraphicsUse lastUse, Runnable destroy) {
        enqueueDestroyAfterGraphicsValue(lastUse.value, destroy);
    }

    /** Destroy a tracked owner once its exact last frame use has completed. */
    public void retireAfterGraphics(TrackedGraphicsUse trackedUse, Runnable destroy) {
        assertRenderThread();
        enqueueDestroyAfterGraphicsValue(trackedUse.value, destroy);
    }

    private void enqueueDestroyAfterGraphicsValue(long lastUseValue, Runnable destroy) {
        checkExecutorFailure();
        synchronized (destroyJobs) {
            destroyJobs.add(new DestroyJob(lastUseValue, destroy));
        }
        jobs.offer(WAKE);
    }

    /** Queue destruction of a completed build result that was never visible to graphics. */
    public void retireUnpublished(Runnable destroy) {
        enqueueDestroyAfterGraphicsValue(0L, destroy);
    }

    public boolean hasPendingDestroys() {
        synchronized (destroyJobs) {
            return !destroyJobs.isEmpty();
        }
    }

    /** Caller has made the device idle; all queued destruction is now unconditionally safe. */
    public void flushDestroysAfterDeviceIdle() {
        Throwable failure = executorFailure;
        synchronized (destroyJobs) {
            for (DestroyJob job : destroyJobs) {
                try {
                    job.destroy.run();
                } catch (Throwable t) {
                    if (failure == null) {
                        failure = t;
                    } else {
                        failure.addSuppressed(t);
                    }
                }
            }
            destroyJobs.clear();
        }
        if (failure != null) {
            throw new IllegalStateException("RT GPU executor failed", failure);
        }
    }

    public synchronized void shutdown() {
        if (closed) {
            return;
        }
        closed = true;
        jobs.add(STOP);
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while stopping RT GPU executor", e);
        }
        // Stop and join first: waiting idle before the executor stops leaves a race where it can
        // submit immediately after vkDeviceWaitIdle returns. The idle wait also makes graphics-side
        // timeline semaphore use complete before those semaphores are destroyed below.
        ctx.waitIdle();
        RtAccelRegistry.trackGraphics(null, null); // idle for good: no destroy below can be early
        Throwable failure = null;
        try {
            flushDestroysAfterDeviceIdle();
        } catch (Throwable t) {
            failure = t;
        }
        VK10.vkDestroyCommandPool(ctx.vk(), commandPool, null);
        commandPool = 0L;
        VK10.vkDestroyQueryPool(ctx.vk(), timerPool, null);
        timerPool = 0L;
        synchronized (timelineLock) {
            timelinesDestroyed = true;
            VK10.vkDestroySemaphore(ctx.vk(), graphicsTimeline, null);
            VK10.vkDestroySemaphore(ctx.vk(), buildTimeline, null);
        }
        if (failure != null) {
            throw new IllegalStateException("RT GPU executor shutdown failed", failure);
        }
    }

    private void run() {
        while (true) {
            Job first;
            try {
                first = jobs.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                failQueuedJobs(e);
                return;
            }
            if (first == STOP) {
                return;
            }
            if (first == WAKE) {
                if (!processDestroyJobsSafely()) {
                    failQueuedJobs(executorFailure);
                    return;
                }
                continue;
            }
            ArrayList<Job> batch = new ArrayList<>(MAX_BUILD_BATCH);
            batch.add(first);
            boolean stopAfterBatch = false;
            while (batch.size() < MAX_BUILD_BATCH) {
                Job next = jobs.poll();
                if (next == null) {
                    break;
                }
                if (next == STOP) {
                    stopAfterBatch = true;
                    break;
                }
                if (next == WAKE) {
                    continue;
                }
                batch.add(next);
            }

            ArrayList<Job> executable = new ArrayList<>(batch.size());
            for (Job job : batch) {
                if (job.cancelled.getAsBoolean()) {
                    finishJob(job, new CancellationException("RT GPU job epoch is stale"));
                } else {
                    executable.add(job);
                }
            }
            if (!executable.isEmpty()) {
                try {
                    execute(executable);
                    for (Job job : executable) {
                        finishJob(job, null);
                    }
                } catch (Throwable t) {
                    for (Job job : executable) {
                        finishJob(job, t);
                    }
                }
            }
            // The queue is FIFO in value order, so the batch's last job holds its largest value.
            finishedBuildValue.accumulateAndGet(batch.get(batch.size() - 1).build.value, Math::max);
            if (!processDestroyJobsSafely()) {
                failQueuedJobs(executorFailure);
                return;
            }
            if (executorFailure != null) {
                failQueuedJobs(executorFailure);
                return;
            }
            if (stopAfterBatch) {
                return;
            }
        }
    }

    private void finishJob(Job job, Throwable failure) {
        if (failure == null) {
            try {
                job.afterSuccess.run();
            } catch (Throwable t) {
                failure = t;
            }
        }
        try {
            job.finished.accept(job.build, failure);
        } catch (Throwable t) {
            if (failure != null) {
                failure.addSuppressed(t);
            }
            latchFailure(t);
        }
    }

    /** Fail every accepted build before the executor thread exits so task ownership always unwinds. */
    private synchronized void failQueuedJobs(Throwable failure) {
        Throwable terminal = failure != null ? failure : new IllegalStateException("RT GPU executor stopped");
        latchFailure(terminal);
        Job job;
        while ((job = jobs.poll()) != null) {
            if (job != STOP && job != WAKE) {
                finishJob(job, terminal);
                finishedBuildValue.accumulateAndGet(job.build.value, Math::max); // never recorded
            }
        }
    }

    private synchronized void latchFailure(Throwable failure) {
        if (executorFailure == null) {
            executorFailure = failure;
        } else if (executorFailure != failure) {
            executorFailure.addSuppressed(failure);
        }
        synchronized (submissionLock) {
            submissionLock.notifyAll();
        }
    }

    private boolean processDestroyJobsSafely() {
        try {
            processDestroyJobs();
            return true;
        } catch (Throwable t) {
            latchFailure(t);
            return false;
        }
    }

    private void checkExecutorFailure() {
        Throwable failure = executorFailure;
        if (failure != null) {
            throw new IllegalStateException("RT GPU executor failed", failure);
        }
    }

    private static void assertRenderThread() {
        RenderSystem.assertOnRenderThread();
    }

    private void processDestroyJobs() {
        if (!hasPendingDestroys()) {
            return;
        }
        long completed = queryTimeline(graphicsTimeline);
        synchronized (destroyJobs) {
            Iterator<DestroyJob> it = destroyJobs.iterator();
            while (it.hasNext()) {
                DestroyJob job = it.next();
                if (job.lastUseValue <= completed) {
                    it.remove();
                    job.destroy.run();
                }
            }
        }
    }

    private void execute(List<Job> batch) {
        VkCommandBuffer cmd = null;
        boolean submitted = false;
        boolean completed = false;
        long signalValue = batch.get(batch.size() - 1).build.value;
        long firstValue = batch.get(0).build.value;
        VulkanDiagnostics.setInFlight("async-compute",
                "recording builds=" + firstValue + ".." + signalValue + " batch=" + batch.size()
                        + " queued=" + jobs.size());
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkCommandBufferAllocateInfo ai = VkCommandBufferAllocateInfo.calloc(stack).sType$Default()
                    .commandPool(commandPool).level(VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1);
            PointerBuffer pCmd = stack.mallocPointer(1);
            RtContext.check(VK10.vkAllocateCommandBuffers(ctx.vk(), ai, pCmd), "vkAllocateCommandBuffers(RT GPU executor)");
            cmd = new VkCommandBuffer(pCmd.get(0), ctx.vk());
            VkCommandBufferBeginInfo bi = VkCommandBufferBeginInfo.calloc(stack).sType$Default()
                    .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            RtContext.check(VK10.vkBeginCommandBuffer(cmd, bi), "vkBeginCommandBuffer(RT GPU executor)");
            if (timerPool != 0L) {
                VK10.vkCmdResetQueryPool(cmd, timerPool, 0, MAX_BUILD_BATCH + 1);
                VK10.vkCmdWriteTimestamp(cmd, VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, timerPool, 0);
            }
            int stretches = 0;
            for (int i = 0; i < batch.size(); i++) {
                batch.get(i).record.accept(cmd);
                if (timerPool != 0L && lastOfItsKind(batch, i)) {
                    VK10.vkCmdWriteTimestamp(cmd, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, timerPool, ++stretches);
                }
            }
            RtContext.check(VK10.vkEndCommandBuffer(cmd), "vkEndCommandBuffer(RT GPU executor)");
            VkCommandBufferSubmitInfo.Buffer command = VkCommandBufferSubmitInfo.calloc(1, stack)
                    .sType$Default().commandBuffer(cmd);
            VkSemaphoreSubmitInfo.Buffer signal = VkSemaphoreSubmitInfo.calloc(1, stack)
                    .sType$Default().semaphore(buildTimeline).value(signalValue)
                    // Jobs also contain pure transfer uploads (for example the device-local light
                    // proposal tables). Signal only after every command in the batch, not merely the
                    // AS-build stage, so a graphics wait cannot overtake such a copy.
                    .stageMask(VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR);
            VkSubmitInfo2.Buffer submit = VkSubmitInfo2.calloc(1, stack).sType$Default()
                    .pCommandBufferInfos(command).pSignalSemaphoreInfos(signal);
            VulkanDiagnostics.noteQueueSubmission(computeQueue.vkQueue(), "Caustica compute queue");
            synchronized (ctx.deviceQueueHostLock()) {
                RtContext.check(org.lwjgl.vulkan.KHRSynchronization2.vkQueueSubmit2KHR(
                        computeQueue.vkQueue(), submit, 0L), "vkQueueSubmit2KHR(RT GPU executor)");
            }
            submitted = true;
            synchronized (submissionLock) {
                submittedBuildValue = Math.max(submittedBuildValue, signalValue);
                submissionLock.notifyAll();
            }
            VulkanDiagnostics.setInFlight("async-compute",
                    "submitted builds=" + firstValue + ".." + signalValue + " batch=" + batch.size());
            waitTimeline(buildTimeline, signalValue);
            completed = true;
            if (timerPool != 0L) {
                LongBuffer times = stack.mallocLong(stretches + 1);
                if (VK10.vkGetQueryPoolResults(ctx.vk(), timerPool, 0, stretches + 1, times, 8L,
                        VK10.VK_QUERY_RESULT_64_BIT) == VK10.VK_SUCCESS) {
                    reportTimes(batch, times, ctx.timestampPeriodNanos());
                }
            }
            VulkanDiagnostics.breadcrumb("async-compute completed buildTimeline=" + signalValue);
        } finally {
            // Never retry a failed host wait while unwinding: propagate its original error. A command
            // buffer is safe to release here only if submission never happened or completion was observed.
            // Otherwise the command pool owns it until shutdown waits the device idle and destroys the pool.
            if (cmd != null && (!submitted || completed)) {
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    VK10.vkFreeCommandBuffers(ctx.vk(), commandPool, stack.pointers(cmd));
                }
            }
            if (!submitted || completed) {
                VulkanDiagnostics.setInFlight("async-compute", null);
            }
        }
    }

    /** Whether the batch goes on with other work, or ends, after its job {@code i}. */
    private static boolean lastOfItsKind(List<Job> batch, int i) {
        return i + 1 == batch.size() || batch.get(i + 1).work != batch.get(i).work;
    }

    private static void reportTimes(List<Job> batch, LongBuffer times, double periodNanos) {
        int stretch = 0;
        int jobs = 0;
        for (int i = 0; i < batch.size(); i++) {
            jobs++;
            if (lastOfItsKind(batch, i)) {
                long ticks = Math.max(0L, times.get(stretch + 1) - times.get(stretch));
                RtSlowFrames.prepared(batch.get(i).work, jobs, (long) (ticks * periodNanos));
                stretch++;
                jobs = 0;
            }
        }
    }

    private long createTimeline(String label) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSemaphoreTypeCreateInfo type = VkSemaphoreTypeCreateInfo.calloc(stack).sType$Default()
                    .semaphoreType(VK12.VK_SEMAPHORE_TYPE_TIMELINE).initialValue(0L);
            VkSemaphoreCreateInfo ci = VkSemaphoreCreateInfo.calloc(stack).sType$Default().pNext(type);
            LongBuffer out = stack.mallocLong(1);
            RtContext.check(VK10.vkCreateSemaphore(ctx.vk(), ci, null, out), "vkCreateSemaphore(" + label + ")");
            long semaphore = out.get(0);
            RtDebugLabels.name(this.ctx, VK10.VK_OBJECT_TYPE_SEMAPHORE, semaphore, label);
            return semaphore;
        }
    }

    private void createTimerPool() {
        if (ctx.timestampPeriodNanos() <= 0.0f) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkQueryPoolCreateInfo info = VkQueryPoolCreateInfo.calloc(stack).sType$Default()
                    .queryType(VK10.VK_QUERY_TYPE_TIMESTAMP).queryCount(MAX_BUILD_BATCH + 1);
            LongBuffer out = stack.mallocLong(1);
            RtContext.check(VK10.vkCreateQueryPool(ctx.vk(), info, null, out), "vkCreateQueryPool(RT GPU executor)");
            timerPool = out.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_QUERY_POOL, timerPool, "RT GPU executor timer");
        }
    }

    private void createCommandPool() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkCommandPoolCreateInfo ci = VkCommandPoolCreateInfo.calloc(stack).sType$Default()
                    .flags(VK10.VK_COMMAND_POOL_CREATE_TRANSIENT_BIT)
                    .queueFamilyIndex(computeQueue.queueFamilyIndex());
            LongBuffer out = stack.mallocLong(1);
            RtContext.check(VK10.vkCreateCommandPool(ctx.vk(), ci, null, out), "vkCreateCommandPool(RT GPU executor)");
            commandPool = out.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_COMMAND_POOL, commandPool, "RT GPU executor command pool");
        }
    }

    private long queryTimeline(long semaphore) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer out = stack.mallocLong(1);
            RtContext.check(VK12.vkGetSemaphoreCounterValue(ctx.vk(), semaphore, out), "vkGetSemaphoreCounterValue");
            return out.get(0);
        }
    }

    private void waitTimeline(long semaphore, long value) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSemaphoreWaitInfo wi = VkSemaphoreWaitInfo.calloc(stack).sType$Default()
                    .semaphoreCount(1)
                    .pSemaphores(stack.longs(semaphore))
                    .pValues(stack.longs(value));
            RtContext.check(VK12.vkWaitSemaphores(ctx.vk(), wi, Long.MAX_VALUE), "vkWaitSemaphores(RT GPU executor)");
        }
    }

    private void awaitBuildSubmission(long value) {
        synchronized (submissionLock) {
            while (submittedBuildValue < value && executorFailure == null) {
                try {
                    submissionLock.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted waiting for RT GPU build submission " + value, e);
                }
            }
        }
        checkExecutorFailure();
    }

    public static final class Build {
        private final long value;

        private Build(long value) {
            this.value = value;
        }

        public long value() {
            return value;
        }
    }

    /** Immutable reservation for one graphics frame's completion on the shared RT graphics timeline. */
    public static final class GraphicsUse {
        private final long value;

        private GraphicsUse(long value) {
            this.value = value;
        }

        /** This frame's value on the graphics timeline; later frames have larger ones. */
        public long value() {
            return value;
        }
    }

    /** Mutable last-use owner embedded in reusable or asynchronously retired GPU resource slots. */
    public static final class TrackedGraphicsUse {
        private long value;

        public void mark(GraphicsUse graphicsUse) {
            assertRenderThread();
            value = Math.max(value, graphicsUse.value);
        }

        /**
         * Forget the last use. For an owner that outlives the RT context it was marked in: the next
         * context counts from zero again, so waiting for the old value would never end.
         */
        public void clear() {
            assertRenderThread();
            value = 0L;
        }
    }

    /**
     * Reuses one timeline query while awaiting several tracked owners. Timeline values are monotonic, so
     * completing a newer value also proves every older value complete.
     */
    public final class GraphicsUseWaiter {
        private long completedValue;

        private GraphicsUseWaiter(long completedValue) {
            this.completedValue = completedValue;
        }

        /** Return true only when this call had to issue a host wait. */
        public boolean await(TrackedGraphicsUse trackedUse) {
            assertRenderThread();
            long requiredValue = trackedUse.value;
            if (requiredValue <= completedValue) {
                return false;
            }
            checkExecutorFailure();
            long started = System.nanoTime();
            waitTimeline(graphicsTimeline, requiredValue);
            RtSlowFrames.INSTANCE.waited(RtSlowFrames.Part.GRAPHICS_CARD, System.nanoTime() - started);
            completedValue = requiredValue;
            return true;
        }
    }

    private record Job(Work work, BooleanSupplier cancelled, Consumer<VkCommandBuffer> record, Runnable afterSuccess,
                       BiConsumer<Build, Throwable> finished, Build build) {
    }

    private record DestroyJob(long lastUseValue, Runnable destroy) {
    }
}
