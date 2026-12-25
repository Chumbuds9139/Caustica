package dev.comfyfluffy.caustica.mixin;

import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** The ticks a real lightning bolt still lights up the sky, 0 while the player hides sky flashes. */
@Mixin(ClientLevel.class)
public interface ClientLevelAccessor {
    @Invoker("getSkyFlashTime")
    int caustica$skyFlashTime();
}
