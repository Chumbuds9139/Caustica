package dev.comfyfluffy.caustica.mixin;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.comfyfluffy.caustica.client.VanillaRenderController;
import dev.comfyfluffy.caustica.compat.DistantHorizonsCompat;
import dev.comfyfluffy.caustica.rt.entity.RtEntities;
import dev.comfyfluffy.caustica.rt.overlay.RtGizmoFeature;
import dev.comfyfluffy.caustica.rt.terrain.RtTerrain;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.concurrent.BlockingQueue;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SectionOcclusionGraph;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.ChunkLoadingRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.state.level.TransientBlockRenderState;
import net.minecraft.gizmos.SimpleGizmoCollector;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
public abstract class LevelRendererMixin {
	@Shadow
	@Final
	private LevelRenderState levelRenderState;

	@Shadow
	@Final
	private SectionOcclusionGraph sectionOcclusionGraph;

	@Shadow
	private ViewArea viewArea;

	@Shadow
	@Final
	private GameRenderer gameRenderer;

	/** Blocks that have landed; see {@link RtEntities#blockSettled}. */
	@Shadow
	@Final
	private Long2ObjectLinkedOpenHashMap<TransientBlockRenderState> transientBlocks;

	@Shadow
	@Final
	private BlockingQueue<TransientBlockRenderState.Removal> transientBlockRemovalQueue;

	/** What the debug keys draw into the world: hitboxes, chunk borders. */
	@Shadow
	@Final
	private SimpleGizmoCollector renderThreadGizmos;

	/** Whether the outlines of glowing entities, which are drawn apart, go on top of the picture. */
	@Shadow
	private boolean currentFrameRendersEntityOutline;

	/** One-time requests of frames that were skipped, for the first frame that isn't. */
	@Unique
	private boolean caustica$owesSkyReset;
	@Unique
	private boolean caustica$owesSamplerReset;

	// Other mods read the frame's camera from their own HEAD hooks on this method, and with equal order
	// Mixin may apply ours first, so the cancel skipped them: Xaero's Minimap takes the view rotation for
	// its in-world waypoints here, and they drifted with the screen. A later order (default 1000) applies
	// this injector after theirs, so their HEAD callbacks run before the cancel.
	@Inject(method = "render", at = @At("HEAD"), cancellable = true, order = 2000)
	private void caustica$cancelVanillaWorld(
			GraphicsResourceAllocator resourceAllocator,
			boolean renderOutline,
			CameraRenderState cameraState,
			GpuBufferSlice terrainFog,
			Vector4f fogColor,
			boolean shouldRenderSky,
			boolean consistentDepthRequired,
			CallbackInfo ci) {
		Runnable playerCompiledSectionCallback = this.levelRenderState.playerCompiledSectionCallback;
		boolean waitingForRtPlayerSection = false;
		if (VanillaRenderController.rtRuntimeWorkRequested() && playerCompiledSectionCallback != null) {
			if (RtTerrain.isSectionReady(cameraState.blockPos)) {
				playerCompiledSectionCallback.run();
				VanillaRenderController.INSTANCE.markRtPlayerSectionReady();
			} else {
				waitingForRtPlayerSection = true;
			}
		}

		if (!VanillaRenderController.INSTANCE.shouldCancelLevelRenderer(waitingForRtPlayerSection)) {
			this.levelRenderState.shouldResetSkyRenderer |= this.caustica$owesSkyReset;
			this.levelRenderState.shouldResetChunkLayerSampler |= this.caustica$owesSamplerReset;
			this.caustica$owesSkyReset = this.caustica$owesSamplerReset = false;
			return;
		}

		VanillaRenderController.INSTANCE.markWorldSkipped();
		// Said by the method that is skipped. The outlines of the last frame it drew would stay on the screen.
		this.currentFrameRendersEntityOutline = false;
		this.caustica$passOnWhatIsToldOnce();
		// The skipped method also leaves the world's fog and light for the hand and what it holds, which are drawn
		// next. Without it they were lit like an item in the inventory, from below.
		RenderSystem.setShaderFog(terrainFog);
		this.gameRenderer.lighting().setupFor(Lighting.Entry.LEVEL);
		// DH services its upload queue from a hook inside the frame graph being cancelled here.
		DistantHorizonsCompat.pumpRenderThreadTasks();
		ci.cancel();
	}

	/**
	 * Some of what a frame tells its renderer is told once: which chunks came and went since the frame before, and
	 * what a resource reload made invalid. A skipped frame has to pass that on, or vanilla knows of no chunk at all
	 * when it takes over again, however often it builds its terrain anew.
	 */
	@Unique
	private void caustica$passOnWhatIsToldOnce() {
		this.caustica$owesSkyReset |= this.levelRenderState.shouldResetSkyRenderer;
		this.caustica$owesSamplerReset |= this.levelRenderState.shouldResetChunkLayerSampler;
		if (this.viewArea != null) {
			ChunkLoadingRenderState chunks = this.levelRenderState.chunkLoadingRenderState;
			this.sectionOcclusionGraph.updateLoadedChunks(chunks.addedLoadedChunks, chunks.removedLoadedChunks);
			this.sectionOcclusionGraph.updateEmptySections(chunks.addedEmptySections, chunks.removedEmptySections);
		}
		for (TransientBlockRenderState landed : this.transientBlocks.values()) {
			RtEntities.INSTANCE.blockSettled(landed.movingBlockRenderState.blockPos, landed.movingBlockRenderState.blockState);
		}
		RtGizmoFeature.show(this.renderThreadGizmos.drainGizmos());
		// Only vanilla's own drawing empties these, and each block keeps its world in memory.
		this.transientBlocks.clear();
		this.transientBlockRemovalQueue.clear();
	}
}
