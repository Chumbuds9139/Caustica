package dev.comfyfluffy.caustica.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.compat.PbrMaps;
import java.util.Map;
import net.minecraft.client.renderer.texture.atlas.sources.DirectoryLister;
import net.minecraft.resources.FileToIdConverter;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/** Keeps the maps of a LabPBR resource pack out of the sprite atlases (see {@link PbrMaps}). */
@Mixin(DirectoryLister.class)
public abstract class DirectoryListerMixin {
    @Shadow
    @Final
    private String sourcePath;

    @WrapOperation(
            method = "run",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/resources/FileToIdConverter;listMatchingResources(Lnet/minecraft/server/packs/resources/ResourceManager;)Ljava/util/Map;"))
    private Map<Identifier, Resource> caustica$withoutPbrMaps(FileToIdConverter converter, ResourceManager resourceManager,
                                                              Operation<Map<Identifier, Resource>> original) {
        Map<Identifier, Resource> all = original.call(converter, resourceManager);
        Map<Identifier, Resource> pictures = PbrMaps.withoutMaps(all);
        if (pictures.size() < all.size()) {
            CausticaMod.LOGGER.info("Kept {} PBR maps of textures/{} out of the sprite atlas",
                    all.size() - pictures.size(), sourcePath);
        }
        return pictures;
    }
}
