package dev.comfyfluffy.caustica.mixin;

import dev.comfyfluffy.caustica.rt.terrain.RtTerrain;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Tells the RT renderer that a chunk's blocks or biomes were replaced as a whole. Vanilla calls this for
 * both packets that do so and then marks the sections around the chunk dirty through
 * {@code setSectionDirty}, which {@link LevelExtractorMixin} leaves alone because light updates use it too.
 */
@Mixin(ClientLevel.class)
public class ClientLevelMixin {
    @Inject(method = "onChunkLoaded(Lnet/minecraft/world/level/ChunkPos;)V", at = @At("HEAD"))
    private void caustica$rtChunkReplaced(ChunkPos pos, CallbackInfo ci) {
        RtTerrain.markChunkReplaced(pos.x(), pos.z());
    }
}
