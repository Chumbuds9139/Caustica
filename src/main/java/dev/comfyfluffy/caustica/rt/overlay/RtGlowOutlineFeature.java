package dev.comfyfluffy.caustica.rt.overlay;

import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;

import net.minecraft.util.ARGB;

import dev.comfyfluffy.caustica.rt.RtComposite;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import dev.comfyfluffy.caustica.rt.entity.RtEntities;
import dev.comfyfluffy.caustica.rt.entity.RtGlowShapes;

/**
 * Entity glow (Glowing-effect) outline — full-res, post-upscale, depth-less. Two passes:
 * <ol>
 *   <li>Re-rasterize what glows this frame ({@link RtGlowShapes}, from the CPU-side capture) with a trivial unlit
 *   pipeline into a full-res RGBA8 mask (rgb = the vanilla outline colour, a = coverage) — a mod-owned storage
 *   image. Like vanilla's, the pass leaves out what is a hole in the texture: an item is two square planes, a
 *   helmet a whole box. The camera transform mirrors the one {@code world.rgen} used this frame, so the
 *   silhouette lands pixel-exact on the ray-traced entity.</li>
 *   <li>Sobel-edge that mask and blend the ~2px boundary onto the composite target via fixed-function
 *   alpha blending.</li>
 * </ol>
 * Matches vanilla's silhouette-through-walls look without ever touching a depth buffer. Never makes the
 * entity itself emissive.
 */
final class RtGlowOutlineFeature implements RtOverlayFeature {
    private static final int MASK_PUSH_BYTES = 80; // mat4 curViewProj (0, 64B) + vec3 camOffset (64, padded to 16B)
    private static final int MASK_FORMAT = VK10.VK_FORMAT_R8G8B8A8_UNORM;
    private static final int VERTEX_STRIDE = RtOverlayPipelines.VertexFormat.POSITION_TEX_COLOR.stride;
    private static final int TEXTURES_PER_POOL = 16;

    private record Draw(GpuTextureView texture, int firstVertex, int vertexCount) {
    }

    private RtContext ctx;
    private RtOverlayPipelines.Pipeline maskPipeline;
    private RtOverlayPipelines.Pipeline compositePipeline;
    private RtOverlayPipelines.StorageImageSet compositeSet;
    private RtOverlayPipelines.SampledImageSetPool textureSetPool;
    private final Map<GpuTextureView, Long> textureSets = new IdentityHashMap<>();
    private long sampler;
    private RtImage maskImage;

    // This frame's prepared draw data (valid between prepare() returning true and record()).
    private final Matrix4f viewProj = new Matrix4f();
    private float camOffX, camOffY, camOffZ;
    private RtBuffer vbo;
    private final List<Draw> draws = new ArrayList<>();

    @Override
    public boolean prepare(RtContext ctx, RtOverlayFramePool pool, RtGpuExecutor.GraphicsUse graphicsUse,
                           int width, int height) {
        if (!RtEntities.glowEnabled()) {
            return false;
        }
        RtGlowShapes shapes = RtEntities.INSTANCE.glowShapes();
        if (shapes.isEmpty()) {
            return false;
        }
        ensureResources(ctx, width, height);

        draws.clear();
        int vertices = 0;
        for (Map.Entry<GpuTextureView, RtGlowShapes.Batch> e : shapes.batches()) {
            int count = e.getValue().colors().size();
            draws.add(new Draw(e.getKey(), vertices, count));
            vertices += count;
        }
        long bytes = (long) vertices * VERTEX_STRIDE;
        vbo = pool.acquireVertex(ctx, bytes, "glow vbo");
        ByteBuffer out = MemoryUtil.memByteBuffer(vbo.mapped, Math.toIntExact(bytes)).order(ByteOrder.LITTLE_ENDIAN);
        for (Map.Entry<GpuTextureView, RtGlowShapes.Batch> e : shapes.batches()) {
            float[] v = e.getValue().vertices().elements();
            int count = e.getValue().colors().size();
            for (int i = 0; i < count; i++) {
                int o = i * RtGlowShapes.VERTEX_FLOATS;
                out.putFloat(v[o]).putFloat(v[o + 1]).putFloat(v[o + 2]).putFloat(v[o + 3]).putFloat(v[o + 4]);
                out.putInt(ARGB.toABGR(e.getValue().colors().getInt(i))); // R8G8B8A8_UNORM memory order
            }
        }
        vbo.flush(0L, bytes);

        viewProj.set(RtComposite.INSTANCE.currentViewProjection());
        camOffX = RtEntities.INSTANCE.glowCamOffsetX();
        camOffY = RtEntities.INSTANCE.glowCamOffsetY();
        camOffZ = RtEntities.INSTANCE.glowCamOffsetZ();
        return true;
    }

