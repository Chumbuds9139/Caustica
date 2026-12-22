package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.rt.accel.RtImage;
import dev.comfyfluffy.caustica.rt.pipeline.RtPipeline;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkSamplerCreateInfo;

import java.nio.LongBuffer;

/**
 * {@link RtCloudNoise}'s tables on the GPU, with the sampler {@code clouds.slang} reads them through: linear,
 * because the shader leaves the blending to the texture unit, and repeating like the noise itself. Nothing in
 * them ever changes, so they outlive the pipelines they are bound to.
 */
final class RtCloudNoiseTextures {
    private final VkDevice vk;
    private final RtImage latticeA;
    private final RtImage latticeB;
    private final RtImage volume;
    private final long sampler;

    RtCloudNoiseTextures(RtContext ctx) {
        RtCloudNoise.Tables tables = RtCloudNoise.take();
        this.vk = ctx.vk();
        this.latticeA = lattice(ctx, tables.latticeA(), "cloud lattice table A");
        this.latticeB = lattice(ctx, tables.latticeB(), "cloud lattice table B");
        this.volume = ctx.createTexture(VK10.VK_FORMAT_R8G8_UNORM, RtCloudNoise.VOLUME_XZ, RtCloudNoise.VOLUME_Y,
                RtCloudNoise.VOLUME_XZ, tables.volume(), "cloud shape volume");
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSamplerCreateInfo info = VkSamplerCreateInfo.calloc(stack).sType$Default()
                    .magFilter(VK10.VK_FILTER_LINEAR).minFilter(VK10.VK_FILTER_LINEAR)
                    .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                    .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                    .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT);
            LongBuffer p = stack.mallocLong(1);
            if (VK10.vkCreateSampler(vk, info, null, p) != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkCreateSampler(cloud noise) failed");
            }
            this.sampler = p.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_SAMPLER, sampler, "cloud noise sampler");
        }
    }

    private static RtImage lattice(RtContext ctx, byte[] table, String label) {
        return ctx.createTexture(VK10.VK_FORMAT_R8G8B8A8_UNORM, RtCloudNoise.LATTICE_SIZE,
                RtCloudNoise.LATTICE_SIZE, 1, table, label);
    }

    void bind(RtPipeline pipeline) {
        pipeline.setCloudNoise(latticeA.view, latticeB.view, volume.view, sampler);
    }

    /** The GPU must be done with every pipeline these were bound to. */
    void destroy() {
        VK10.vkDestroySampler(vk, sampler, null);
        latticeA.destroy();
        latticeB.destroy();
        volume.destroy();
    }
}
