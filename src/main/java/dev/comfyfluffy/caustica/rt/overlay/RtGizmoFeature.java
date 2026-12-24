package dev.comfyfluffy.caustica.rt.overlay;

import dev.comfyfluffy.caustica.rt.RtComposite;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;
import dev.comfyfluffy.caustica.rt.RtDeviceBringup;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import dev.comfyfluffy.caustica.rt.entity.RtEntities;
import dev.comfyfluffy.caustica.rt.terrain.RtTerrain;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.gizmos.GizmoPrimitives;
import net.minecraft.gizmos.SimpleGizmoCollector.GizmoInstance;
import net.minecraft.gizmos.TextGizmo;
import net.minecraft.util.Util;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;

/**
 * What the game's debug keys draw into the world: hitboxes (F3+B), chunk borders (F3+G) and the like. Vanilla collects
 * these "gizmos" in every frame and its own renderer draws and forgets them; with that one skipped they were neither
 * drawn nor forgotten, so that the list grew for as long as one of the keys was on.
 *
 * <p>Lines and surfaces are drawn like the block outline ({@link RtBlockOutlineFeature}), with its shaders: into a
 * multisampled image, each fragment hidden by what a ray from the camera meets first. Labels and points, which only the
 * developers' own debug views have, are left out.
 */
public final class RtGizmoFeature implements RtOverlayFeature {
    private static final int PUSH_BYTES = 96; // as in block_outline.vert
    private static final float REFERENCE_HEIGHT = 1080f;
    /** Far more than any debug view draws; the vertices of the rest are left out. */
    static final int MAX_VERTICES = 1 << 20;

    private static List<GizmoInstance> shown = List.of();

    /** What to draw in this frame. Render thread. */
    public static void show(List<GizmoInstance> gizmos) {
        shown = gizmos;
    }

    /** All that is drawn with the same settings. */
    record Look(int color, float width, boolean lines, boolean seeThrough) {
    }

    private record Draw(Look look, int firstVertex, int vertexCount) {
    }

    /** Sorts the shapes by {@link Look}; positions relative to an origin near the camera. */
    static final class Shapes implements GizmoPrimitives {
        final Map<Look, FloatArrayList> vertices = new LinkedHashMap<>();
        private final double originX;
        private final double originY;
        private final double originZ;
        private int count;
        boolean seeThrough;

        Shapes(double originX, double originY, double originZ) {
            this.originX = originX;
            this.originY = originY;
            this.originZ = originZ;
        }

        private void add(Look look, Vec3... corners) {
            if (look.color >>> 24 == 0 || count + corners.length > MAX_VERTICES) {
                return;
            }
            count += corners.length;
            FloatArrayList to = vertices.computeIfAbsent(look, k -> new FloatArrayList());
            for (Vec3 corner : corners) {
                to.add((float) (corner.x - originX));
                to.add((float) (corner.y - originY));
                to.add((float) (corner.z - originZ));
            }
        }

        @Override
        public void addPoint(Vec3 at, int color, float size) {
        }

        @Override
        public void addLine(Vec3 from, Vec3 to, int color, float width) {
            add(new Look(color, width, true, seeThrough), from, to);
        }

        @Override
        public void addTriangleFan(Vec3[] corners, int color) {
            Look look = new Look(color, 1f, false, seeThrough);
            for (int i = 2; i < corners.length; i++) {
                add(look, corners[0], corners[i - 1], corners[i]);
            }
        }

        @Override
        public void addQuad(Vec3 a, Vec3 b, Vec3 c, Vec3 d, int color) {
            add(new Look(color, 1f, false, seeThrough), a, b, c, a, c, d);
        }

        @Override
        public void addText(Vec3 at, String text, TextGizmo.Style style) {
        }
    }

    private RtContext ctxRef;
    private RtOverlayPipelines.AccelStructureSet accelSet;
    private RtOverlayPipelines.Pipeline linePipeline;
    private RtOverlayPipelines.Pipeline surfacePipeline;
    private RtOverlayPipelines.StorageImageSet compositeSet;
    private RtOverlayPipelines.Pipeline compositePipeline;
    private RtImage msaaImage;
    private RtImage resolved;

    private final Matrix4f viewProj = new Matrix4f();
    private final List<Draw> draws = new ArrayList<>();
    private RtBuffer vbo;
    private long boundSet;

