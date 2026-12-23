package dev.comfyfluffy.caustica.rt.pipeline;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.nio.LongBuffer;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;

import static dev.comfyfluffy.caustica.rt.RtContext.check;

/**
 * The descriptor sets of a compute pass that runs several times a frame, on other images each time. From being bound
 * until the graphics card is done with it a set must stay as it is: a pass that rewrites its only set for every run
 * makes all of them work on the images of the last one. Here every run gets a set nothing is using any more.
 */
final class RtDescriptorRing {
    /** The frame being recorded and the one Minecraft lets the graphics card still work on, plus one to be safe. */
    private static final int FRAMES = 3;

    /** The set layout, for the pipeline layout. */
    final long layout;
    private final long pool;
    private final int[] types;
    private final long[] sets;
    private int next;

    private RtDescriptorRing(long layout, long pool, int[] types, long[] sets) {
        this.layout = layout;
        this.pool = pool;
        this.types = types;
        this.sets = sets;
    }

    /**
     * @param runsPerFrame the most runs of the pass in one frame
     * @param types        the descriptor type of each binding: storage image or combined image sampler
     */
    static RtDescriptorRing create(RtContext ctx, String label, int runsPerFrame, int... types) {
        VkDevice vk = ctx.vk();
        int count = runsPerFrame * FRAMES;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(types.length, stack);
            VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(types.length, stack);
            for (int i = 0; i < types.length; i++) {
                bindings.get(i).binding(i).descriptorType(types[i])
                        .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
                sizes.get(i).type(types[i]).descriptorCount(count);
            }
            LongBuffer p = stack.mallocLong(1);
            check(VK10.vkCreateDescriptorSetLayout(vk, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                    .pBindings(bindings), null, p), "vkCreateDescriptorSetLayout(" + label + ")");
            long layout = p.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET_LAYOUT, layout, label + " descriptor set layout");
            check(VK10.vkCreateDescriptorPool(vk, VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
                    .maxSets(count).pPoolSizes(sizes), null, p), "vkCreateDescriptorPool(" + label + ")");
            long pool = p.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_POOL, pool, label + " descriptor pool");

            LongBuffer layouts = stack.mallocLong(count);
            for (int i = 0; i < count; i++) {
                layouts.put(i, layout);
            }
            LongBuffer allocated = stack.mallocLong(count);
            check(VK10.vkAllocateDescriptorSets(vk, VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                    .descriptorPool(pool).pSetLayouts(layouts), allocated), "vkAllocateDescriptorSets(" + label + ")");
            long[] sets = new long[count];
            for (int i = 0; i < count; i++) {
                sets[i] = allocated.get(i);
                RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET, sets[i], label + " descriptor set " + i);
            }
            return new RtDescriptorRing(layout, pool, types.clone(), sets);
        }
    }

    /**
     * The set for the next run, with {@code views[i]} at binding {@code i}. The images are in GENERAL layout.
     *
     * @param sampler for the bindings that need one
     */
    long next(RtContext ctx, long sampler, long... views) {
        long set = sets[next];
        next = (next + 1) % sets.length;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(types.length, stack);
            for (int i = 0; i < types.length; i++) {
                VkDescriptorImageInfo.Buffer image = VkDescriptorImageInfo.calloc(1, stack);
                image.get(0).imageView(views[i]).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                if (types[i] == VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER) {
                    image.get(0).sampler(sampler);
                }
                writes.get(i).sType$Default().dstSet(set).dstBinding(i)
                        .descriptorCount(1).descriptorType(types[i]).pImageInfo(image);
            }
            VK10.vkUpdateDescriptorSets(ctx.vk(), writes, null);
        }
        return set;
    }

    void destroy(RtContext ctx) {
        VK10.vkDestroyDescriptorPool(ctx.vk(), pool, null);
        VK10.vkDestroyDescriptorSetLayout(ctx.vk(), layout, null);
    }
}
