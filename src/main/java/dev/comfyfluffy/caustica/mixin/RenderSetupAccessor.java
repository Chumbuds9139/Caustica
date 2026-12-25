package dev.comfyfluffy.caustica.mixin;

import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.TextureTransform;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;

/**
 * Exposes {@link RenderSetup}'s package-private {@code textures} map (sampler name → texture binding).
 * The value type {@code RenderSetup.TextureBinding} is package-private, so it's returned raw and its
 * public {@code location()} accessor is invoked reflectively by the caller. Used to recover a render
 * type's {@code Sampler0} texture Identifier for LabPBR {@code _n}/{@code _s} lookup.
 *
 * <p>The render type's pipeline is read through {@link RenderTypeAccessor#caustica$nonOitPipeline()}:
 * since 26.4 this class only holds a per-OIT-stage pipeline provider.
 */
@Mixin(RenderSetup.class)
public interface RenderSetupAccessor {
    @Accessor("textures")
    Map<String, ?> caustica$textures();

    @Accessor("textureTransform")
    TextureTransform caustica$textureTransform();
}