    @Override
    public boolean prepare(RtContext ctx, RtOverlayFramePool pool, RtGpuExecutor.GraphicsUse graphicsUse,
                           int width, int height) {
        List<GizmoInstance> gizmos = shown;
        shown = List.of();
        RtTerrain terrain = RtTerrain.currentOrNull();
        long tlas = RtComposite.INSTANCE.currentTlasHandle();
        if (gizmos.isEmpty() || terrain == null || tlas == 0L) {
            return false;
        }
        Shapes shapes = new Shapes(terrain.blockX, terrain.blockY, terrain.blockZ);
        long now = Util.getMillis();
        for (GizmoInstance gizmo : gizmos) {
            shapes.seeThrough = gizmo.isAlwaysOnTop();
            gizmo.gizmo().emit(shapes, gizmo.getAlphaMultiplier(now));
        }
        if (shapes.count == 0) {
            return false;
        }
        viewProj.set(RtComposite.INSTANCE.currentViewProjection());
        RtEntities eye = RtEntities.INSTANCE;
        int count = 0;
        for (Map.Entry<Look, FloatArrayList> entry : shapes.vertices.entrySet()) {
            if (entry.getKey().lines) {
                keepInView(entry.getValue(), viewProj, eye.glowCamOffsetX(), eye.glowCamOffsetY(), eye.glowCamOffsetZ());
            }
            count += entry.getValue().size() / 3;
        }
        if (count == 0) {
            return false;
        }
        ensureResources(ctx, width, height);
        long bytes = count * 3L * Float.BYTES;
        vbo = pool.acquireVertex(ctx, bytes, "gizmo vbo");
        draws.clear();
        int first = 0;
        for (Map.Entry<Look, FloatArrayList> entry : shapes.vertices.entrySet()) {
            FloatArrayList data = entry.getValue();
            if (data.isEmpty()) {
                continue;
            }
            MemoryUtil.memFloatBuffer(vbo.mapped + first * 3L * Float.BYTES, data.size())
                    .put(data.elements(), 0, data.size());
            draws.add(new Draw(entry.getKey(), first, data.size() / 3));
            first += data.size() / 3;
        }
        vbo.flush(0L, bytes);
        boundSet = accelSet.bind(ctx, tlas, graphicsUse);
        return true;
    }

    /**
     * Cuts lines (six numbers each) off at the edges of a view a little wider than the picture. A chunk border is
     * hundreds of blocks high; its ends are mostly behind the eyes, and not every driver draws such a line right.
     */
    static void keepInView(FloatArrayList lines, Matrix4fc viewProj, float eyeX, float eyeY, float eyeZ) {
        Vector4f a = new Vector4f();
        Vector4f b = new Vector4f();
        float[] v = lines.elements();
        int kept = 0;
        for (int i = 0; i + 5 < lines.size(); i += 6) {
            float ax = v[i], ay = v[i + 1], az = v[i + 2];
            float dx = v[i + 3] - ax, dy = v[i + 4] - ay, dz = v[i + 5] - az;
            viewProj.transform(a.set(ax - eyeX, ay - eyeY, az - eyeZ, 1f));
            viewProj.transform(b.set(ax + dx - eyeX, ay + dy - eyeY, az + dz - eyeZ, 1f));
            float from = 0f;
            float to = 1f;
            for (int side = 0; side < 5; side++) {
                float da = inside(a, side);
                float db = inside(b, side);
                if (da < 0f && db < 0f) {
                    to = -1f;
                } else if (da < 0f) {
                    from = Math.max(from, da / (da - db));
                } else if (db < 0f) {
                    to = Math.min(to, da / (da - db));
                }
            }
            if (from >= to) {
                continue;
            }
            v[kept++] = ax + dx * from;
            v[kept++] = ay + dy * from;
            v[kept++] = az + dz * from;
            v[kept++] = ax + dx * to;
            v[kept++] = ay + dy * to;
            v[kept++] = az + dz * to;
        }
        lines.size(kept);
    }

    /** How far a point in clip space is on the inner side of one of the view's edges. */
    private static float inside(Vector4f p, int side) {
        return switch (side) {
            case 0 -> p.w - 0.05f;
            case 1 -> 1.5f * p.w - p.x;
            case 2 -> 1.5f * p.w + p.x;
            case 3 -> 1.5f * p.w - p.y;
            default -> 1.5f * p.w + p.y;
        };
    }

    private void ensureResources(RtContext ctx, int width, int height) {
        ctxRef = ctx;
        if (linePipeline == null) {
            accelSet = RtOverlayPipelines.accelStructureSet(ctx, VK10.VK_SHADER_STAGE_FRAGMENT_BIT, "gizmos");
            linePipeline = pipeline(ctx, VK10.VK_PRIMITIVE_TOPOLOGY_LINE_LIST, "gizmo lines");
            surfacePipeline = pipeline(ctx, VK10.VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST, "gizmo surfaces");
            compositeSet = RtOverlayPipelines.storageImageSet(ctx, 1, VK10.VK_SHADER_STAGE_FRAGMENT_BIT, "gizmo composite");
            compositePipeline = new RtOverlayPipelines.Spec("overlay_fullscreen_triangle.vert.spv",
                    "overlay_passthrough_composite.frag.spv")
                    .blend(RtOverlayPipelines.Blend.PREMULTIPLIED_ALPHA)
                    .attachment(RtWorldOverlay.TARGET_FORMAT)
                    .descriptorSetLayout(compositeSet.layout)
                    .build(ctx, "gizmo composite");
        }
        if (msaaImage == null || msaaImage.width != width || msaaImage.height != height) {
            destroyImages();
            msaaImage = ctx.createTransientMsaaColorImage(width, height, RtWorldOverlay.TARGET_FORMAT,
                    RtDeviceBringup.overlayMsaaSamples(), "gizmo msaa " + width + "x" + height);
            resolved = ctx.createStorageImage(width, height, RtWorldOverlay.TARGET_FORMAT,
                    "gizmos resolved " + width + "x" + height, VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT);
        }
        compositeSet.bind(ctx, 0, resolved.view);
    }

