package dev.comfyfluffy.caustica.rt.accel;

import org.lwjgl.util.vma.Vma;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDevice;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A VMA-backed image + view, created in {@code VK_IMAGE_LAYOUT_GENERAL}. Used for RT output
 * storage images. Created via {@link dev.comfyfluffy.caustica.rt.RtContext#createStorageImage}; freed with {@link #destroy()}.
 */
public final class RtImage {
    private static final AtomicLong CREATED = new AtomicLong();
    /** The images in use, by the handle of their view. */
    private static final ConcurrentHashMap<Long, Long> SERIALS = new ConcurrentHashMap<>();

    public final long image;
    public final long allocation;
    public final long view;
    public final int width;
    public final int height;

    private final long vma;
    private final VkDevice vk;
    private boolean destroyed;

    public RtImage(long vma, VkDevice vk, long image, long allocation, long view, int width, int height) {
        this.vma = vma;
        this.vk = vk;
        this.image = image;
        this.allocation = allocation;
        this.view = view;
        this.width = width;
        this.height = height;
        opened(view);
    }

    /**
     * What to remember of a view in order to tell later whether it is still the same one. The driver hands out
     * the handles of destroyed views again, so a new image can come with the handle of an old one: whoever compared
     * the handles left a descriptor pointing at an image that no longer exists. Views of images that are not
     * Caustica's are known by their handle only.
     */
    public static long identity(long view) {
        Long serial = SERIALS.get(view);
        return serial != null ? Long.MIN_VALUE | serial : view;
    }

    static void opened(long view) {
        if (view != 0L) {
            SERIALS.put(view, CREATED.incrementAndGet());
        }
    }

    static void closed(long view) {
        SERIALS.remove(view);
    }

    public void destroy() {
        if (destroyed) {
            return;
        }
        if (view != 0L) {
            closed(view); // before the handle can be handed out again
            VK10.vkDestroyImageView(vk, view, null);
        }
        if (image != 0L) {
            Vma.vmaDestroyImage(vma, image, allocation);
        }
        destroyed = true;
    }
}
