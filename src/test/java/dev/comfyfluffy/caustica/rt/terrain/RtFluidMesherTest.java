package dev.comfyfluffy.caustica.rt.terrain;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.HalfTransparentBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.WaterloggedTransparentBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RtFluidMesherTest {
    private static final float SURFACE = 8.0f / 9.0f;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** What the block models say in the game: grates have holes, glass is looked through. */
    private static boolean seeThrough(BlockState state) {
        return state.getBlock() instanceof HalfTransparentBlock
                && !(state.getBlock() instanceof WaterloggedTransparentBlock);
    }

    private static float side(BlockState own, BlockState neighbor, boolean water) {
        return RtFluidMesher.reach(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, own, Direction.EAST, neighbor, SURFACE,
                water, RtFluidMesherTest::seeThrough);
    }

    private static boolean ceiling(Block above, boolean water) {
        return RtFluidMesher.hides(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, above.defaultBlockState(), Direction.UP,
                1.0f, water, RtFluidMesherTest::seeThrough);
    }

    private static BlockState water() {
        return Blocks.WATER.defaultBlockState();
    }

    private static BlockState lava() {
        return Blocks.LAVA.defaultBlockState();
    }

    @Test
    void whatIsSolidHidesEveryFluid() {
        for (Block solid : new Block[]{Blocks.STONE, Blocks.DIRT_PATH, Blocks.FARMLAND}) {
            assertTrue(Float.isNaN(side(water(), solid.defaultBlockState(), true)), () -> solid + " and water");
            assertTrue(Float.isNaN(side(lava(), solid.defaultBlockState(), false)), () -> solid + " and lava");
        }
    }

    /** Lava under a glass floor or behind a window was neither seen nor gave any light. */
    @Test
    void lavaIsSeenThroughGlassAndWaterEndsAtIt() {
        for (Block glass : new Block[]{Blocks.GLASS, Blocks.TINTED_GLASS, Blocks.ICE, Blocks.SLIME_BLOCK,
                Blocks.HONEY_BLOCK}) {
            assertFalse(Float.isNaN(side(lava(), glass.defaultBlockState(), false)), glass::toString);
            assertFalse(ceiling(glass, false), glass::toString);
            assertTrue(Float.isNaN(side(water(), glass.defaultBlockState(), true)), glass::toString);
            assertTrue(ceiling(glass, true), glass::toString);
        }
    }

    /** These fill their block and hide nothing: the water behind them had no surface. */
    @Test
    void waterIsSeenThroughBlocksWithHoles() {
        for (Block holed : new Block[]{Blocks.OAK_LEAVES, Blocks.MANGROVE_ROOTS, Blocks.SPAWNER, Blocks.BARRIER}) {
            assertEquals(RtFluidMesher.CONTACT_GAP, side(water(), holed.defaultBlockState(), true), holed::toString);
            assertFalse(ceiling(holed, true), holed::toString);
        }
        BlockState door = Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.FACING, Direction.EAST);
        assertEquals(RtFluidMesher.CONTACT_GAP, side(water(), door, true));
        assertFalse(ceiling(Blocks.FROGSPAWN, true));
    }

    /** Of two faces in one place the one in front is the block's, from whichever side it is seen. */
    @Test
    void theBlockComesBeforeTheWaterThatTouchesIt() {
        BlockState slab = Blocks.STONE_SLAB.defaultBlockState();
        BlockState wet = slab.setValue(SlabBlock.WATERLOGGED, true);
        assertEquals(RtFluidMesher.CONTACT_GAP, side(water(), slab, true));
        assertEquals(RtFluidMesher.CONTACT_GAP, side(water(), slab.setValue(SlabBlock.TYPE, SlabType.TOP), true));
        assertEquals(RtFluidMesher.CONTACT_GAP,
                side(water(), Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.EAST), true));
        assertEquals(-RtFluidMesher.CONTACT_GAP, side(wet, Blocks.AIR.defaultBlockState(), true));
        assertEquals(-RtFluidMesher.CONTACT_GAP, side(lava(), slab, false));
    }

    @Test
    void nothingMovesWhereNothingTouches() {
        for (Block other : new Block[]{Blocks.AIR, Blocks.TORCH, Blocks.LANTERN, Blocks.CHEST}) {
            assertEquals(0.0f, side(water(), other.defaultBlockState(), true), other::toString);
            assertEquals(0.0f, side(lava(), other.defaultBlockState(), false), other::toString);
        }
    }
}
