package dev.comfyfluffy.caustica.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtReflex;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSubmitInfo2;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Tells Reflex which frame each of Minecraft's submissions belongs to; the driver paces by nothing else. Also has them take
 * turns with Caustica's own.
 */
@Mixin(targets = "com.mojang.renderpearl.backend.vulkan.VulkanQueue$Submission")
public abstract class VulkanQueueSubmissionMixin {
	@WrapOperation(method = "close",
			at = @At(value = "INVOKE",
					target = "Lorg/lwjgl/vulkan/KHRSynchronization2;vkQueueSubmit2KHR(Lorg/lwjgl/vulkan/VkQueue;Lorg/lwjgl/vulkan/VkSubmitInfo2$Buffer;J)I"))
	private int caustica$tagForReflex(VkQueue queue, VkSubmitInfo2.Buffer submits, long fence, Operation<Integer> original) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			RtReflex.INSTANCE.tagSubmission(submits, stack);
			synchronized (RtContext.queueLock(queue)) {
				return original.call(queue, submits, fence);
			}
		}
	}
}
