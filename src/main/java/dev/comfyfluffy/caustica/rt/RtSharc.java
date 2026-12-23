package dev.comfyfluffy.caustica.rt;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.pipeline.RtSharcResolvePipeline;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Host side of the SHaRC light cache (see {@code shaders/world/sharc.slang}, which owns the layout and says how it
 * works): one device-local buffer, whose raw address the path tracer gets through {@code WorldPush.sharcCacheAddr},
 * and the compute pass that turns each frame's sums into the entries' light. NVIDIA distributes SHaRC as shader
 * sources, so there is no native library.
 */
public final class RtSharc {
    /** Single current instance, shared by the renderer and the options UI. */
    public static final RtSharc INSTANCE = new RtSharc();

    /** What the four arrays in {@code sharc.slang} take per slot: key 4, last frame 4, light 16, sums 16. */
    public static final int SLOT_BYTES = 40;
    /** The shader looks for an entry in groups of this many slots ({@code SHARC_BUCKET}). */
    public static final int BUCKET = 4;
    public static final int MIN_ENTRIES = 2048;
    /** Upper capacity bound (1 Mi entries = 40 MiB). */
    public static final int MAX_ENTRIES = 1 << 20;

    private RtBuffer cache;
    private RtSharcResolvePipeline resolve;
    private int entryCount;
    private boolean clearRequested;

    private RtSharc() {
    }

    public boolean enabled() {
        return CausticaConfig.Rt.Sharc.ENABLED.value();
    }

    public int configuredEntryCount() {
        return Math.clamp(CausticaConfig.Rt.Sharc.CACHE_ENTRIES.value(), MIN_ENTRIES, MAX_ENTRIES) / BUCKET * BUCKET;
    }

    /** Create (or resize/clear) the cache buffer for the current config. Called on the render thread. */
    public synchronized void ensure(RtContext ctx) {
        int wanted = configuredEntryCount();
        if (cache != null && entryCount != wanted) {
            rebuild(ctx, wanted);
            return;
        }
        if (cache == null) {
            rebuild(ctx, wanted);
        }
        // An explicit reset is handled by the caller after idling the device, so it is not raced
        // against a trace that may still point at the old contents.
    }

    /**
     * Has the entries take up the light the last trace brought. To be recorded before the next trace, with a barrier
     * between the two; it can share one with other work the trace waits for.
     */
    public synchronized void recordResolve(RtContext ctx, VkCommandBuffer cmd, int frame) {
        if (cache == null) {
            return;
        }
        if (resolve == null) {
            resolve = RtSharcResolvePipeline.create(ctx);
        }
        resolve.dispatch(cmd, cache.deviceAddress, entryCount, frame,
                kept(CausticaConfig.Rt.Sharc.TEMPORAL_BLEND.value()), CausticaConfig.Rt.Sharc.FRAME_LIFETIME.value());
    }

    /** The share of an entry's history that is left after a frame, for a window of {@code 1 / blend} frames. */
    static float kept(float blend) {
        float window = Math.clamp(Math.round(1f / Math.max(blend, 1f / 1024f)), 2, 1024);
        return (window - 1f) / window;
    }

    public synchronized void requestClear() {
        clearRequested = true;
    }

    public synchronized boolean clearRequested() {
        return clearRequested;
    }

    public long address() {
        return cache != null ? cache.deviceAddress : 0L;
    }

    public int entryCount() {
        return cache != null ? entryCount : 0;
    }

    public synchronized void releaseIfDisabled(RtContext ctx) {
        if (!enabled() && cache != null) {
            destroyNow(ctx);
        }
    }

    public synchronized void destroy(RtContext ctx) {
        destroyNow(ctx);
    }

    private void rebuild(RtContext ctx, int wanted) {
        boolean resize = cache != null;
        if (resize) {
            // Wait for any in-flight trace that still points at the old buffer before freeing it.
            ctx.waitIdle();
            cache.destroy();
            logDebug("SHaRC cache buffer resized: new entries={}, total={} MiB", wanted, bytesMiB(wanted));
        } else {
            logDebug("SHaRC cache buffer allocated: entries={}, total={} MiB", wanted, bytesMiB(wanted));
        }
        long bytes = (long) wanted * SLOT_BYTES;
        int usage = VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT;
        cache = ctx.createBuffer(bytes, usage, false, "rt sharc radiance cache");
        entryCount = wanted;
        clearNow(ctx);
    }

    /** Clear the whole cache on the command queue; {@code submitSync} also waits for completion. */
    public synchronized void clearNow(RtContext ctx) {
        if (cache != null) {
            ctx.submitSync(cmd -> {
                VK10.vkCmdFillBuffer(cmd, cache.handle, 0L, cache.size, 0);
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    VulkanCommandEncoder.memoryBarrier(cmd, stack);
                }
            });
        }
        clearRequested = false;
    }

    private void destroyNow(RtContext ctx) {
        if (cache != null) {
            if (ctx != null) {
                ctx.waitIdle();
            }
            cache.destroy();
            cache = null;
            entryCount = 0;
            if (resolve != null) {
                resolve.destroy();
                resolve = null;
            }
            logDebug("SHaRC cache buffer released");
        }
        clearRequested = false;
    }

    private static double bytesMiB(int entries) {
        return (long) entries * SLOT_BYTES / (1024.0 * 1024.0);
    }

    private static void logDebug(String message, Object... args) {
        CausticaMod.LOGGER.info("[SHaRC] " + message, args);
    }
}
