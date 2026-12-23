package dev.comfyfluffy.caustica.rt.material;

import com.mojang.blaze3d.platform.NativeImage;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.mixin.SpriteContentsAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.util.ARGB;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Resource-epoch answer to which atlas sprites glow, from the light the block states give.
 *
 * <p>A lamp's glowing part is what its dark relatives do not show. Vanilla gives light per block, not per
 * texture, so a lit furnace also emits from its stone sides, a jack o'lantern from its rind, a beacon from its
 * glass and a cake with a candle from the cake, which outshone its candle sixteen to one. Those textures are on
 * blocks that give no light as well, the furnace's fire is not. Where nothing tells a lamp from a dark block
 * (redstone ore lights up with the same texture) all of it may glow.
 */
public final class RtEmissionSemantics {
    private static final Direction[] DIRECTIONS = Direction.values();
    private static final int VARIANT_PROBES = 8;
    private static final Set<Identifier> LAVA_SPRITES = Set.of(Identifier.withDefaultNamespace("block/lava_still"),
            Identifier.withDefaultNamespace("block/lava_flow"));

    private final Map<TextureAtlasSprite, Integer> maxStateLight;
    private final Set<TextureAtlasSprite> darkParts;
    private final Map<TextureAtlasSprite, Float> references;
    /** For a sprite that may glow, every sprite of the lamps it is on. */
    private final Map<TextureAtlasSprite, Set<TextureAtlasSprite>> lampSprites;
    private final int emittingStates;
    private final int failedStates;

    private RtEmissionSemantics(Map<TextureAtlasSprite, Integer> maxStateLight, Set<TextureAtlasSprite> darkParts,
                                Map<TextureAtlasSprite, Float> references,
                                Map<TextureAtlasSprite, Set<TextureAtlasSprite>> lampSprites,
                                int emittingStates, int failedStates) {
        this.maxStateLight = maxStateLight;
        this.darkParts = darkParts;
        this.references = references;
        this.lampSprites = lampSprites;
        this.emittingStates = emittingStates;
        this.failedStates = failedStates;
    }

