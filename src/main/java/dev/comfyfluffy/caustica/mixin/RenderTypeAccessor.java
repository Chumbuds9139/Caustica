package dev.comfyfluffy.caustica.mixin;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link RenderType}'s private {@code state} ({@link RenderSetup}) so the RT entity-texture
 * registry can recover a per-type texture's resource Identifier (needed to locate its LabPBR
 * {@code _n}/{@code _s} sibling files). {@code prepare()} only yields image views, not locations.
 */
@Mixin(RenderType.class)
public interface RenderTypeAccessor {
    @Accessor("state")
    RenderSetup caustica$state();

    /**
     * The pipeline the type draws with outside the OIT path. 26.4 replaced {@code RenderSetup}'s single
     * pipeline with a per-OIT-stage provider; {@code RenderType} resolves it once for the non-OIT case,
     * which is the pipeline 26.3 stored directly. The entity collector reads its shader defines, blend,
     * topology and location to classify a submission.
     */
    @Accessor("nonOitPipeline")
    RenderPipeline caustica$nonOitPipeline();
}
