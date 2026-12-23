package dev.comfyfluffy.caustica.rt.accel;

import dev.comfyfluffy.caustica.rt.VulkanDiagnostics;
import org.lwjgl.util.vma.Vma;

/**
 * A VMA-backed Vulkan buffer with a device address (for RT geometry, scratch, SBT, etc.).
 * Created via {@link dev.comfyfluffy.caustica.rt.RtContext#createBuffer}; freed with {@link #destroy()}.
 *
 * <p>An instance can also be a lease on a buffer owned by {@link RtScratchPool}: the same handle and
 * address, and {@link #destroy()} hands the buffer back to the pool instead of freeing it. Every lease is
 * its own object, so a second {@code destroy()} by a holder that already gave it back is a no-op and
 * cannot return the buffer while the next lease is using it.
 */
public final class RtBuffer {
    /**
     * The Vulkan buffer. Whoever uses it instead of the address has to add {@link #start}, which only buffers that were asked
     * for with an alignment have.
     */
    public final long handle;
    public final long allocation;
    public final long deviceAddress;
    /** Host pointer if created host-visible, else 0. */
    public final long mapped;
    /** How far into the Vulkan buffer the part behind {@link #deviceAddress} and {@link #mapped} begins. */
    public final long start;
    /** Allocated capacity in bytes. */
    public final long size;
    /** Original usage flags passed to {@code createBuffer} (pre {@code SHADER_DEVICE_ADDRESS}). */
    public final int usage;
    /** Whether this buffer is host-visible+mapped. */
    public final boolean hostVisible;

    private final long vma;
    private boolean destroyed;
    private final RtScratchPool pool; // non-null for a lease
    private final RtBuffer pooled;    // the pool's buffer a lease borrows

    public RtBuffer(long vma, long handle, long allocation, long deviceAddress, long mapped, long size, int usage,
                    boolean hostVisible, String label) {
        this(vma, handle, allocation, deviceAddress, mapped, 0L, size, usage, hostVisible, label);
    }

    public RtBuffer(long vma, long handle, long allocation, long deviceAddress, long mapped, long start, long size, int usage,
                    boolean hostVisible, String label) {
        this.vma = vma;
        this.handle = handle;
        this.allocation = allocation;
        this.deviceAddress = deviceAddress;
        this.mapped = mapped;
        this.start = start;
        this.size = size;
        this.usage = usage;
        this.hostVisible = hostVisible;
        this.pool = null;
        this.pooled = null;
        VulkanDiagnostics.registerBuffer(deviceAddress, size, handle, label);
    }

    /** A lease on {@code pooled}, named {@code label} in the diagnostics registry while it is out. */
    RtBuffer(RtBuffer pooled, RtScratchPool pool, String label) {
        this.vma = pooled.vma;
        this.handle = pooled.handle;
        this.allocation = pooled.allocation;
        this.deviceAddress = pooled.deviceAddress;
        this.mapped = pooled.mapped;
        this.start = pooled.start;
        this.size = pooled.size;
        this.usage = pooled.usage;
        this.hostVisible = pooled.hostVisible;
        this.pool = pool;
        this.pooled = pooled;
        VulkanDiagnostics.registerBuffer(deviceAddress, size, handle, label);
    }

    /** How far after {@code address} the next multiple of {@code alignment} is, a power of two or 0 for any address. */
    public static long firstAligned(long address, long alignment) {
        return alignment == 0L ? 0L : -address & (alignment - 1L);
    }

    /** True the first time a lease is handed back; the pool calls this under its own lock. */
    boolean returnLease() {
        if (destroyed) {
            return false;
        }
        destroyed = true;
        return true;
    }

    RtBuffer pooledBuffer() {
        return pooled;
    }

    public void destroy() {
        if (pool != null) {
            pool.release(this);
            return;
        }
        if (!destroyed && handle != 0L) {
            VulkanDiagnostics.unregisterBuffer(deviceAddress, handle);
            Vma.vmaDestroyBuffer(vma, handle, allocation);
            destroyed = true;
        }
    }

    /** Flush host writes for non-coherent allocations; VMA treats coherent memory as a no-op. */
    public void flush() {
        flush(0L, size);
    }

    /** Make a device-written byte range visible to host reads (no-op on coherent memory). */
    public void invalidate(long offset, long length) {
        if (!hostVisible) {
            throw new IllegalStateException("Cannot invalidate a non-host-visible buffer");
        }
        if (offset < 0L || length < 0L || offset > size || length > size - offset) {
            throw new IndexOutOfBoundsException("Invalidate range " + offset + ".." + (offset + length)
                    + " exceeds buffer size " + size);
        }
        Vma.vmaInvalidateAllocation(vma, allocation, start + offset, length);
    }

    /** Flush a written byte range; VMA handles non-coherent atom alignment internally. */
    public void flush(long offset, long length) {
        if (!hostVisible) {
            throw new IllegalStateException("Cannot flush a non-host-visible buffer");
        }
        if (offset < 0L || length < 0L || offset > size || length > size - offset) {
            throw new IndexOutOfBoundsException("Flush range " + offset + ".." + (offset + length)
                    + " exceeds buffer size " + size);
        }
        Vma.vmaFlushAllocation(vma, allocation, start + offset, length);
    }
}