    public static RtEmissionSemantics analyze() {
        IdentityHashMap<TextureAtlasSprite, Integer> sprites = new IdentityHashMap<>();
        Set<TextureAtlasSprite> onLamps = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<TextureAtlasSprite> onDarkBlocks = spritesOfDarkBlocks();
        Map<TextureAtlasSprite, Float> peaks = new IdentityHashMap<>();
        Map<TextureAtlasSprite, Float> references = new IdentityHashMap<>();
        Map<TextureAtlasSprite, Set<TextureAtlasSprite>> lampSprites = new IdentityHashMap<>();
        int states = 0;
        int failures = 0;
        for (Block block : BuiltInRegistries.BLOCK) {
            for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                int light = state.getLightEmission();
                if (light <= 0 || state.getRenderShape() != RenderShape.MODEL) continue;
                states++;
                try {
                    Set<TextureAtlasSprite> own = Collections.newSetFromMap(new IdentityHashMap<>());
                    collectModel(modelOf(state), state.hashCode(), own);
                    onLamps.addAll(own);
                    Set<TextureAtlasSprite> glowing = glowing(own, onDarkBlocks);
                    float peak = 0.0f;
                    for (TextureAtlasSprite sprite : glowing) {
                        sprites.merge(sprite, light, Math::max);
                        peak = Math.max(peak, peaks.computeIfAbsent(sprite, RtEmissionSemantics::peak));
                    }
                    for (TextureAtlasSprite sprite : glowing) {
                        references.merge(sprite, RtEmissionHeuristic.reference(peak), Math::max);
                        lampSprites.computeIfAbsent(sprite, s -> Collections.newSetFromMap(new IdentityHashMap<>()))
                                .addAll(own);
                    }
                } catch (Throwable throwable) {
                    failures++;
                    CausticaMod.LOGGER.debug("Could not analyze emissive material sprites for {}", state, throwable);
                }
            }
        }
        onLamps.removeAll(sprites.keySet());
        // Lava in a cauldron glows like lava: all over, not by its bright spots (RtMaterialRegistry.lavaId).
        sprites.keySet().removeIf(sprite -> LAVA_SPRITES.contains(sprite.contents().name()));
        Map<TextureAtlasSprite, Integer> frozen = Collections.unmodifiableMap(new IdentityHashMap<>(sprites));
        CausticaMod.LOGGER.info("RT emission semantics: emittingStates={}, sprites={}, darkParts={}, failedStates={}",
                states, frozen.size(), onLamps.size(), failures);
        return new RtEmissionSemantics(frozen, onLamps, references, lampSprites, states, failures);
    }

    /** The sprites of one lamp that glow: those no dark block shows, or all of them when there are none. */
    static <T> Set<T> glowing(Set<T> own, Set<T> onDarkBlocks) {
        Set<T> glowing = Collections.newSetFromMap(new IdentityHashMap<>());
        for (T sprite : own) {
            if (!onDarkBlocks.contains(sprite)) {
                glowing.add(sprite);
            }
        }
        return glowing.isEmpty() ? own : glowing;
    }

    public boolean permits(TextureAtlasSprite sprite) {
        return maxStateLight.containsKey(sprite);
    }

    /** Whether one of the sprites on this sprite's lamps is among the given ones. */
    boolean onLampWithAny(TextureAtlasSprite sprite, Set<TextureAtlasSprite> sprites) {
        return !Collections.disjoint(lampSprites.getOrDefault(sprite, Set.of()), sprites);
    }

    /** On a lamp, but not what glows of it. A sprite met on no lamp is neither this nor {@link #permits}. */
    boolean darkPart(TextureAtlasSprite sprite) {
        return darkParts.contains(sprite);
    }

    /** Brightness that counts as full on this sprite (RtEmissionHeuristic.reference). */
    float reference(TextureAtlasSprite sprite) {
        return references.getOrDefault(sprite, 1.0f);
    }

    /** RtEmissionHeuristic.brightness of the brightest visible texel over all frames of the sprite. */
    private static float peak(TextureAtlasSprite sprite) {
        NativeImage image = ((SpriteContentsAccessor) sprite.contents()).caustica$originalImage();
        float peak = 0.0f;
        for (int y = 0; image != null && y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                int pixel = image.getPixel(x, y);
                peak = RtEmissionHeuristic.peak(peak, RtMaterialTextureData.srgbToLinear(ARGB.red(pixel)),
                        RtMaterialTextureData.srgbToLinear(ARGB.green(pixel)),
                        RtMaterialTextureData.srgbToLinear(ARGB.blue(pixel)), ARGB.alpha(pixel) / 255.0f);
            }
        }
        return peak;
    }

    public int maxStateLight(TextureAtlasSprite sprite) {
        return maxStateLight.getOrDefault(sprite, 0);
    }

    public int spriteCount() {
        return maxStateLight.size();
    }

    public int emittingStates() {
        return emittingStates;
    }

    public int failedStates() {
        return failedStates;
    }

    /** Every sprite in the model of a state that gives no light. */
    private static Set<TextureAtlasSprite> spritesOfDarkBlocks() {
        Set<TextureAtlasSprite> sprites = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<BlockStateModel> seen = Collections.newSetFromMap(new IdentityHashMap<>()); // states share models
        for (Block block : BuiltInRegistries.BLOCK) {
            for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                if (state.getLightEmission() > 0 || state.getRenderShape() != RenderShape.MODEL) continue;
                try {
                    BlockStateModel model = modelOf(state);
                    if (seen.add(model)) collectModel(model, state.hashCode(), sprites);
                } catch (Throwable throwable) {
                    CausticaMod.LOGGER.debug("Could not read the sprites of {}", state, throwable);
                }
            }
        }
        return sprites;
    }

    private static BlockStateModel modelOf(BlockState state) {
        return Minecraft.getInstance().getModelManager().getBlockStateModelSet().get(state);
    }

    private static void collectModel(BlockStateModel model, int seed, Set<TextureAtlasSprite> sprites) {
        if (model == null) return;
        List<BlockStateModelPart> parts = new ArrayList<>();
        for (int probe = 0; probe < VARIANT_PROBES; probe++) {
            model.collectParts(RandomSource.create(mixSeed(seed, probe)), parts);
        }
        // A model without random variants hands out the same part every time.
        Set<BlockStateModelPart> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (BlockStateModelPart part : parts) {
            if (!seen.add(part)) continue;
            collectQuads(part.getQuads(null), sprites);
            for (Direction direction : DIRECTIONS) collectQuads(part.getQuads(direction), sprites);
        }
    }

    private static void collectQuads(List<? extends BakedQuad> quads, Set<TextureAtlasSprite> sprites) {
        for (var quad : quads) {
            TextureAtlasSprite sprite = quad.materialInfo().sprite();
            if (sprite != null) sprites.add(sprite);
        }
    }

    private static long mixSeed(int stateHash, int probe) {
        long seed = Integer.toUnsignedLong(stateHash) ^ (0x9E3779B97F4A7C15L * (probe + 1L));
        seed ^= seed >>> 30;
        seed *= 0xBF58476D1CE4E5B9L;
        seed ^= seed >>> 27;
        return seed;
    }
}
