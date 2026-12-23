package dev.comfyfluffy.caustica.rt.pipeline;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;

import static dev.comfyfluffy.caustica.rt.RtContext.check;

/**
 * SDR UI-composite pass for the native frame generation engine: blends the premultiplied vanilla
 * UI overlay over a generated (HUD-less) frame in place. The interpolation only ever sees the
 * HUD-less world; this pass stamps this tick's UI onto every generated frame — identical across
 * the whole group — so screen-fixed content (hotbar, hand, overlays) no longer wobbles. The HDR
 * path reuses {@link RtHdrCompositePipeline} instead (PQ needs the decode-blend-reencode math).
 */
public final class RtFgUiCompositePipeline {
    private static final String SHADER_DIR = "/caustica/rt/";

    private final RtContext ctx;
    private final RtDescriptorRing sets;
    private final long pipelineLayout;
    private final long pipeline;
    private boolean destroyed;

    private RtFgUiCompositePipeline(RtContext ctx, RtDescriptorRing sets, long layout, long pipeline) {
        this.ctx = ctx;
        this.sets = sets;
        this.pipelineLayout = layout;
        this.pipeline = pipeline;
    }

    public static RtFgUiCompositePipeline create(RtContext ctx) {
        VkDevice vk = ctx.vk();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            RtDescriptorRing sets = RtDescriptorRing.create(ctx, "fg ui composite", RtNativeFrameGen.MAX_GENERATED_FRAMES,
                    VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
            LongBuffer p = stack.mallocLong(1);

            VkPipelineLayoutCreateInfo plci = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(stack.longs(sets.layout));
            check(VK10.vkCreatePipelineLayout(vk, plci, null, p), "vkCreatePipelineLayout(fg ui composite)");
            long layout = p.get(0);

            long module = loadModule(vk, stack, "fg_ui_composite.comp.spv");
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_SHADER_MODULE, module, "fg ui composite shader module");
            VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(stack).sType$Default()
                    .stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
            VkComputePipelineCreateInfo.Buffer cpci = VkComputePipelineCreateInfo.calloc(1, stack);
            cpci.get(0).sType$Default().stage(stage).layout(layout);
            LongBuffer pPipeline = stack.mallocLong(1);
            check(VK10.vkCreateComputePipelines(vk, VK10.VK_NULL_HANDLE, cpci, null, pPipeline),
                    "vkCreateComputePipelines(fg_ui_composite.comp.spv)");
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_PIPELINE, pPipeline.get(0), "fg ui composite compute pipeline");
            VK10.vkDestroyShaderModule(vk, module, null);

            return new RtFgUiCompositePipeline(ctx, sets, layout, pPipeline.get(0));
        }
    }

    /** Composite the overlay over one generated frame in place. */
    public void dispatch(VkCommandBuffer cmd, long generatedView, long overlayView, long sampler,
                         int width, int height) {
        try (MemoryStack stack = MemoryStack.stackPush();
             RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "fg ui composite")) {
            long set = sets.next(ctx, sampler, generatedView, overlayView);
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0,
                    stack.longs(set), null);
            VK10.vkCmdDispatch(cmd, (width + 15) / 16, (height + 15) / 16, 1);
        }
    }

    public void destroy() {
        if (destroyed) {
            return;
        }
        destroyed = true;
        VkDevice vk = ctx.vk();
        VK10.vkDestroyPipeline(vk, pipeline, null);
        VK10.vkDestroyPipelineLayout(vk, pipelineLayout, null);
        sets.destroy(ctx);
    }

    private static long loadModule(VkDevice vk, MemoryStack stack, String name) {
        byte[] bytes;
        try (InputStream in = RtFgUiCompositePipeline.class.getResourceAsStream(SHADER_DIR + name)) {
            if (in == null) {
                throw new IllegalStateException("missing SPIR-V resource: " + SHADER_DIR + name);
            }
            bytes = in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("failed to read SPIR-V resource: " + SHADER_DIR + name, e);
        }
        ByteBuffer code = MemoryUtil.memAlloc(bytes.length).put(bytes);
        code.flip();
        try {
            VkShaderModuleCreateInfo smci = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(code);
            LongBuffer pModule = stack.mallocLong(1);
            check(VK10.vkCreateShaderModule(vk, smci, null, pModule), "vkCreateShaderModule(" + name + ")");
            return pModule.get(0);
        } finally {
            MemoryUtil.memFree(code);
        }
    }
}
