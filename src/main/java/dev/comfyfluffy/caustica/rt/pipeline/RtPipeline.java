package dev.comfyfluffy.caustica.rt.pipeline;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBindingFlagsCreateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkRayTracingPipelineCreateInfoKHR;
import org.lwjgl.vulkan.VkRayTracingShaderGroupCreateInfoKHR;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkStridedDeviceAddressRegionKHR;
import org.lwjgl.vulkan.VkWriteDescriptorSet;
import org.lwjgl.vulkan.VkWriteDescriptorSetAccelerationStructureKHR;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.List;

import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;
import dev.comfyfluffy.caustica.rt.RtDeviceBringup;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;

import static dev.comfyfluffy.caustica.rt.RtContext.check;
import static org.lwjgl.vulkan.EXTOpacityMicromap.VK_PIPELINE_CREATE_RAY_TRACING_OPACITY_MICROMAP_BIT_EXT;
import static org.lwjgl.vulkan.KHRDeferredHostOperations.VK_OPERATION_DEFERRED_KHR;
import static org.lwjgl.vulkan.KHRDeferredHostOperations.VK_OPERATION_NOT_DEFERRED_KHR;
import static org.lwjgl.vulkan.KHRDeferredHostOperations.VK_THREAD_IDLE_KHR;
import static org.lwjgl.vulkan.KHRDeferredHostOperations.vkCreateDeferredOperationKHR;
import static org.lwjgl.vulkan.KHRDeferredHostOperations.vkDeferredOperationJoinKHR;
import static org.lwjgl.vulkan.KHRDeferredHostOperations.vkDestroyDeferredOperationKHR;
import static org.lwjgl.vulkan.KHRDeferredHostOperations.vkGetDeferredOperationMaxConcurrencyKHR;
import static org.lwjgl.vulkan.KHRDeferredHostOperations.vkGetDeferredOperationResultKHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET_ACCELERATION_STRUCTURE_KHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.VK_BUFFER_USAGE_SHADER_BINDING_TABLE_BIT_KHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.VK_PIPELINE_BIND_POINT_RAY_TRACING_KHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.VK_RAY_TRACING_SHADER_GROUP_TYPE_GENERAL_KHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.VK_RAY_TRACING_SHADER_GROUP_TYPE_TRIANGLES_HIT_GROUP_KHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.VK_SHADER_STAGE_ANY_HIT_BIT_KHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.VK_SHADER_STAGE_CLOSEST_HIT_BIT_KHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.VK_SHADER_STAGE_MISS_BIT_KHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.VK_SHADER_STAGE_RAYGEN_BIT_KHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.VK_SHADER_UNUSED_KHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.vkCmdTraceRaysKHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.vkCreateRayTracingPipelinesKHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.vkGetRayTracingShaderGroupHandlesKHR;

/**
 * An RT pipeline with an SBT of {raygen + N miss + triangle hit groups} and a descriptor
 * set of {binding 0 = TLAS, binding 1 = storage image}. Built from SPIR-V resources. Update the
 * bindings with {@link #setTlas}/{@link #setStorageImage}, then {@link #trace}. Reusable across
 * the triangle spike and terrain (extend the descriptor layout there as needed). Multiple miss
 * shaders (e.g. a primary sky miss at index 0 plus a shadow/visibility miss at index 1) are
 * supported by passing an array; {@code traceRayEXT}'s {@code missIndex} selects among them.
 */
public final class RtPipeline {
    private static final String SHADER_DIR = "/caustica/rt/";
    private static final String LABEL = "world RT pipeline";
    /** Set 1: entity albedo plus three independently indexed canonical material-page arrays. */
    private static final int BINDLESS_BINDINGS = 4;
    private static final int ENTITY_ALBEDO_BINDING = 0;
    private static final int MATERIAL_SURFACE0_BINDING = 1;
    private static final int MATERIAL_NORMAL_AO_BINDING = 2;
    private static final int MATERIAL_SURFACE1_BINDING = 3;
    /** Textures of the sky, bound behind the extra storage images: the celestials atlas, then three cloud noise tables. */
    private static final int SKY_TEXTURES = 4;
    // A ring of descriptor sets: setTlas waits for the selected slot's exact prior graphics use before
    // rewriting it. Ring depth is only a performance choice that avoids routine host waits.
    private static final int RING = 6;

    private final RtContext ctx;
    private final long descriptorSetLayout;
    private final long descriptorPool;
    private final long[] descriptorSets;
    private final RtGpuExecutor.TrackedGraphicsUse[] descriptorSetUses;
    private int currentSet;
    private final long pipelineLayout;
    private final long pipeline;
    private final RtBuffer sbt;
    private final long sbtStride;
    private final int raygenCount;
    private final int missCount;
    private final int hitGroupCount;
    private final int pushConstantSize;
    private final int pushConstantStages;
    private final int firstExtraBinding;
    // Optional second descriptor set (set 1) holding entity albedo and canonical material-page arrays.
    // Only entity albedo is update-after-bind: its RenderType→slot registry is append-only. Material
    // pages are populated once at the resource-epoch boundary. 0 when created without bindless textures.
    private final long bindlessLayout;
    private final long bindlessPool;
    private final long bindlessSet;
    private final int skyAtlasBinding;
    private boolean destroyed;

    private RtPipeline(RtContext ctx, long dsl, long pool, long[] sets, long layout, long pipeline, RtBuffer sbt, long stride, int raygenCount, int missCount, int hitGroupCount, int pushConstantSize, int pushConstantStages, int firstExtraBinding,
                       long bindlessLayout, long bindlessPool, long bindlessSet, int skyAtlasBinding) {
        this.ctx = ctx;
        this.descriptorSetLayout = dsl;
        this.descriptorPool = pool;
        this.descriptorSets = sets;
        this.descriptorSetUses = new RtGpuExecutor.TrackedGraphicsUse[sets.length];
        for (int i = 0; i < descriptorSetUses.length; i++) {
            descriptorSetUses[i] = new RtGpuExecutor.TrackedGraphicsUse();
        }
        this.currentSet = 0;
        this.pipelineLayout = layout;
        this.pipeline = pipeline;
        this.sbt = sbt;
        this.sbtStride = stride;
        this.raygenCount = raygenCount;
        this.missCount = missCount;
        this.hitGroupCount = hitGroupCount;
        this.pushConstantSize = pushConstantSize;
        this.pushConstantStages = pushConstantStages;
        this.firstExtraBinding = firstExtraBinding;
        this.bindlessLayout = bindlessLayout;
        this.bindlessPool = bindlessPool;
        this.bindlessSet = bindlessSet;
        this.skyAtlasBinding = skyAtlasBinding;
    }

