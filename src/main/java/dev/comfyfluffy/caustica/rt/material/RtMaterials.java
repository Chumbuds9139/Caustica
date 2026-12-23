package dev.comfyfluffy.caustica.rt.material;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Semantic profile classifier used only while resolving a compiled material ID. Physical values are
 * copied into immutable {@link RtMaterialDesc} records at resource load; terrain primitives carry IDs.
 */
public final class RtMaterials {
    private RtMaterials() {}

    public enum Profile {
        // The first four are the sprite-classifiable profiles ({@link #profile} can only return these);
        // RtMaterialRegistry's variant index depends on their ordinals (checked at its class load).
        // WATER/LAVA exist only for the dedicated fluid singleton headers.
        //
        // Roughness is LINEAR (GGX alpha), matching LabPBR's roughness = (1 - perceptualSmoothness)^2 and
        // what DLSS-RR wants in its guide. The comment after each value is the perceptual smoothness it
        // corresponds to, which is the easier number to reason about when re-tuning: alpha = (1 - s)^2.
        DEFAULT(0.81f, 0.0f),    // s = 0.10
        METAL(0.09f, 1.0f),      // s = 0.70
        GLASS(0.01f, 0.0f),      // s = 0.90
        SMOOTH(0.1225f, 0.0f),   // s = 0.65
        WATER(0.0064f, 0.0f),    // s = 0.92
        LAVA(0.49f, 0.0f);       // s = 0.30

        private final float roughness;
        private final float metalness;

        Profile(float roughness, float metalness) {
            this.roughness = roughness;
            this.metalness = metalness;
        }

        public float roughness() {
            return roughness;
        }

        public float metalness() {
            return metalness;
        }
    }

    /** Water roughness; near-smooth so DLSS-RR resolves stable reflections. */
    public static final float WATER_ROUGH = Profile.WATER.roughness();
    /** Lava: opaque emitter, moderately rough. */
    public static final float LAVA_ROUGH = Profile.LAVA.roughness();
    /** Default entity roughness (linear; s = 0.11). */
    public static final float ENTITY_ROUGH = 0.64f;

    /** Polished stone, and gems that sound like metal: as metal, a block of diamond was as green as the grass it stood on. */
    private static final Set<Block> SMOOTH = Set.of(
            Blocks.DIAMOND_BLOCK, Blocks.EMERALD_BLOCK, Blocks.REDSTONE_BLOCK,
            Blocks.QUARTZ_BLOCK, Blocks.SMOOTH_QUARTZ, Blocks.QUARTZ_BRICKS, Blocks.QUARTZ_PILLAR,
            Blocks.SMOOTH_STONE, Blocks.OBSIDIAN, Blocks.CRYING_OBSIDIAN,
            Blocks.POLISHED_GRANITE, Blocks.POLISHED_DIORITE, Blocks.POLISHED_ANDESITE,
            Blocks.POLISHED_DEEPSLATE, Blocks.POLISHED_BLACKSTONE,
            Blocks.PRISMARINE, Blocks.PRISMARINE_BRICKS, Blocks.DARK_PRISMARINE);

    /**
     * Blocks that sound like metal or glass but do not look it. One profile covers a whole block, and of these the
     * greater part is something else: wooden sleepers under the rails, the posts of a bell, eggs, end stone, and
     * verdigris on old copper.
     */
    private static final Set<Block> MATT = Stream.concat(
            Stream.of(Blocks.RAIL, Blocks.POWERED_RAIL, Blocks.DETECTOR_RAIL, Blocks.ACTIVATOR_RAIL,
                    Blocks.BELL, Blocks.TURTLE_EGG, Blocks.SNIFFER_EGG, Blocks.END_PORTAL_FRAME),
            BuiltInRegistries.BLOCK.stream().filter(RtMaterials::isGreenCopper)).collect(Collectors.toUnmodifiableSet());

    /** Linear roughness (GGX alpha) for this block's surface. */
    public static float roughness(BlockState state) {
        return profile(state).roughness();
    }

    /** Stable, finite heuristic profile used as part of a compiled material key. */
    public static Profile profile(BlockState state) {
        if (state == null || MATT.contains(state.getBlock())) return Profile.DEFAULT;
        if (SMOOTH.contains(state.getBlock())) return Profile.SMOOTH;
        SoundType sound = state.getSoundType();
        if (isMetal(sound)) return Profile.METAL;
        if (sound == SoundType.GLASS) return Profile.GLASS;
        return Profile.DEFAULT;
    }

    private static boolean isGreenCopper(Block block) {
        String name = BuiltInRegistries.BLOCK.getKey(block).getPath();
        return name.contains("weathered_") || name.contains("oxidized_");
    }

    /** Metalness (1 = conductor: F0 tinted by albedo, no diffuse; 0 = dielectric). */
    public static float metalness(BlockState state) {
        return profile(state).metalness();
    }

    private static boolean isMetal(SoundType sound) {
        return sound == SoundType.METAL || sound == SoundType.IRON || sound == SoundType.COPPER
                || sound == SoundType.COPPER_GRATE || sound == SoundType.COPPER_BULB
                || sound == SoundType.NETHERITE_BLOCK || sound == SoundType.ANVIL
                || sound == SoundType.CHAIN;
    }
}
