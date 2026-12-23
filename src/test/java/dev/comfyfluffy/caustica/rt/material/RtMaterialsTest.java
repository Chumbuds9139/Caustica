package dev.comfyfluffy.caustica.rt.material;

import net.minecraft.SharedConstants;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.sounds.BlockSoundSet;
import net.minecraft.world.level.block.sounds.BlockSoundSets;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class RtMaterialsTest {
    @Test
    void iceFamilyKeepsTheGlassProfile() {
        // 26.3 gave every ice block the glass sound; 26.4 gives each its own set. All of them, and the
        // ice blocks 26.4 adds, must still resolve to the glossy glass profile.
        assertProfile(RtMaterials.Profile.GLASS, List.of(BlockSoundSets.GLASS, BlockSoundSets.ICE,
                BlockSoundSets.PACKED_ICE, BlockSoundSets.BLUE_ICE, BlockSoundSets.FROSTED_ICE,
                BlockSoundSets.BRITTLE_ICE, BlockSoundSets.ICE_CRYSTAL, BlockSoundSets.ICICLE));
    }

    @Test
    void metalSoundsResolveToMetal() {
        assertProfile(RtMaterials.Profile.METAL, List.of(BlockSoundSets.METAL, BlockSoundSets.IRON,
                BlockSoundSets.COPPER, BlockSoundSets.COPPER_GRATE, BlockSoundSets.COPPER_BULB,
                BlockSoundSets.NETHERITE_BLOCK, BlockSoundSets.ANVIL, BlockSoundSets.CHAIN));
    }

    @Test
    void blocksThatOnlySoundLikeMetalDoNotLookIt() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        for (Block block : List.of(Blocks.IRON_BLOCK, Blocks.IRON_DOOR, Blocks.IRON_BARS, Blocks.GOLD_BLOCK)) {
            assertEquals(RtMaterials.Profile.METAL, RtMaterials.profile(block.defaultBlockState()),
                    block.getDescriptionId());
        }
        for (Block block : List.of(Blocks.RAIL, Blocks.POWERED_RAIL, Blocks.DETECTOR_RAIL, Blocks.ACTIVATOR_RAIL,
                Blocks.BELL, Blocks.TURTLE_EGG, Blocks.SNIFFER_EGG, Blocks.END_PORTAL_FRAME)) {
            assertEquals(RtMaterials.Profile.DEFAULT, RtMaterials.profile(block.defaultBlockState()),
                    block.getDescriptionId());
        }
    }

    @Test
    void gemsAndGreenCopperKeepTheirColour() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        for (Block block : List.of(Blocks.DIAMOND_BLOCK, Blocks.EMERALD_BLOCK, Blocks.REDSTONE_BLOCK)) {
            assertEquals(RtMaterials.Profile.SMOOTH, RtMaterials.profile(block.defaultBlockState()),
                    block.getDescriptionId());
        }
        for (String copper : List.of("weathered_copper", "oxidized_cut_copper", "oxidized_copper_grate",
                "waxed_weathered_copper_bulb")) {
            Block block = BuiltInRegistries.BLOCK.getValue(Identifier.withDefaultNamespace(copper));
            assertEquals(RtMaterials.Profile.DEFAULT, RtMaterials.profile(block.defaultBlockState()), copper);
        }
    }

    @Test
    void otherSoundsStayDefault() {
        // Snow bricks, the calcite family and chiseled soulshale (all new in 26.4) are plain diffuse.
        assertProfile(RtMaterials.Profile.DEFAULT, List.of(BlockSoundSets.SNOW, BlockSoundSets.CALCITE,
                BlockSoundSets.CHISELED_SOULSHALE, BlockSoundSets.AMETHYST_CLUSTER, BlockSoundSets.STONE));
        assertEquals(RtMaterials.Profile.DEFAULT, RtMaterials.profileForSound(null));
    }

    private static void assertProfile(RtMaterials.Profile expected, List<ResourceKey<BlockSoundSet>> sounds) {
        for (ResourceKey<BlockSoundSet> sound : sounds) {
            assertEquals(expected, RtMaterials.profileForSound(sound), sound.toString());
        }
    }
}
