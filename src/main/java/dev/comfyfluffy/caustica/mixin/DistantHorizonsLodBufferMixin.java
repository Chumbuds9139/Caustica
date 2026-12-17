package dev.comfyfluffy.caustica.mixin;

import dev.comfyfluffy.caustica.compat.DistantHorizonsCompat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;

/**
 * Copies every LOD vertex upload Distant Horizons makes, for the ray-traced LOD proxy.
 *
 * <p>Each handler names its DH release's exact descriptor. A handler whose descriptor matches no method finds
 * no target and, with {@code require = 0}, is skipped; selecting by name alone would match the other
 * release's method too, and Mixin rejects a handler whose argument count differs from its target with an
 * error that {@code require = 0} does not cover. This mixin lives in its own non-required config, so even a
 * future DH change that breaks it degrades to a logged warning instead of a crash.
 */
@Pseudo
@Mixin(targets = "com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodBufferContainer", remap = false)
public abstract class DistantHorizonsLodBufferMixin {
    /** DH 3.3: opaque and transparent 16-byte-vertex buffers. */
    @Inject(method = DistantHorizonsCompat.UPLOAD_SELECTOR_DH33, at = @At("HEAD"), require = 0, expect = 0)
    private static void caustica$capture(long pos, @Coerce Object level, ArrayList<ByteBuffer> opaque,
                                         ArrayList<ByteBuffer> transparent,
                                         CallbackInfoReturnable<CompletableFuture<?>> cir) {
        DistantHorizonsCompat.captureLodBuffers(pos, level, opaque, transparent);
    }

    /**
     * DH 3.4: adds a third list of block-model quads drawn without ambient occlusion, and the vertex format
     * the buffers were written in (24 bytes per vertex on Vulkan).
     */
    @Inject(method = DistantHorizonsCompat.UPLOAD_SELECTOR_DH34, at = @At("HEAD"), require = 0, expect = 0)
    private static void caustica$captureWithFormat(long pos, @Coerce Object level, ArrayList<ByteBuffer> opaque,
                                                   ArrayList<ByteBuffer> transparent,
                                                   ArrayList<ByteBuffer> withoutAmbientOcclusion,
                                                   @Coerce Object vertexFormat,
                                                   CallbackInfoReturnable<CompletableFuture<?>> cir) {
        DistantHorizonsCompat.captureLodBuffers(pos, level, opaque, transparent, vertexFormat);
    }
}
