package dev.comfyfluffy.caustica.rt.material;

import static org.junit.jupiter.api.Assertions.assertEquals;

import net.minecraft.SharedConstants;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Blocks get their material by the sound they make. These are the ones it once got wrong. */
class RtMaterialsTest {
    @BeforeAll
    static void blocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void metalLooksLikeMetal() {
        expect(RtMaterials.Profile.METAL, Blocks.GOLD_BLOCK, Blocks.NETHERITE_BLOCK, Blocks.ANVIL, Blocks.HOPPER);
        // Iron, copper grates and copper bulbs have sounds of their own.
        expect(RtMaterials.Profile.METAL, Blocks.IRON_BLOCK, Blocks.IRON_DOOR, Blocks.IRON_TRAPDOOR, Blocks.IRON_BARS);
        for (String copper : new String[]{"copper_block", "cut_copper", "copper_grate", "copper_bulb",
                "exposed_copper_grate", "waxed_exposed_copper_bulb"}) {
            expect(RtMaterials.Profile.METAL, block(copper));
        }
    }

    @Test
    void gemsAndGreenCopperKeepTheirColour() {
        expect(RtMaterials.Profile.SMOOTH, Blocks.DIAMOND_BLOCK, Blocks.EMERALD_BLOCK, Blocks.REDSTONE_BLOCK);
        for (String copper : new String[]{"weathered_copper", "oxidized_cut_copper", "oxidized_copper_grate",
                "waxed_weathered_copper_bulb"}) {
            expect(RtMaterials.Profile.DEFAULT, block(copper));
        }
    }

    @Test
    void whatOnlySoundsLikeItDoesNot() {
        expect(RtMaterials.Profile.DEFAULT, Blocks.RAIL, Blocks.POWERED_RAIL, Blocks.DETECTOR_RAIL,
                Blocks.ACTIVATOR_RAIL, Blocks.BELL, Blocks.TURTLE_EGG, Blocks.SNIFFER_EGG, Blocks.END_PORTAL_FRAME);
        assertEquals(RtMaterials.Profile.DEFAULT, RtMaterials.profile(null));
    }

    private static Block block(String name) {
        return BuiltInRegistries.BLOCK.getValue(Identifier.withDefaultNamespace(name));
    }

    private static void expect(RtMaterials.Profile profile, Block... blocks) {
        for (Block block : blocks) {
            assertEquals(profile, RtMaterials.profile(block.defaultBlockState()), block.getDescriptionId());
        }
    }
}