    private void ensureResources(RtContext ctx, int width, int height) {
        this.ctx = ctx;
        if (maskPipeline == null) {
            textureSetPool = RtOverlayPipelines.sampledImageSetPool(ctx, VK10.VK_SHADER_STAGE_FRAGMENT_BIT,
                    TEXTURES_PER_POOL, "glow mask");
            sampler = RtOverlayPipelines.createNearestClampSampler(ctx, "glow mask");
            maskPipeline = new RtOverlayPipelines.Spec("name_tag.vert.spv", "entity_glow.frag.spv")
                    .vertex(RtOverlayPipelines.VertexFormat.POSITION_TEX_COLOR)
                    .attachment(MASK_FORMAT)
                    .push(MASK_PUSH_BYTES, VK10.VK_SHADER_STAGE_VERTEX_BIT)
                    .descriptorSetLayout(textureSetPool.layout)
                    .build(ctx, "glow mask");
            compositeSet = RtOverlayPipelines.storageImageSet(ctx, 1, VK10.VK_SHADER_STAGE_FRAGMENT_BIT, "glow composite");
            compositePipeline = new RtOverlayPipelines.Spec("overlay_fullscreen_triangle.vert.spv", "entity_glow_composite.frag.spv")
                    .blend(RtOverlayPipelines.Blend.ALPHA)
                    .attachment(RtWorldOverlay.TARGET_FORMAT)
                    .descriptorSetLayout(compositeSet.layout)
                    .build(ctx, "glow composite");
        }
        if (maskImage == null || maskImage.width != width || maskImage.height != height) {
            if (maskImage != null) {
                maskImage.destroy();
            }
            maskImage = ctx.createStorageImage(width, height, MASK_FORMAT,
                    "glow outline mask " + width + "x" + height, VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT);
        }
        compositeSet.bind(ctx, 0, maskImage.view);
        textureSets.keySet().removeIf(GpuTextureView::isClosed);
    }

    @Override
    public void record(VkCommandBuffer cmd, long targetView, int width, int height) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "glow entity mask")) {
                RtWorldOverlay.beginColorRendering(cmd, stack, maskImage.view, width, height, true);
                VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, maskPipeline.handle);
                VK10.vkCmdBindVertexBuffers(cmd, 0, stack.longs(vbo.handle), stack.longs(0L));
                ByteBuffer push = stack.malloc(MASK_PUSH_BYTES);
                viewProj.get(0, push);
                push.putFloat(64, camOffX).putFloat(68, camOffY).putFloat(72, camOffZ).putFloat(76, 0f);
                VK10.vkCmdPushConstants(cmd, maskPipeline.layout, VK10.VK_SHADER_STAGE_VERTEX_BIT, 0, push);
                LongBuffer set = stack.mallocLong(1);
                for (Draw draw : draws) {
                    VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, maskPipeline.layout, 0,
                            set.put(0, textureSets.computeIfAbsent(draw.texture, this::textureSet)), null);
                    VK10.vkCmdDraw(cmd, draw.vertexCount, 1, draw.firstVertex, 0);
                }
                RtWorldOverlay.endRendering(cmd);
            }

            VulkanCommandEncoder.memoryBarrier(cmd, stack); // mask attachment writes visible to the composite's reads

            try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "glow entity composite")) {
                RtWorldOverlay.beginColorRendering(cmd, stack, targetView, width, height, false);
                VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, compositePipeline.handle);
                VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, compositePipeline.layout, 0,
                        stack.longs(compositeSet.set), null);
                VK10.vkCmdDraw(cmd, 3, 1, 0, 0);
                RtWorldOverlay.endRendering(cmd);
            }
        }
    }

    private long textureSet(GpuTextureView texture) {
        return textureSetPool.allocateAndBind(ctx, ((VulkanGpuTextureView) texture).vkImageView(), sampler);
    }

    @Override
    public void destroy() {
        if (ctx == null) {
            return;
        }
        if (maskPipeline != null) {
            maskPipeline.destroy(ctx.vk());
            maskPipeline = null;
        }
        if (compositePipeline != null) {
            compositePipeline.destroy(ctx.vk());
            compositePipeline = null;
        }
        if (compositeSet != null) {
            compositeSet.destroy(ctx.vk());
            compositeSet = null;
        }
        if (textureSetPool != null) {
            textureSetPool.destroy(ctx.vk());
            textureSetPool = null;
        }
        textureSets.clear();
        if (sampler != 0L) {
            VK10.vkDestroySampler(ctx.vk(), sampler, null);
            sampler = 0L;
        }
        if (maskImage != null) {
            maskImage.destroy();
            maskImage = null;
        }
        ctx = null;
    }
}
