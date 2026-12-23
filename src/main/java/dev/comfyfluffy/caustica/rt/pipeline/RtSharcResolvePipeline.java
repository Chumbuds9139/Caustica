package dev.comfyfluffy.caustica.rt.pipeline;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;

import static dev.comfyfluffy.caustica.rt.RtContext.check;

/** The compute pass of the SHaRC cache ({@code sharc_resolve.comp.slang}). It finds the cache by its device address. */
public final class RtSharcResolvePipeline {
    private static final String MODULE = "/caustica/rt/sharc_resolve.comp.spv";
    /** {@code ResolvePush}: buffer address, slots, frame, kept, lifetime. */
    private static final int PUSH_BYTES = 24;
    private static final int GROUP_SIZE = 64;

    private final RtContext ctx;
    private final long layout;
    private final long pipeline;

    private RtSharcResolvePipeline(RtContext ctx, long layout, long pipeline) {
        this.ctx = ctx;
        this.layout = layout;
        this.pipeline = pipeline;
    }

    public static RtSharcResolvePipeline create(RtContext ctx) {
        VkDevice vk = ctx.vk();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer p = stack.mallocLong(1);
            VkPushConstantRange.Buffer range = VkPushConstantRange.calloc(1, stack)
                    .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(PUSH_BYTES);
            check(VK10.vkCreatePipelineLayout(vk, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pPushConstantRanges(range), null, p), "vkCreatePipelineLayout(sharc resolve)");
            long layout = p.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_PIPELINE_LAYOUT, layout, "sharc resolve pipeline layout");
            long module = loadModule(vk, stack);
            VkComputePipelineCreateInfo.Buffer info = VkComputePipelineCreateInfo.calloc(1, stack);
            info.get(0).sType$Default().layout(layout)
                    .stage(VkPipelineShaderStageCreateInfo.calloc(stack).sType$Default()
                            .stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main")));
            check(VK10.vkCreateComputePipelines(vk, VK10.VK_NULL_HANDLE, info, null, p),
                    "vkCreateComputePipelines(sharc resolve)");
            VK10.vkDestroyShaderModule(vk, module, null);
            long pipeline = p.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_PIPELINE, pipeline, "sharc resolve pipeline");
            return new RtSharcResolvePipeline(ctx, layout, pipeline);
        }
    }

    /**
     * Records the pass over the whole cache at {@code buffer}. What the last trace wrote has to be visible to it, and
     * the caller makes its own writes visible to the next trace.
     */
    public void dispatch(VkCommandBuffer cmd, long buffer, int slots, int frame, float kept, int lifetime) {
        try (MemoryStack stack = MemoryStack.stackPush();
             RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "light cache")) {
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            ByteBuffer push = stack.malloc(PUSH_BYTES);
            push.putLong(0, buffer).putInt(8, slots).putInt(12, frame).putFloat(16, kept).putInt(20, lifetime);
            VK10.vkCmdPushConstants(cmd, layout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
            VK10.vkCmdDispatch(cmd, (slots + GROUP_SIZE - 1) / GROUP_SIZE, 1, 1);
        }
    }

    /** The GPU must be done with the pass. */
    public void destroy() {
        VK10.vkDestroyPipeline(ctx.vk(), pipeline, null);
        VK10.vkDestroyPipelineLayout(ctx.vk(), layout, null);
    }

    private static long loadModule(VkDevice vk, MemoryStack stack) {
        byte[] bytes;
        try (InputStream in = RtSharcResolvePipeline.class.getResourceAsStream(MODULE)) {
            if (in == null) {
                throw new IllegalStateException("missing SPIR-V resource: " + MODULE);
            }
            bytes = in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("failed to read SPIR-V resource: " + MODULE, e);
        }
        ByteBuffer code = MemoryUtil.memAlloc(bytes.length).put(bytes).flip();
        try {
            LongBuffer p = stack.mallocLong(1);
            check(VK10.vkCreateShaderModule(vk, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(code),
                    null, p), "vkCreateShaderModule(sharc resolve)");
            return p.get(0);
        } finally {
            MemoryUtil.memFree(code);
        }
    }
}
