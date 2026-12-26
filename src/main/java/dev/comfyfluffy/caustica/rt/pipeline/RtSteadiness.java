package dev.comfyfluffy.caustica.rt.pipeline;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import java.nio.LongBuffer;
import java.util.Arrays;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import static dev.comfyfluffy.caustica.rt.RtContext.check;

/**
 * How steady the light of the denoised picture is while nothing moves. A denoiser turns the grain of single rays into
 * patches of light that wander slowly, and how much depends on the denoiser and the graphics card's driver, so it can only
 * be measured where it is seen. The F8 performance test does so for each of its rows.
 *
 * <p>Every frame leaves the mean light of each tile of the picture, before exposure, in a buffer the processor reads later.
 */
public final class RtSteadiness {
    /** Edge of a tile in pixels: light_tiles.comp's TILE. */
    static final int TILE = 32;
    /** Frames that are averaged first. What changes faster than that is noise, not light that wanders. */
    static final int BLOCK = 8;
    /** Tiles darker than this are left out. */
    private static final double DARK = 1.0e-5;

    private final RtContext ctx;
    private final int frames;
    private final int width;
    private final int height;
    private final RtBuffer light;
    private final long setLayout;
    private final long pool;
    private final long set;
    private final long layout;
    private final long pipeline;
    private long boundView;

    /** @param frames how many frames there is room for */
    public RtSteadiness(RtContext ctx, RtImage picture, int frames) {
        this.ctx = ctx;
        this.frames = frames;
        this.width = picture.width;
        this.height = picture.height;
        light = ctx.createBuffer(4L * frames * Math.max(1, tiles()), VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, "light tiles");
        VkDevice vk = ctx.vk();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer p = stack.mallocLong(1);
            VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(2, stack);
            bindings.get(0).binding(0).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(1).binding(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            check(VK10.vkCreateDescriptorSetLayout(vk, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                    .pBindings(bindings), null, p), "vkCreateDescriptorSetLayout(light tiles)");
            setLayout = p.get(0);
            pool = RtExposurePipeline.createPool(vk, stack, 1, 1, "light tiles");
            set = RtExposurePipeline.allocateSet(vk, stack, pool, setLayout, "light tiles");
            layout = RtExposurePipeline.createPipelineLayout(vk, stack, setLayout, 4, "light tiles");
            long module = RtExposurePipeline.loadModule(vk, stack, "light_tiles.comp.spv");
            pipeline = RtExposurePipeline.createComputePipeline(vk, stack, layout, module, "light tiles");
            VK10.vkDestroyShaderModule(vk, module, null);
        }
    }

    private int tiles() {
        return (width / TILE) * (height / TILE);
    }

    /** Whether this can take the frames of a picture like that. */
    public boolean fits(RtImage picture) {
        return picture.width == width && picture.height == height
                && (boundView == 0L || boundView == RtImage.identity(picture.view));
    }

    /** Have {@code frame} noted. The picture must be ready for a compute shader to read. */
    public void record(VkCommandBuffer cmd, MemoryStack stack, RtImage picture, int frame) {
        if (frame < 0 || frame >= frames || !fits(picture) || tiles() == 0) {
            return;
        }
        if (boundView == 0L) {
            VkDescriptorImageInfo.Buffer image = VkDescriptorImageInfo.calloc(1, stack);
            image.get(0).imageView(picture.view).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            VkDescriptorBufferInfo.Buffer buffer = VkDescriptorBufferInfo.calloc(1, stack);
            buffer.get(0).buffer(light.handle).offset(0).range(light.size);
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(2, stack);
            writes.get(0).sType$Default().dstSet(set).dstBinding(0).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(image);
            writes.get(1).sType$Default().dstSet(set).dstBinding(1).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(buffer);
            VK10.vkUpdateDescriptorSets(ctx.vk(), writes, null);
            boundView = RtImage.identity(picture.view);
        }
        try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "light tiles")) {
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, layout, 0, stack.longs(set), null);
            VK10.vkCmdPushConstants(cmd, layout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, stack.ints(frame * tiles()));
            VK10.vkCmdDispatch(cmd, (width / TILE + 7) / 8, (height / TILE + 7) / 8, 1);
        }
        VulkanCommandEncoder.memoryBarrier(cmd, stack);
    }

    /** {@link #wander} of the first {@code count} frames noted. The graphics card must be done with them. */
    public double[] read(int count) {
        int used = Math.min(count, frames);
        float[] values = new float[used * tiles()];
        light.invalidate(0L, 4L * values.length);
        MemoryUtil.memFloatBuffer(light.mapped, values.length).get(values);
        return wander(values, used, tiles());
    }

    /**
     * By what share of its own light a tile wanders: in the middle one of all tiles, and what one in ten exceeds. The means
     * of {@value #BLOCK} frames are compared with a straight line through them, because the sun moves on. Null for too few
     * frames or a dark picture.
     *
     * @param values {@code tiles} values per frame
     */
    static double[] wander(float[] values, int frames, int tiles) {
        int blocks = frames / BLOCK;
        if (blocks < 4) {
            return null;
        }
        double[] shares = new double[tiles];
        int count = 0;
        double[] mean = new double[blocks];
        double middle = (blocks - 1) / 2.0;
        for (int tile = 0; tile < tiles; tile++) {
            double all = 0.0, slope = 0.0, spread = 0.0;
            for (int b = 0; b < blocks; b++) {
                mean[b] = 0.0;
                for (int f = 0; f < BLOCK; f++) {
                    mean[b] += values[(b * BLOCK + f) * tiles + tile] / (double) BLOCK;
                }
                all += mean[b] / blocks;
                slope += mean[b] * (b - middle);
                spread += (b - middle) * (b - middle);
            }
            if (!(all > DARK)) {
                continue;
            }
            slope /= spread;
            double squares = 0.0;
            for (int b = 0; b < blocks; b++) {
                double off = mean[b] - all - slope * (b - middle);
                squares += off * off;
            }
            shares[count++] = Math.sqrt(squares / (blocks - 2)) / all;
        }
        if (count == 0) {
            return null;
        }
        double[] sorted = Arrays.copyOf(shares, count);
        Arrays.sort(sorted);
        return new double[] {sorted[count / 2], sorted[Math.min(count - 1, count * 9 / 10)]};
    }

    /** The graphics card must be done with it. */
    public void destroy() {
        VkDevice vk = ctx.vk();
        VK10.vkDestroyPipeline(vk, pipeline, null);
        VK10.vkDestroyPipelineLayout(vk, layout, null);
        VK10.vkDestroyDescriptorPool(vk, pool, null);
        VK10.vkDestroyDescriptorSetLayout(vk, setLayout, null);
        light.destroy();
    }
}