    private RtOverlayPipelines.Pipeline pipeline(RtContext ctx, int topology, String label) {
        return new RtOverlayPipelines.Spec("block_outline.vert.spv", "block_outline.frag.spv")
                .vertex(RtOverlayPipelines.VertexFormat.POSITION)
                .topology(topology)
                // Colours are written multiplied by their alpha, so the average of the samples is right as it is.
                .blend(RtOverlayPipelines.Blend.PREMULTIPLIED_ALPHA)
                .attachment(RtWorldOverlay.TARGET_FORMAT)
                .samples(RtDeviceBringup.overlayMsaaSamples())
                .push(PUSH_BYTES, VK10.VK_SHADER_STAGE_VERTEX_BIT | VK10.VK_SHADER_STAGE_FRAGMENT_BIT)
                .descriptorSetLayout(accelSet.layout)
                .build(ctx, label);
    }

    @Override
    public void record(VkCommandBuffer cmd, long targetView, int width, int height) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctxRef, cmd, "gizmos")) {
                RtWorldOverlay.beginMsaaColorRendering(cmd, stack, msaaImage.view, resolved.view, width, height);
                VK10.vkCmdBindVertexBuffers(cmd, 0, stack.longs(vbo.handle), stack.longs(0L));
                RtEntities entities = RtEntities.INSTANCE;
                ByteBuffer push = stack.malloc(PUSH_BYTES);
                viewProj.get(0, push);
                push.putFloat(64, entities.glowCamOffsetX()).putFloat(68, entities.glowCamOffsetY())
                        .putFloat(72, entities.glowCamOffsetZ());
                RtOverlayPipelines.Pipeline bound = null;
                for (Draw draw : draws) {
                    Look look = draw.look;
                    RtOverlayPipelines.Pipeline wanted = look.lines ? linePipeline : surfacePipeline;
                    if (wanted != bound) {
                        bound = wanted;
                        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, bound.handle);
                        VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, bound.layout, 0,
                                stack.longs(boundSet), null);
                    }
                    if (look.lines) {
                        VK10.vkCmdSetLineWidth(cmd, lineWidth(look.width, height));
                    }
                    float alpha = (look.color >>> 24) / 255f;
                    push.putFloat(76, look.seeThrough ? 1f : 0f);
                    push.putFloat(80, (look.color >> 16 & 255) / 255f * alpha)
                            .putFloat(84, (look.color >> 8 & 255) / 255f * alpha)
                            .putFloat(88, (look.color & 255) / 255f * alpha).putFloat(92, alpha);
                    VK10.vkCmdPushConstants(cmd, bound.layout,
                            VK10.VK_SHADER_STAGE_VERTEX_BIT | VK10.VK_SHADER_STAGE_FRAGMENT_BIT, 0, push);
                    VK10.vkCmdDraw(cmd, draw.vertexCount, 1, draw.firstVertex, 0);
                }
                RtWorldOverlay.endRendering(cmd);
            }
            VulkanCommandEncoder.memoryBarrier(cmd, stack);
            try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctxRef, cmd, "gizmo composite")) {
                RtWorldOverlay.beginColorRendering(cmd, stack, targetView, width, height, false);
                VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, compositePipeline.handle);
                VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, compositePipeline.layout, 0,
                        stack.longs(compositeSet.set), null);
                VK10.vkCmdDraw(cmd, 3, 1, 0, 0);
                RtWorldOverlay.endRendering(cmd);
            }
        }
    }

    private static float lineWidth(float width, int height) {
        return RtDeviceBringup.wideLinesEnabled()
                ? Math.max(1f, Math.min(width * (height / REFERENCE_HEIGHT), RtDeviceBringup.maxLineWidth())) : 1f;
    }

    private void destroyImages() {
        if (msaaImage != null) {
            msaaImage.destroy();
            msaaImage = null;
        }
        if (resolved != null) {
            resolved.destroy();
            resolved = null;
        }
    }

    @Override
    public void destroy() {
        shown = List.of();
        if (ctxRef == null) {
            return;
        }
        for (RtOverlayPipelines.Pipeline pipeline : new RtOverlayPipelines.Pipeline[]{
                linePipeline, surfacePipeline, compositePipeline}) {
            if (pipeline != null) {
                pipeline.destroy(ctxRef.vk());
            }
        }
        linePipeline = surfacePipeline = compositePipeline = null;
        if (accelSet != null) {
            accelSet.destroy(ctxRef.vk());
            accelSet = null;
        }
        if (compositeSet != null) {
            compositeSet.destroy(ctxRef.vk());
            compositeSet = null;
        }
        destroyImages();
        ctxRef = null;
    }
}