    /**
     * Builds the RT pipeline. {@code rahit} (nullable) adds any-hit-capable triangle hit records. With the
     * world pipeline, the hit SBT region is laid out to match {@link RtAccel}'s terrain bucket/ray-type
     * constants: radiance records first, shadow records second, then entity records. {@code extraStorageImages}
     * adds that many raygen-visible storage images at bindings 3.. (the DLSS-RR guide buffers);
     * write them with {@link #setExtraStorageImage}.
     *
     * <p>{@code rgen} may hold several raygen shaders. They share this pipeline's descriptor set, miss
     * table and hit table; {@link #trace(VkCommandBuffer, int, int, ByteBuffer, int)} picks one per
     * dispatch by index.
     */
    public static RtPipeline create(RtContext ctx, String[] rgen, String[] rmiss, String rchit, String rahit, int pushConstantSize, boolean withBlockAlbedoAtlas, int extraStorageImages, int bindlessTextures, boolean skyAtlas) {
        return create(ctx, rgen, rmiss, rchit, null, rahit, null, pushConstantSize, withBlockAlbedoAtlas,
                extraStorageImages, bindlessTextures, skyAtlas);
    }

    /**
     * As above, with {@code rchitEntity} / {@code rahitEntity} (nullable) as the closest-hit / any-hit
     * shaders of every hit group from
     * {@link RtAccel#SBT_ENTITY_OFFSET} on, the records entity, particle and viewmodel instances use.
     * {@code rchit} then serves only terrain and LOD records. Splitting by record keeps each shader to
     * the branches its instances reach, which lowers register use and raises occupancy without
     * changing what any hit computes.
     */
    public static RtPipeline create(RtContext ctx, String[] rgen, String[] rmiss, String rchit, String rchitEntity,
                                    String rahit, String rahitEntity, int pushConstantSize,
                                    boolean withBlockAlbedoAtlas,
                                    int extraStorageImages, int bindlessTextures, boolean skyAtlas) {
        return create(ctx, new Spec(rgen, rmiss, rchit, rchitEntity, rahit, rahitEntity, pushConstantSize,
                withBlockAlbedoAtlas, extraStorageImages, bindlessTextures, skyAtlas));
    }

    /**
     * Builds the pipeline {@code spec} describes, taking it from {@link RtPipelinePrewarm} when the
     * background compile made exactly this pipeline, and compiling it here otherwise.
     */
    public static RtPipeline create(RtContext ctx, Spec spec) {
        Compiled compiled = RtPipelinePrewarm.take(ctx, spec);
        if (compiled == null) {
            compiled = compile(ctx, spec, false);
        } else {
            compiled.name(ctx);
        }
        return finish(ctx, compiled);
    }

    /**
     * Everything that decides what {@link #compile} builds: two equal specs on one device give the same
     * pipeline, so a pipeline compiled ahead of time is only used for an equal spec.
     */
    public record Spec(List<String> rgen, List<String> rmiss, String rchit, String rchitEntity, String rahit,
                       String rahitEntity, int pushConstantSize, boolean withBlockAlbedoAtlas,
                       int extraStorageImages, int bindlessTextures, boolean skyAtlas, boolean omm) {
        public Spec(String[] rgen, String[] rmiss, String rchit, String rchitEntity, String rahit,
                    String rahitEntity, int pushConstantSize, boolean withBlockAlbedoAtlas,
                    int extraStorageImages, int bindlessTextures, boolean skyAtlas) {
            this(List.of(rgen), List.of(rmiss), rchit, rchitEntity, rahit, rahitEntity, pushConstantSize,
                    withBlockAlbedoAtlas, extraStorageImages, bindlessTextures, skyAtlas,
                    RtDeviceBringup.ommEnabled());
        }
    }

