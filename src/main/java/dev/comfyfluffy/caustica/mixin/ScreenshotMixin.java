package dev.comfyfluffy.caustica.mixin;

import dev.comfyfluffy.caustica.rt.RtUiOverlay;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The screenshot key (see {@link RtUiOverlay#completeMainTarget}). */
@Mixin(Screenshot.class)
public abstract class ScreenshotMixin {
    @Inject(method = "grab(Lnet/minecraft/client/Minecraft;Z)V", at = @At("HEAD"))
    private static void caustica$withHud(Minecraft minecraft, boolean panorama, CallbackInfo ci) {
        RtUiOverlay.completeMainTarget();
    }
}
