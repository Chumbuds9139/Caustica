package dev.comfyfluffy.caustica.rt.material;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class RtEmissionSemanticsTest {
    @Test
    void theGlowingPartOfALampIsWhatDarkBlocksDoNotShow() {
        String fire = "furnace_front_on", side = "furnace_side", ore = "redstone_ore";
        Set<String> onDarkBlocks = Set.of(side, ore);
        assertEquals(Set.of(fire), RtEmissionSemantics.glowing(Set.of(fire, side), onDarkBlocks));
        assertEquals(Set.of(ore), RtEmissionSemantics.glowing(Set.of(ore), onDarkBlocks), "lights up all over");
    }

    /** Without a light level the closest-hit leaves a face dark; with one it would take it for a glowing entity. */
    @Test
    void facesThatDoNotGlowGetNoLightLevel() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Constructor<?> make = RtMaterialRegistry.Snapshot.class.getDeclaredConstructors()[0];
        make.setAccessible(true);
        RtMaterialRegistry.Snapshot materials = (RtMaterialRegistry.Snapshot) make.newInstance(1L, Map.of(),
                new int[0], 0, 0, List.of(desc(RtMaterialDesc.EmissionSource.NONE),
                        desc(RtMaterialDesc.EmissionSource.HEURISTIC_MASK)), Arrays.asList(null, null), List.of());
        BlockState torch = Blocks.TORCH.defaultBlockState();
        assertEquals(0.0f, materials.faceLight(0, null, torch, false), 0.0f);
        assertEquals(14.0f / 15.0f, materials.faceLight(1, null, torch, false), 0.0f);
        assertEquals(14.0f / 15.0f, materials.faceLight(2, null, torch, false), 0.0f, "not in the snapshot: an entity's");
        assertEquals(0.0f, materials.faceLight(1, null, null, false), 0.0f);
        BlockState repeater = Blocks.REPEATER.defaultBlockState().setValue(BlockStateProperties.POWERED, true);
        assertEquals(0.0f, materials.faceLight(1, null, repeater, false), 0.0f, "only its torches do");
        assertEquals(1.0f, materials.faceLight(0, null, null, true), 0.0f, "the model says it glows");
    }

    private static RtMaterialDesc desc(RtMaterialDesc.EmissionSource source) {
        return new RtMaterialDesc(0, RtMaterialDesc.Source.NEUTRAL, 0, 1, 0, 1, 0, source, 0.0f,
                RtMaterialDesc.EmissionSummary.NONE);
    }
}
