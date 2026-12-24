package dev.comfyfluffy.caustica.rt.overlay;

import dev.comfyfluffy.caustica.rt.RtComposite;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.entity.RtEntities;
import dev.comfyfluffy.caustica.rt.terrain.RtTerrain;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import java.nio.ByteBuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.WorldBorderRenderState;
import net.minecraft.util.Util;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * The wall of stripes at the world border. Vanilla's extraction says in every frame how strong and in which colour it
 * is to be drawn; the drawing is part of the renderer that is skipped. The pattern is that of vanilla's texture, see
 * {@code world_border.frag}.
 */
final class RtWorldBorderFeature implements RtOverlayFeature {
    private static final int PUSH_BYTES = 100;
    private static final double INSET = 0.01; // vanilla's, off the blocks that end at the border
    private static final double HALF_HEIGHT = 512.0;
    private static final long PERIOD_MILLIS = 3000L;

    private RtContext ctxRef;
    private RtOverlayPipelines.AccelStructureSet accelSet;
    private RtOverlayPipelines.Pipeline pipeline;
    private final Matrix4f viewProj = new Matrix4f();
    private RtBuffer vbo;
    private int vertexCount;
    private long boundSet;
    private int tint;
    private float alpha;

    @Override
    public boolean prepare(RtContext ctx, RtOverlayFramePool pool, RtGpuExecutor.GraphicsUse graphicsUse,
                           int width, int height) {
        Minecraft mc = Minecraft.getInstance();
        var level = mc.gameRenderer.gameRenderState().levelRenderState;
        WorldBorderRenderState border = level.worldBorderRenderState;
        if (border.alpha <= 0.0) {
            return false;
        }
        RtTerrain terrain = RtTerrain.currentOrNull();
        long tlas = RtComposite.INSTANCE.currentTlasHandle();
        Vec3 camera = level.cameraRenderState.pos;
        if (terrain == null || tlas == 0L || camera == null) {
            return false;
        }
        float[] walls = walls(border, camera, mc.options.getEffectiveRenderDistance() * 16.0,
                terrain.blockX, terrain.blockY, terrain.blockZ);
        vertexCount = walls.length / 3;
        if (vertexCount == 0) {
            return false;
        }
        ctxRef = ctx;
        if (pipeline == null) {
            accelSet = RtOverlayPipelines.accelStructureSet(ctx, VK10.VK_SHADER_STAGE_FRAGMENT_BIT, "world border");
            pipeline = new RtOverlayPipelines.Spec("block_outline.vert.spv", "world_border.frag.spv")
                    .vertex(RtOverlayPipelines.VertexFormat.POSITION)
                    .blend(RtOverlayPipelines.Blend.PREMULTIPLIED_ALPHA)
                    .attachment(RtWorldOverlay.TARGET_FORMAT)
                    .push(PUSH_BYTES, VK10.VK_SHADER_STAGE_VERTEX_BIT | VK10.VK_SHADER_STAGE_FRAGMENT_BIT)
                    .descriptorSetLayout(accelSet.layout)
                    .build(ctx, "world border");
        }
        vbo = pool.acquireVertex(ctx, (long) walls.length * Float.BYTES, "world border vbo");
        MemoryUtil.memFloatBuffer(vbo.mapped, walls.length).put(walls);
        vbo.flush(0L, (long) walls.length * Float.BYTES);
        tint = border.tint;
        alpha = (float) border.alpha;
        viewProj.set(RtComposite.INSTANCE.currentViewProjection());
        boundSet = accelSet.bind(ctx, tlas, graphicsUse);
        return true;
    }

    /** Two triangles for each side within {@code reach} of the camera, as far along it as that; relative to an origin. */
    static float[] walls(WorldBorderRenderState border, Vec3 camera, double reach, int originX, int originY, int originZ) {
        double minX = Math.max(camera.x - reach, border.minX) - originX;
        double maxX = Math.min(camera.x + reach, border.maxX) - originX;
        double minZ = Math.max(camera.z - reach, border.minZ) - originZ;
        double maxZ = Math.min(camera.z + reach, border.maxZ) - originZ;
        double low = camera.y - HALF_HEIGHT - originY;
        double high = camera.y + HALF_HEIGHT - originY;
        FloatArrayList out = new FloatArrayList(4 * 18);
        if (maxX > minX) {
            if (Math.abs(camera.z - border.minZ) < reach) {
                double z = border.minZ + INSET - originZ;
                wall(out, minX, z, maxX, z, low, high);
            }
            if (Math.abs(camera.z - border.maxZ) < reach) {
                double z = border.maxZ - INSET - originZ;
                wall(out, minX, z, maxX, z, low, high);
            }
        }
        if (maxZ > minZ) {
            if (Math.abs(camera.x - border.minX) < reach) {
                double x = border.minX + INSET - originX;
                wall(out, x, minZ, x, maxZ, low, high);
            }
            if (Math.abs(camera.x - border.maxX) < reach) {
                double x = border.maxX - INSET - originX;
                wall(out, x, minZ, x, maxZ, low, high);
            }
        }
        return out.toFloatArray();
    }

    private static void wall(FloatArrayList out, double x0, double z0, double x1, double z1, double low, double high) {
        vertex(out, x0, low, z0);
        vertex(out, x1, low, z1);
        vertex(out, x1, high, z1);
        vertex(out, x0, low, z0);
        vertex(out, x1, high, z1);
        vertex(out, x0, high, z0);
    }

    private static void vertex(FloatArrayList out, double x, double y, double z) {
        out.add((float) x);
        out.add((float) y);
        out.add((float) z);
    }

    @Override
    public void record(VkCommandBuffer cmd, long targetView, int width, int height) {
        try (MemoryStack stack = MemoryStack.stackPush();
             RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctxRef, cmd, "world border")) {
            RtWorldOverlay.beginColorRendering(cmd, stack, targetView, width, height, false);
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.handle);
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.layout, 0,
                    stack.longs(boundSet), null);
            VK10.vkCmdBindVertexBuffers(cmd, 0, stack.longs(vbo.handle), stack.longs(0L));
            RtEntities entities = RtEntities.INSTANCE;
            ByteBuffer push = stack.malloc(PUSH_BYTES);
            viewProj.get(0, push);
            push.putFloat(64, entities.glowCamOffsetX()).putFloat(68, entities.glowCamOffsetY())
                    .putFloat(72, entities.glowCamOffsetZ()).putFloat(76, 0f)
                    .putFloat(80, (tint >> 16 & 255) / 255f).putFloat(84, (tint >> 8 & 255) / 255f)
                    .putFloat(88, (tint & 255) / 255f).putFloat(92, alpha)
                    .putFloat(96, Util.getMillis() % PERIOD_MILLIS / (float) PERIOD_MILLIS);
            VK10.vkCmdPushConstants(cmd, pipeline.layout,
                    VK10.VK_SHADER_STAGE_VERTEX_BIT | VK10.VK_SHADER_STAGE_FRAGMENT_BIT, 0, push);
            VK10.vkCmdDraw(cmd, vertexCount, 1, 0, 0);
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
