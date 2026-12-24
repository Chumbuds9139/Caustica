package dev.comfyfluffy.caustica.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.comfyfluffy.caustica.rt.RtContext;
import org.lwjgl.vulkan.VkQueue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Has Minecraft's wait for a queue take turns with Caustica's compute thread, where both use the same one. */
@Mixin(targets = "com.mojang.renderpearl.backend.vulkan.VulkanQueue")
public abstract class VulkanQueueMixin {
	@WrapOperation(method = "waitIdle",
			at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/VK12;vkQueueWaitIdle(Lorg/lwjgl/vulkan/VkQueue;)I"))
	private int caustica$waitInTurn(VkQueue queue, Operation<Integer> original) {
		synchronized (RtContext.queueLock(queue)) {
			return original.call(queue);
		}
	}
}
