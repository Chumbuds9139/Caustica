package dev.comfyfluffy.caustica.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Minecraft's submit counter: the timeline semaphore reaches a submission's number when the graphics card is done with it. */
@Mixin(VulkanCommandEncoder.class)
public interface VulkanCommandEncoderAccessor {
	@Accessor("submitSemaphore")
	long caustica$submitSemaphore();

	/** The number the next submission gets. */
	@Accessor("currentSubmitIndex")
	long caustica$currentSubmitIndex();
}
