package dev.comfyfluffy.caustica.rt.overlay;

import java.nio.ByteBuffer;

import dev.comfyfluffy.caustica.rt.RtComposite;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor;
import dev.comfyfluffy.caustica.rt.entity.RtEntities;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.state.LightmapRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.level.material.FogType;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * What vanilla takes the sight away with: the fog inside lava and powder snow, blindness, the darkness a warden or a
 * sculk shrieker brings with its pulse, and the gloom a wither spreads. It is laid over the finished picture, where
 * the exposure cannot brighten it again. The fog's colour and distances are vanilla's own; the shader is
 * {@code haze.frag}. Has to be the last of the features: names and outlines disappear in it like the rest.
 */
final class RtHazeFeature implements RtOverlayFeature {
    private static final int PUSH_BYTES = 112;
    /** The light, on the scale of vanilla's lightmap, that is taken for what the darkness subtracts from. */
    private static final float USUAL_LIGHT = 0.6f;
    private static final float WITHER_GLOOM = 0.37f; // vanilla's factors are 0.7, 0.6 and 0.6

    private RtContext ctxRef;
    private RtOverlayPipelines.AccelStructureSet accelSet;
    private RtOverlayPipelines.Pipeline pipeline;
    private final Matrix4f inverse = new Matrix4f();
    private long boundSet;
    private FogData fog;
    private boolean foggy;
    private float dim;

    @Override
    public boolean prepare(RtContext ctx, RtOverlayFramePool pool, RtGpuExecutor.GraphicsUse graphicsUse,
                           int width, int height) {
        var state = Minecraft.getInstance().gameRenderer.gameRenderState();
        CameraRenderState camera = state.levelRenderState.cameraRenderState;
        LightmapRenderState light = state.lightmapRenderState;
        fog = camera.fogData;
        foggy = fog != null && blocksSight(camera.fogType, camera.entityRenderState.doesMobEffectBlockSky)
                && fog.environmentalEnd > fog.environmentalStart;
        dim = dim(light.darknessEffectScale, light.bossOverlayWorldDarkening);
        long tlas = RtComposite.INSTANCE.currentTlasHandle();
        if (!foggy && dim <= 0f || tlas == 0L) {
            return false;
        }
        ctxRef = ctx;
        if (pipeline == null) {
            accelSet = RtOverlayPipelines.accelStructureSet(ctx, VK10.VK_SHADER_STAGE_FRAGMENT_BIT, "haze");
            pipeline = new RtOverlayPipelines.Spec("overlay_fullscreen_triangle.vert.spv", "haze.frag.spv")
                    .blend(RtOverlayPipelines.Blend.PREMULTIPLIED_ALPHA)
                    .attachment(RtWorldOverlay.TARGET_FORMAT)
                    .push(PUSH_BYTES, VK10.VK_SHADER_STAGE_FRAGMENT_BIT)
                    .descriptorSetLayout(accelSet.layout)
                    .build(ctx, "haze");
        }
        RtComposite.INSTANCE.currentViewProjection().invert(inverse);
        boundSet = accelSet.bind(ctx, tlas, graphicsUse);
        return true;
    }

    /** Water has its own look in the ray-traced picture, and the open air its own fog. */
    static boolean blocksSight(FogType fogType, boolean mobEffect) {
        return mobEffect || fogType == FogType.LAVA || fogType == FogType.POWDER_SNOW;
    }

    static float dim(float darkness, float witherGloom) {
        float left = (1f - Math.clamp(darkness / USUAL_LIGHT, 0f, 1f)) * (1f - WITHER_GLOOM * Math.clamp(witherGloom, 0f, 1f));
        return 1f - left;
    }

    @Override
    public void record(VkCommandBuffer cmd, long targetView, int width, int height) {
        try (MemoryStack stack = MemoryStack.stackPush();
             RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctxRef, cmd, "haze")) {
            RtWorldOverlay.beginColorRendering(cmd, stack, targetView, width, height, false);
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.handle);
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.layout, 0,
                    stack.longs(boundSet), null);
            RtEntities entities = RtEntities.INSTANCE;
            ByteBuffer push = stack.malloc(PUSH_BYTES);
            inverse.get(0, push);
            push.putFloat(64, entities.glowCamOffsetX()).putFloat(68, entities.glowCamOffsetY())
                    .putFloat(72, entities.glowCamOffsetZ()).putFloat(76, dim)
                    .putFloat(80, foggy ? fog.color.x : 0f).putFloat(84, foggy ? fog.color.y : 0f)
                    .putFloat(88, foggy ? fog.color.z : 0f).putFloat(92, 1f)
                    .putFloat(96, foggy ? fog.environmentalStart : 0f).putFloat(100, foggy ? fog.environmentalEnd : 0f)
                    .putFloat(104, 2f / width).putFloat(108, 2f / height);
            VK10.vkCmdPushConstants(cmd, pipeline.layout, VK10.VK_SHADER_STAGE_FRAGMENT_BIT, 0, push);
            VK10.vkCmdDraw(cmd, 3, 1, 0, 0);
            RtWorldOverlay.endRendering(cmd);
        }
    }

    @Override
    public void destroy() {
        if (ctxRef == null) {
            return;
        }
        if (pipeline != null) {
            pipeline.destroy(ctxRef.vk());
            pipeline = null;
        }
        if (accelSet != null) {
            accelSet.destroy(ctxRef.vk());
            accelSet = null;
        }
        ctxRef = null;
    }
}