    /**
     * The Vulkan objects {@link #compile} made: layouts, descriptor sets and the pipeline itself, before
     * the shader binding table. Plain handles, so they can be made on one thread and used on another.
     */
    record Compiled(VkDevice vk, Spec spec, long dsl, long pool, long[] sets, long bindlessLayout,
                    long bindlessPool, long bindlessSet, long layout, long pipeline, int groupCount,
                    int raygenCount, int missCount, int hitGroupCount, int pcStages, int firstExtraBinding,
                    int skyBinding) {
        /** Destroys a compile nobody took. */
        void destroy() {
            VK10.vkDestroyPipeline(vk, pipeline, null);
            VK10.vkDestroyPipelineLayout(vk, layout, null);
            VK10.vkDestroyDescriptorPool(vk, pool, null);
            VK10.vkDestroyDescriptorSetLayout(vk, dsl, null);
            if (bindlessPool != 0L) {
                VK10.vkDestroyDescriptorPool(vk, bindlessPool, null);
            }
            if (bindlessLayout != 0L) {
                VK10.vkDestroyDescriptorSetLayout(vk, bindlessLayout, null);
            }
        }

        /** Debug names for a background compile, which leaves its objects unnamed. */
        void name(RtContext ctx) {
            String label = LABEL;
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET_LAYOUT, dsl, label + " descriptor set layout");
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_POOL, pool, label + " descriptor pool");
            for (int i = 0; i < sets.length; i++) {
                RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET, sets[i], label + " descriptor set " + i);
            }
            if (bindlessLayout != 0L) {
                RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET_LAYOUT, bindlessLayout,
                        label + " bindless descriptor set layout");
                RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_POOL, bindlessPool,
                        label + " bindless descriptor pool");
                RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET, bindlessSet,
                        label + " bindless descriptor set");
            }
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_PIPELINE_LAYOUT, layout, label + " pipeline layout");
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_PIPELINE, pipeline, label);
        }
    }

    /**
     * Creates the layouts, descriptor sets and pipeline for {@code spec}. Only device-level Vulkan
     * creation calls, so it is safe off the render thread; {@code background} also leaves the objects
     * unnamed (debug names go through the game's debug wrapper) and leaves a core free for the game.
     */
    static Compiled compile(RtContext ctx, Spec spec, boolean background) {
        String[] rgen = spec.rgen().toArray(String[]::new);
        String[] rmiss = spec.rmiss().toArray(String[]::new);
        String rchit = spec.rchit();
        String rchitEntity = spec.rchitEntity();
        String rahit = spec.rahit();
        String rahitEntity = spec.rahitEntity();
        int pushConstantSize = spec.pushConstantSize();
        boolean withBlockAlbedoAtlas = spec.withBlockAlbedoAtlas();
        int extraStorageImages = spec.extraStorageImages();
        int bindlessTextures = spec.bindlessTextures();
        boolean skyAtlas = spec.skyAtlas();
        RtContext labels = background ? null : ctx;
        VkDevice vk = ctx.vk();
        boolean hasAhit = rahit != null;
        String label = LABEL;
        if (bindlessTextures > 0) {
            long requiredCombinedSamplers = Math.addExact(
                    Math.multiplyExact((long) bindlessTextures, BINDLESS_BINDINGS),
                    (withBlockAlbedoAtlas ? 1L : 0L) + (skyAtlas ? SKY_TEXTURES : 0L));
            long deviceLimit = ctx.updateAfterBindCombinedImageSamplerLimit();
            if (requiredCombinedSamplers > deviceLimit) {
                throw new UnsupportedOperationException("Configured bindless texture capacity " + bindlessTextures
                        + " requires " + requiredCombinedSamplers + " combined image samplers, device limit is "
                        + deviceLimit);
            }
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            int firstExtraBinding = withBlockAlbedoAtlas ? 3 : 2;
            int materialBase = firstExtraBinding + extraStorageImages;
            // Sky rewrite: the vanilla celestials atlas (sun + moon phases), sampled by world.rmiss to
            // draw the sun/moon discs. Canonical material pages live in the bindless set, not set 0.
            // Behind it the noise tables of the volumetric clouds (see setCloudNoise).
            int skyBinding = skyAtlas ? materialBase : -1;
            int skySamplers = skyAtlas ? SKY_TEXTURES : 0;
            int bindingCount = firstExtraBinding + extraStorageImages + skySamplers;
            VkDescriptorSetLayoutBinding.Buffer binds = VkDescriptorSetLayoutBinding.calloc(bindingCount, stack);
            binds.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR)
                    .descriptorCount(1).stageFlags(VK_SHADER_STAGE_RAYGEN_BIT_KHR);
            binds.get(1).binding(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1).stageFlags(VK_SHADER_STAGE_RAYGEN_BIT_KHR);
            if (withBlockAlbedoAtlas) {
                // Raygen too: it tests leaves and entity textures for the shadow rays it follows itself.
                int atlasStages = VK_SHADER_STAGE_CLOSEST_HIT_BIT_KHR
                        | (hasAhit ? VK_SHADER_STAGE_ANY_HIT_BIT_KHR | VK_SHADER_STAGE_RAYGEN_BIT_KHR : 0);
                binds.get(2).binding(2).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                        .descriptorCount(1).stageFlags(atlasStages);
            }
            for (int e = 0; e < extraStorageImages; e++) {
                binds.get(firstExtraBinding + e).binding(firstExtraBinding + e).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                        .descriptorCount(1).stageFlags(VK_SHADER_STAGE_RAYGEN_BIT_KHR);
            }
            if (skyAtlas) {
                binds.get(skyBinding).binding(skyBinding).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                        .descriptorCount(1).stageFlags(VK_SHADER_STAGE_MISS_BIT_KHR);
                for (int b = skyBinding + 1; b < skyBinding + SKY_TEXTURES; b++) {
                    binds.get(b).binding(b).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                            .descriptorCount(1).stageFlags(VK_SHADER_STAGE_RAYGEN_BIT_KHR | VK_SHADER_STAGE_MISS_BIT_KHR);
                }
            }
            VkDescriptorSetLayoutCreateInfo dslci = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(binds);
            LongBuffer p = stack.mallocLong(1);
            check(VK10.vkCreateDescriptorSetLayout(vk, dslci, null, p), "vkCreateDescriptorSetLayout");
            long dsl = p.get(0);
            RtDebugLabels.name(labels, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET_LAYOUT, dsl, label + " descriptor set layout");

            int combinedSamplers = (withBlockAlbedoAtlas ? 1 : 0) + skySamplers;
            int poolSizeCount = 2 + (combinedSamplers > 0 ? 1 : 0);
            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(poolSizeCount, stack);
            poolSizes.get(0).type(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(RING);
            // output image (binding 1) + the extra guide images share the storage-image type.
            poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(RING * (1 + extraStorageImages));
            if (combinedSamplers > 0) {
                poolSizes.get(2).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(RING * combinedSamplers);
            }
            VkDescriptorPoolCreateInfo dpci = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default().maxSets(RING).pPoolSizes(poolSizes);
            check(VK10.vkCreateDescriptorPool(vk, dpci, null, p), "vkCreateDescriptorPool");
            long pool = p.get(0);
            RtDebugLabels.name(labels, VK10.VK_OBJECT_TYPE_DESCRIPTOR_POOL, pool, label + " descriptor pool");
            LongBuffer layouts = stack.mallocLong(RING);
            for (int i = 0; i < RING; i++) {
                layouts.put(i, dsl);
            }
            VkDescriptorSetAllocateInfo dsai = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                    .descriptorPool(pool).pSetLayouts(layouts);
            LongBuffer pSet = stack.mallocLong(RING);
            check(VK10.vkAllocateDescriptorSets(vk, dsai, pSet), "vkAllocateDescriptorSets");
            long[] sets = new long[RING];
            pSet.get(sets);
            for (int i = 0; i < RING; i++) {
                RtDebugLabels.name(labels, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET, sets[i], label + " descriptor set " + i);
            }

            // Optional bindless set (set 1): entity albedo plus canonical material page arrays.
            long bindlessLayout = 0L, bindlessPool = 0L, bindlessSet = 0L;
            if (bindlessTextures > 0) {
                // Entity albedo and canonical material pages have independent index spaces. All arrays
                // use the configured capacity here; material pages occupy compact indices from zero.
                int nb = BINDLESS_BINDINGS;
                VkDescriptorSetLayoutBinding.Buffer bl = VkDescriptorSetLayoutBinding.calloc(nb, stack);
                java.nio.IntBuffer bindFlags = stack.mallocInt(nb);
                for (int b = 0; b < nb; b++) {
                    int stages = VK_SHADER_STAGE_CLOSEST_HIT_BIT_KHR;
                    if (b == ENTITY_ALBEDO_BINDING && hasAhit) {
                        // Raygen for the shadow rays it follows itself.
                        stages |= VK_SHADER_STAGE_ANY_HIT_BIT_KHR | VK_SHADER_STAGE_RAYGEN_BIT_KHR;
                    }
                    bl.get(b).binding(b).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                            .descriptorCount(bindlessTextures).stageFlags(stages);
                    int flags = VK12.VK_DESCRIPTOR_BINDING_PARTIALLY_BOUND_BIT;
                    if (b == ENTITY_ALBEDO_BINDING) flags |= VK12.VK_DESCRIPTOR_BINDING_UPDATE_AFTER_BIND_BIT;
                    bindFlags.put(b, flags);
                }
                VkDescriptorSetLayoutBindingFlagsCreateInfo bf = VkDescriptorSetLayoutBindingFlagsCreateInfo.calloc(stack).sType$Default()
                        .pBindingFlags(bindFlags);
                VkDescriptorSetLayoutCreateInfo bdslci = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                        .pNext(bf.address()).flags(VK12.VK_DESCRIPTOR_SET_LAYOUT_CREATE_UPDATE_AFTER_BIND_POOL_BIT).pBindings(bl);
                check(VK10.vkCreateDescriptorSetLayout(vk, bdslci, null, p), "vkCreateDescriptorSetLayout(bindless)");
                bindlessLayout = p.get(0);
                RtDebugLabels.name(labels, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET_LAYOUT, bindlessLayout, label + " bindless descriptor set layout");
                VkDescriptorPoolSize.Buffer bps = VkDescriptorPoolSize.calloc(1, stack);
                bps.get(0).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(bindlessTextures * nb);
                VkDescriptorPoolCreateInfo bdpci = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
                        .flags(VK12.VK_DESCRIPTOR_POOL_CREATE_UPDATE_AFTER_BIND_BIT).maxSets(1).pPoolSizes(bps);
                check(VK10.vkCreateDescriptorPool(vk, bdpci, null, p), "vkCreateDescriptorPool(bindless)");
                bindlessPool = p.get(0);
                RtDebugLabels.name(labels, VK10.VK_OBJECT_TYPE_DESCRIPTOR_POOL, bindlessPool, label + " bindless descriptor pool");
                VkDescriptorSetAllocateInfo bdsai = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                        .descriptorPool(bindlessPool).pSetLayouts(stack.longs(bindlessLayout));
                LongBuffer bpSet = stack.mallocLong(1);
                check(VK10.vkAllocateDescriptorSets(vk, bdsai, bpSet), "vkAllocateDescriptorSets(bindless)");
                bindlessSet = bpSet.get(0);
                RtDebugLabels.name(labels, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET, bindlessSet, label + " bindless descriptor set");
            }

            VkPipelineLayoutCreateInfo plci = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(bindlessTextures > 0 ? stack.longs(dsl, bindlessLayout) : stack.longs(dsl));
            // Push constants are visible to raygen + closest-hit + miss (+ any-hit when present).
            // vkCmdPushConstants must be called with exactly these stages, so store them for trace().
            // Miss reads pc for the dynamic sky; widening the stage mask is the whole cost — no gotcha #3.
            int pcStages = VK_SHADER_STAGE_RAYGEN_BIT_KHR | VK_SHADER_STAGE_CLOSEST_HIT_BIT_KHR
                    | VK_SHADER_STAGE_MISS_BIT_KHR
                    | (hasAhit ? VK_SHADER_STAGE_ANY_HIT_BIT_KHR : 0);
            if (pushConstantSize > 0) {
                VkPushConstantRange.Buffer pcr = VkPushConstantRange.calloc(1, stack)
                        .stageFlags(pcStages)
                        .offset(0).size(pushConstantSize);
                plci.pPushConstantRanges(pcr);
            }
            check(VK10.vkCreatePipelineLayout(vk, plci, null, p), "vkCreatePipelineLayout");
            long layout = p.get(0);
            RtDebugLabels.name(labels, VK10.VK_OBJECT_TYPE_PIPELINE_LAYOUT, layout, label + " pipeline layout");

            // Stages: one per rgen entry, one miss per rmiss entry, the closest-hit, then (optionally)
            // the any-hit. Groups are N raygen + M miss + the hit records selected by traceRayEXT's SBT
            // offset/stride. Multiple raygens share one pipeline and are selected at dispatch by pointing
            // the raygen SBT region at a different record — that is how the primary/guide pass and the
            // indirect pass coexist without duplicating the hit and miss tables.
            int raygenCount = rgen.length;
            int missCount = rmiss.length;
            int hitGroupCount = hasAhit ? RtAccel.SBT_HIT_GROUP_COUNT : 1;
            int groupCount = raygenCount + missCount + hitGroupCount;
            int hitGroupIdx = raygenCount + missCount;
            int chitStage = raygenCount + missCount;
            int ahitStage = chitStage + 1;
            boolean splitHit = rchitEntity != null && hitGroupCount > RtAccel.SBT_ENTITY_OFFSET;
            boolean splitAnyHit = hasAhit && rahitEntity != null && hitGroupCount > RtAccel.SBT_ENTITY_OFFSET;
            int stageCount = raygenCount + missCount + 1 + (hasAhit ? 1 : 0) + (splitHit ? 1 : 0)
                    + (splitAnyHit ? 1 : 0);
            int entityChitStage = splitHit ? raygenCount + missCount + 1 + (hasAhit ? 1 : 0) : chitStage;
            int entityAhitStage = splitAnyHit ? stageCount - 1 : ahitStage;
            long[] mGen = new long[raygenCount];
            for (int g = 0; g < raygenCount; g++) {
                mGen[g] = loadModule(vk, stack, rgen[g]);
                RtDebugLabels.name(labels, VK10.VK_OBJECT_TYPE_SHADER_MODULE, mGen[g], label + " " + rgen[g]);
            }
            long[] mMiss = new long[missCount];
            for (int m = 0; m < missCount; m++) {
                mMiss[m] = loadModule(vk, stack, rmiss[m]);
                RtDebugLabels.name(labels, VK10.VK_OBJECT_TYPE_SHADER_MODULE, mMiss[m], label + " " + rmiss[m]);
            }
            long mHit = loadModule(vk, stack, rchit);
            RtDebugLabels.name(labels, VK10.VK_OBJECT_TYPE_SHADER_MODULE, mHit, label + " " + rchit);
            long mAhit = hasAhit ? loadModule(vk, stack, rahit) : 0L;
            long mHitEntity = splitHit ? loadModule(vk, stack, rchitEntity) : 0L;
            long mAhitEntity = splitAnyHit ? loadModule(vk, stack, rahitEntity) : 0L;
            if (splitAnyHit) {
                RtDebugLabels.name(labels, VK10.VK_OBJECT_TYPE_SHADER_MODULE, mAhitEntity, label + " " + rahitEntity);
            }
            if (splitHit) {
                RtDebugLabels.name(labels, VK10.VK_OBJECT_TYPE_SHADER_MODULE, mHitEntity, label + " " + rchitEntity);
            }
            if (hasAhit) {
                RtDebugLabels.name(labels, VK10.VK_OBJECT_TYPE_SHADER_MODULE, mAhit, label + " " + rahit);
            }
            ByteBuffer entry = stack.UTF8("main");
            VkPipelineShaderStageCreateInfo.Buffer stages = VkPipelineShaderStageCreateInfo.calloc(stageCount, stack);
            for (int g = 0; g < raygenCount; g++) {
                stages.get(g).sType$Default().stage(VK_SHADER_STAGE_RAYGEN_BIT_KHR).module(mGen[g]).pName(entry);
            }
            for (int m = 0; m < missCount; m++) {
                stages.get(raygenCount + m).sType$Default().stage(VK_SHADER_STAGE_MISS_BIT_KHR).module(mMiss[m]).pName(entry);
            }
            stages.get(chitStage).sType$Default().stage(VK_SHADER_STAGE_CLOSEST_HIT_BIT_KHR).module(mHit).pName(entry);
            if (hasAhit) {
                stages.get(ahitStage).sType$Default().stage(VK_SHADER_STAGE_ANY_HIT_BIT_KHR).module(mAhit).pName(entry);
            }
            if (splitHit) {
                stages.get(entityChitStage).sType$Default().stage(VK_SHADER_STAGE_CLOSEST_HIT_BIT_KHR)
                        .module(mHitEntity).pName(entry);
            }
            if (splitAnyHit) {
                stages.get(entityAhitStage).sType$Default().stage(VK_SHADER_STAGE_ANY_HIT_BIT_KHR)
                        .module(mAhitEntity).pName(entry);
            }

            VkRayTracingShaderGroupCreateInfoKHR.Buffer groups = VkRayTracingShaderGroupCreateInfoKHR.calloc(groupCount, stack);
            for (int g = 0; g < raygenCount; g++) {
                groups.get(g).sType$Default().type(VK_RAY_TRACING_SHADER_GROUP_TYPE_GENERAL_KHR)
                        .generalShader(g).closestHitShader(VK_SHADER_UNUSED_KHR).anyHitShader(VK_SHADER_UNUSED_KHR).intersectionShader(VK_SHADER_UNUSED_KHR);
            }
            for (int m = 0; m < missCount; m++) {
                groups.get(raygenCount + m).sType$Default().type(VK_RAY_TRACING_SHADER_GROUP_TYPE_GENERAL_KHR)
                        .generalShader(raygenCount + m).closestHitShader(VK_SHADER_UNUSED_KHR).anyHitShader(VK_SHADER_UNUSED_KHR).intersectionShader(VK_SHADER_UNUSED_KHR);
            }
            for (int h = 0; h < hitGroupCount; h++) {
                groups.get(hitGroupIdx + h).sType$Default().type(VK_RAY_TRACING_SHADER_GROUP_TYPE_TRIANGLES_HIT_GROUP_KHR)
                        .generalShader(VK_SHADER_UNUSED_KHR)
                        .closestHitShader(h >= RtAccel.SBT_ENTITY_OFFSET ? entityChitStage : chitStage)
                        .anyHitShader(hasAhit && hitGroupUsesAnyHit(h)
                                ? (h >= RtAccel.SBT_ENTITY_OFFSET ? entityAhitStage : ahitStage)
                                : VK_SHADER_UNUSED_KHR)
                        .intersectionShader(VK_SHADER_UNUSED_KHR);
            }

            VkRayTracingPipelineCreateInfoKHR.Buffer rtpci = VkRayTracingPipelineCreateInfoKHR.calloc(1, stack);
            // Depth 1: secondary shadow/visibility rays are issued sequentially from raygen (not
            // nested in closest-hit), so each traceRayEXT is depth 1 — no recursion budget needed.
            rtpci.get(0).sType$Default().pStages(stages).pGroups(groups).maxPipelineRayRecursionDepth(1).layout(layout);
            if (spec.omm()) {
                rtpci.get(0).flags(VK_PIPELINE_CREATE_RAY_TRACING_OPACITY_MICROMAP_BIT_EXT);
            }
            LongBuffer pPipeline = stack.mallocLong(1);
            createRayTracingPipeline(vk, rtpci, pPipeline, background ? label + " (title screen)" : label,
                    background);
            long pipeline = pPipeline.get(0);
            RtDebugLabels.name(labels, VK10.VK_OBJECT_TYPE_PIPELINE, pipeline, label);

            for (int g = 0; g < raygenCount; g++) {
                VK10.vkDestroyShaderModule(vk, mGen[g], null);
            }
            for (int m = 0; m < missCount; m++) {
                VK10.vkDestroyShaderModule(vk, mMiss[m], null);
            }
            VK10.vkDestroyShaderModule(vk, mHit, null);
            if (hasAhit) {
                VK10.vkDestroyShaderModule(vk, mAhit, null);
            }
            if (mHitEntity != 0L) {
                VK10.vkDestroyShaderModule(vk, mHitEntity, null);
            }
            if (mAhitEntity != 0L) {
                VK10.vkDestroyShaderModule(vk, mAhitEntity, null);
            }

            return new Compiled(vk, spec, dsl, pool, sets, bindlessLayout, bindlessPool, bindlessSet, layout,
                    pipeline, groupCount, raygenCount, missCount, hitGroupCount, pcStages, firstExtraBinding,
                    skyBinding);
        }
    }

    /** Builds the shader binding table for a compiled pipeline and wraps it. Render thread. */
    private static RtPipeline finish(RtContext ctx, Compiled compiled) {
        VkDevice vk = compiled.vk();
        String label = LABEL;
        long pipeline = compiled.pipeline();
        int groupCount = compiled.groupCount();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            // SBT: one record per group. Over-align the stride so every region start is base-aligned and
            // every individual record satisfies shaderGroupHandleAlignment.
            int handleSize = ctx.shaderGroupHandleSize();
            ByteBuffer handles = stack.malloc(groupCount * handleSize);
            check(vkGetRayTracingShaderGroupHandlesKHR(vk, pipeline, 0, groupCount, handles), "vkGetRayTracingShaderGroupHandlesKHR");
            long stride = align(handleSize,
                    Math.max(ctx.shaderGroupBaseAlignment(), ctx.shaderGroupHandleAlignment()));
            if (stride > Integer.toUnsignedLong(ctx.maxShaderGroupStride())) {
                throw new UnsupportedOperationException("SBT stride " + stride + " exceeds maxShaderGroupStride "
                        + Integer.toUnsignedLong(ctx.maxShaderGroupStride()));
            }
            RtBuffer sbt = ctx.createAlignedTableBuffer(stride * groupCount,
                    VK_BUFFER_USAGE_SHADER_BINDING_TABLE_BIT_KHR,
                    label + " shader binding table", ctx.shaderGroupBaseAlignment());
            for (int g = 0; g < groupCount; g++) {
                MemoryUtil.memCopy(MemoryUtil.memAddress(handles) + (long) g * handleSize, sbt.mapped + g * stride, handleSize);
            }
            sbt.flush();
            return new RtPipeline(ctx, compiled.dsl(), compiled.pool(), compiled.sets(), compiled.layout(), pipeline,
                    sbt, stride, compiled.raygenCount(), compiled.missCount(), compiled.hitGroupCount(),
                    compiled.spec().pushConstantSize(), compiled.pcStages(), compiled.firstExtraBinding(),
                    compiled.bindlessLayout(), compiled.bindlessPool(), compiled.bindlessSet(),
                    compiled.skyBinding());
        }
    }

    private static boolean hitGroupUsesAnyHit(int relativeHitGroup) {
        if (relativeHitGroup < RtAccel.SBT_ENTITY_OFFSET) {
            int rayType = relativeHitGroup / RtAccel.TERRAIN_BUCKETS;
            int bucket = relativeHitGroup % RtAccel.TERRAIN_BUCKETS;
            if (rayType == RtAccel.SBT_RAY_RADIANCE) {
                return bucket == RtAccel.BUCKET_CUTOUT
                        // Voxy/DH water must run any-hit on radiance rays as well: that shader owns the
                        // exact per-section hand-off mask which removes the LOD proxy once real RT
                        // terrain is published. Loaded-chunk water simply falls through unchanged.
                        || bucket == RtAccel.BUCKET_WATER;
            }
            return bucket != RtAccel.BUCKET_SOLID;
        }
        int entityBucket = (relativeHitGroup - RtAccel.SBT_ENTITY_OFFSET) % RtAccel.TERRAIN_BUCKETS;
        return entityBucket == RtAccel.ENTITY_BUCKET_ANY_HIT;
    }

    /** Bind a new TLAS after the selected descriptor slot's exact prior graphics use completes. */
    public void setTlas(long tlas, RtGpuExecutor.GraphicsUse graphicsUse,
                        RtGpuExecutor.GraphicsUseWaiter graphicsUseWaiter) {
        currentSet = (currentSet + 1) % RING;
        RtGpuExecutor.TrackedGraphicsUse slotUse = descriptorSetUses[currentSet];
        graphicsUseWaiter.await(slotUse);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkWriteDescriptorSetAccelerationStructureKHR asWrite = VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET_ACCELERATION_STRUCTURE_KHR).pAccelerationStructures(stack.longs(tlas));
            VkWriteDescriptorSet.Buffer write = VkWriteDescriptorSet.calloc(1, stack);
            write.get(0).sType$Default().pNext(asWrite.address()).dstSet(descriptorSets[currentSet]).dstBinding(0)
                    .descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR);
            VK10.vkUpdateDescriptorSets(ctx.vk(), write, null);
        }
        slotUse.mark(graphicsUse);
    }

    /** Write the storage image into every ring slot (set once at init / on resize, when idle). */
    public void setStorageImage(long imageView) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorImageInfo.Buffer imgInfo = VkDescriptorImageInfo.calloc(1, stack);
            imgInfo.get(0).imageView(imageView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            VkWriteDescriptorSet.Buffer write = VkWriteDescriptorSet.calloc(RING, stack);
            for (int i = 0; i < RING; i++) {
                write.get(i).sType$Default().dstSet(descriptorSets[i]).dstBinding(1)
                        .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(imgInfo);
            }
            VK10.vkUpdateDescriptorSets(ctx.vk(), write, null);
        }
    }

    /** Write an extra storage image (DLSS-RR guide buffer) into binding {@code firstExtraBinding + slot} across every ring slot. */
    public void setExtraStorageImage(int slot, long imageView) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorImageInfo.Buffer imgInfo = VkDescriptorImageInfo.calloc(1, stack);
            imgInfo.get(0).imageView(imageView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            VkWriteDescriptorSet.Buffer write = VkWriteDescriptorSet.calloc(RING, stack);
            for (int i = 0; i < RING; i++) {
                write.get(i).sType$Default().dstSet(descriptorSets[i]).dstBinding(firstExtraBinding + slot)
                        .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(imgInfo);
            }
            VK10.vkUpdateDescriptorSets(ctx.vk(), write, null);
        }
    }

    /** Bind the block albedo atlas into every ring slot. */
    public void setBlockAlbedoAtlas(long imageView, long sampler) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorImageInfo.Buffer info = VkDescriptorImageInfo.calloc(1, stack);
            info.get(0).sampler(sampler).imageView(imageView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            VkWriteDescriptorSet.Buffer write = VkWriteDescriptorSet.calloc(RING, stack);
            for (int i = 0; i < RING; i++) {
                write.get(i).sType$Default().dstSet(descriptorSets[i]).dstBinding(2)
                        .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(info);
            }
            VK10.vkUpdateDescriptorSets(ctx.vk(), write, null);
        }
    }

    /** Bind the vanilla celestials atlas (sun + moon phases), sampled by world.rmiss for the discs. */
    public void setSkyAtlas(long imageView, long sampler) {
        writeAtlasBinding(skyAtlasBinding, imageView, sampler);
    }

    /**
     * Bind the noise tables of the volumetric clouds, in the order clouds.slang declares them: world.rmiss
     * draws the clouds of the sky with them, world.rgen those in front of terrain and their shadows.
     */
    public void setCloudNoise(long latticeA, long latticeB, long volume, long sampler) {
        if (skyAtlasBinding >= 0) {
            writeAtlasBinding(skyAtlasBinding + 1, latticeA, sampler);
            writeAtlasBinding(skyAtlasBinding + 2, latticeB, sampler);
            writeAtlasBinding(skyAtlasBinding + 3, volume, sampler);
        }
    }

    public boolean hasSkyAtlas() {
        return skyAtlasBinding >= 0;
    }

    private void writeAtlasBinding(int binding, long imageView, long sampler) {
        if (binding < 0) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorImageInfo.Buffer info = VkDescriptorImageInfo.calloc(1, stack);
            info.get(0).sampler(sampler).imageView(imageView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            VkWriteDescriptorSet.Buffer write = VkWriteDescriptorSet.calloc(RING, stack);
            for (int i = 0; i < RING; i++) {
                write.get(i).sType$Default().dstSet(descriptorSets[i]).dstBinding(binding)
                        .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(info);
            }
            VK10.vkUpdateDescriptorSets(ctx.vk(), write, null);
        }
    }

    /** Append or initialize one entity-albedo slot. Existing slots never change while frames are in flight. */
    public void setEntityAlbedoTexture(int slot, long imageView, long sampler) {
        setBindlessTexture(ENTITY_ALBEDO_BINDING, slot, imageView, sampler);
    }

    /** Point entity-albedo slots [0, count) at one image in a single descriptor update. */
    public void fillEntityAlbedoTextures(int count, long imageView, long sampler) {
        if (bindlessSet == 0L || count <= 0) {
            return;
        }
        // Heap, not the thread stack: the capacity is user-configurable and can exceed the stack's size.
        try (MemoryStack stack = MemoryStack.stackPush();
             VkDescriptorImageInfo.Buffer info = VkDescriptorImageInfo.calloc(count)) {
            for (int i = 0; i < count; i++) {
                info.get(i).sampler(sampler).imageView(imageView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            }
            VkWriteDescriptorSet.Buffer write = VkWriteDescriptorSet.calloc(1, stack);
            write.get(0).sType$Default().dstSet(bindlessSet).dstBinding(ENTITY_ALBEDO_BINDING).dstArrayElement(0)
                    .descriptorCount(count).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(info);
            VK10.vkUpdateDescriptorSets(ctx.vk(), write, null);
        }
    }

    /** Bind one compact canonical page bundle at a resource-epoch boundary. */
    public void setMaterialPage(int page, long surface0View, long normalAoView, long surface1View,
                                long sampler) {
        setBindlessTexture(MATERIAL_SURFACE0_BINDING, page, surface0View, sampler);
        setBindlessTexture(MATERIAL_NORMAL_AO_BINDING, page, normalAoView, sampler);
        setBindlessTexture(MATERIAL_SURFACE1_BINDING, page, surface1View, sampler);
    }

    private void setBindlessTexture(int binding, int slot, long imageView, long sampler) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorImageInfo.Buffer info = VkDescriptorImageInfo.calloc(1, stack);
            info.get(0).sampler(sampler).imageView(imageView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            VkWriteDescriptorSet.Buffer write = VkWriteDescriptorSet.calloc(1, stack);
            write.get(0).sType$Default().dstSet(bindlessSet).dstBinding(binding).dstArrayElement(slot)
                    .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(info);
            VK10.vkUpdateDescriptorSets(ctx.vk(), write, null);
        }
    }

    /** True if this pipeline was created with a bindless entity-texture set. */
    public boolean hasBindless() {
        return bindlessSet != 0L;
    }

    public void trace(VkCommandBuffer cmd, int width, int height) {
        trace(cmd, width, height, null, 0);
    }

    public void trace(VkCommandBuffer cmd, int width, int height, java.nio.ByteBuffer pushConstants) {
        trace(cmd, width, height, pushConstants, 0);
    }

    /**
     * Record bind (+ optional raygen push constants) + trace into the given command buffer.
     * {@code raygenIndex} selects which raygen record of the SBT this dispatch launches; the miss and
     * hit regions are shared, so passes over the same scene differ only in this index.
     */
    public void trace(VkCommandBuffer cmd, int width, int height, java.nio.ByteBuffer pushConstants, int raygenIndex) {
        if (raygenIndex < 0 || raygenIndex >= raygenCount) {
            throw new IllegalArgumentException("raygen index " + raygenIndex + " out of range [0, " + raygenCount + ")");
        }
        try (MemoryStack stack = MemoryStack.stackPush(); RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "trace rays (raygen " + raygenIndex + ")")) {
            VK10.vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_RAY_TRACING_KHR, pipeline);
            java.nio.LongBuffer boundSets = bindlessSet != 0L
                    ? stack.longs(descriptorSets[currentSet], bindlessSet)
                    : stack.longs(descriptorSets[currentSet]);
            VK10.vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_RAY_TRACING_KHR, pipelineLayout, 0, boundSets, null);
            if (pushConstants != null && pushConstantSize > 0) {
                VK10.vkCmdPushConstants(cmd, pipelineLayout, pushConstantStages, 0, pushConstants);
            }
            // The raygen region must name exactly one record (size == stride), so selecting a pass is a
            // matter of which record it points at.
            VkStridedDeviceAddressRegionKHR raygen = VkStridedDeviceAddressRegionKHR.calloc(stack)
                    .deviceAddress(sbt.deviceAddress + (long) raygenIndex * sbtStride).stride(sbtStride).size(sbtStride);
            VkStridedDeviceAddressRegionKHR miss = VkStridedDeviceAddressRegionKHR.calloc(stack)
                    .deviceAddress(sbt.deviceAddress + (long) raygenCount * sbtStride).stride(sbtStride).size((long) missCount * sbtStride);
            VkStridedDeviceAddressRegionKHR hit = VkStridedDeviceAddressRegionKHR.calloc(stack)
                    .deviceAddress(sbt.deviceAddress + (long) (raygenCount + missCount) * sbtStride).stride(sbtStride).size((long) hitGroupCount * sbtStride);
            VkStridedDeviceAddressRegionKHR callable = VkStridedDeviceAddressRegionKHR.calloc(stack);
            vkCmdTraceRaysKHR(cmd, raygen, miss, hit, callable, width, height, 1);
        }
    }

    public void destroy() {
        if (destroyed) {
            return;
        }
        VkDevice vk = ctx.vk();
        sbt.destroy();
        VK10.vkDestroyPipeline(vk, pipeline, null);
        VK10.vkDestroyPipelineLayout(vk, pipelineLayout, null);
        VK10.vkDestroyDescriptorPool(vk, descriptorPool, null);
        VK10.vkDestroyDescriptorSetLayout(vk, descriptorSetLayout, null);
        if (bindlessPool != 0L) {
            VK10.vkDestroyDescriptorPool(vk, bindlessPool, null);
        }
        if (bindlessLayout != 0L) {
            VK10.vkDestroyDescriptorSetLayout(vk, bindlessLayout, null);
        }
        destroyed = true;
    }

    private static long align(long v, long a) {
        return (v + a - 1) & ~(a - 1);
    }

    private static long loadModule(VkDevice vk, MemoryStack stack, String name) {
        byte[] bytes;
        try (InputStream in = RtPipeline.class.getResourceAsStream(SHADER_DIR + name)) {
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
    /**
     * Compile a ray tracing pipeline on every core the driver can use. The driver turns the SPIR-V into GPU
     * code here, and with the path tracer's raygen shaders that is most of the time a world takes to load
     * after an update (the driver's own cache serves later loads of the same build). Handed a deferred
     * operation (VK_KHR_deferred_host_operations, enabled with ray tracing), the driver splits the work
     * into jobs that any thread joining the operation picks up, so the shaders compile side by side
     * instead of one after another on the render thread. Without the extension's entry points, or when
     * the driver declines to defer, it is the plain blocking call it always was.
     */
    private static void createRayTracingPipeline(VkDevice vk, VkRayTracingPipelineCreateInfoKHR.Buffer rtpci,
                                                 LongBuffer pPipeline, String label, boolean background) {
        long start = System.nanoTime();
        long operation = VK10.VK_NULL_HANDLE;
        if (vk.getCapabilities().vkCreateDeferredOperationKHR != 0L) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                LongBuffer pOperation = stack.mallocLong(1);
                if (vkCreateDeferredOperationKHR(vk, null, pOperation) == VK10.VK_SUCCESS) {
                    operation = pOperation.get(0);
                }
            }
        }
        int threads = 1;
        int result;
        try {
            result = vkCreateRayTracingPipelinesKHR(vk, operation, VK10.VK_NULL_HANDLE, rtpci, null, pPipeline);
            if (result == VK_OPERATION_NOT_DEFERRED_KHR) {
                result = VK10.VK_SUCCESS;
            } else if (result == VK_OPERATION_DEFERRED_KHR) {
                int concurrency = Math.max(1, vkGetDeferredOperationMaxConcurrencyKHR(vk, operation));
                // A background compile leaves one core to the game, which is still running the menu.
                int helpers = Math.max(0, Math.min(concurrency, Runtime.getRuntime().availableProcessors())
                        - (background ? 2 : 1));
                threads = helpers + 1;
                long deferred = operation;
                Thread[] pool = new Thread[helpers];
                for (int i = 0; i < helpers; i++) {
                    pool[i] = new Thread(() -> joinDeferred(vk, deferred), "Caustica RT pipeline compile " + (i + 1));
                    pool[i].setDaemon(true);
                    pool[i].start();
                }
                joinDeferred(vk, deferred);
                for (Thread helper : pool) {
                    joinUninterruptibly(helper);
                }
                // Every joiner has returned, so the operation is complete; join again rather than trust that
                // if the driver still reports it pending.
                result = vkGetDeferredOperationResultKHR(vk, deferred);
                while (result == VK10.VK_NOT_READY) {
                    joinDeferred(vk, deferred);
                    result = vkGetDeferredOperationResultKHR(vk, deferred);
                }
            }
        } finally {
            if (operation != VK10.VK_NULL_HANDLE) {
                vkDestroyDeferredOperationKHR(vk, operation, null);
            }
        }
        check(result, "vkCreateRayTracingPipelinesKHR");
        CausticaMod.LOGGER.info("RT pipeline '{}' compiled in {} ms on {} thread(s)", label,
                (System.nanoTime() - start) / 1_000_000L, threads);
    }

    private static void joinDeferred(VkDevice vk, long operation) {
        // VK_THREAD_IDLE_KHR: no job for this thread right now, but more may come; anything else (success,
        // done, or an error the result query reports) means this thread is finished with the operation.
        while (vkDeferredOperationJoinKHR(vk, operation) == VK_THREAD_IDLE_KHR) {
            Thread.yield();
        }
    }

    private static void joinUninterruptibly(Thread thread) {
        boolean interrupted = false;
        while (true) {
            try {
                thread.join();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
