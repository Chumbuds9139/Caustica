package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.rt.RtCoplanarQuads;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CrossCollisionBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtGlassJoinsTest {
    @BeforeAll
    static void blocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final class World implements BlockGetter {
        private final Map<BlockPos, BlockState> blocks = new HashMap<>();

        World put(int x, int y, int z, BlockState state) {
            blocks.put(new BlockPos(x, y, z), state);
            return this;
        }

        World put(int x, int y, int z, Block block) {
            return put(x, y, z, block.defaultBlockState());
        }

        /** What the joins of the block at the origin are, for a face with this middle that looks to this side. */
        RtGlassJoins look(float x, float y, float z, Direction side) {
            RtCoplanarQuads.Quad q = new RtCoplanarQuads.Quad();
            for (int k = 0; k < 4; k++) {
                q.x[k] = 32 + x;
                q.y[k] = 48 + y;
                q.z[k] = 64 + z;
            }
            q.nx = side.getStepX();
            q.ny = side.getStepY();
            q.nz = side.getStepZ();
            RtGlassJoins joins = new RtGlassJoins();
            joins.look(this, BlockPos.ZERO, getBlockState(BlockPos.ZERO), q, 32, 64);
            this.quad = q;
            return joins;
        }

        RtCoplanarQuads.Quad quad;

        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return blocks.getOrDefault(pos.immutable(), Blocks.AIR.defaultBlockState());
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return getBlockState(pos).getFluidState();
        }

        @Override
        public int getHeight() {
            return 384;
        }

        @Override
        public int getMinY() {
            return -64;
        }
    }

    private static BlockState pane(Block block, Direction... arms) {
        BlockState state = block.defaultBlockState();
        for (Direction arm : arms) {
            state = state.setValue(CrossCollisionBlock.PROPERTY_BY_DIRECTION.get(arm), true);
        }
        return state;
    }

    @Test
    void whatCountsAsGlass() {
        assertTrue(RtGlassJoins.isGlass(Blocks.GLASS));
        assertTrue(RtGlassJoins.isGlass(Blocks.TINTED_GLASS));
        assertTrue(RtGlassJoins.isGlass(Blocks.GLASS_PANE));
        assertFalse(RtGlassJoins.isGlass(Blocks.ICE));
        assertFalse(RtGlassJoins.isGlass(Blocks.SLIME_BLOCK));
    }

    @Test
    void theLargeFacesOfAPane() {
        World world = new World().put(0, 0, 0, pane(Blocks.STAINED_GLASS_PANE.pick(DyeColor.RED), Direction.EAST, Direction.WEST));
        world.look(0.8f, 0.5f, 0.5625f, Direction.SOUTH);
        assertTrue(isSideOfPane(world));
        world.look(0.8f, 0.5f, 0.4375f, Direction.NORTH);
        assertTrue(isSideOfPane(world));
        world.look(1, 0.5f, 0.5f, Direction.EAST);
        assertFalse(isSideOfPane(world), "the end of the arm");
        world.look(0.8f, 1, 0.5f, Direction.UP);
        assertFalse(isSideOfPane(world), "the upper edge");
        world.put(0, 0, 0, Blocks.GLASS);
        world.look(0.5f, 0.5f, 1, Direction.SOUTH);
        assertFalse(isSideOfPane(world), "a whole block");
    }

    private static boolean isSideOfPane(World world) {
        return RtGlassJoins.isSideOfPane(world.getBlockState(BlockPos.ZERO), world.quad, 32, 64);
    }

    @Test
    void aBlockJoinsItsOwnKindInTheSamePlane() {
        World world = new World().put(0, 0, 0, Blocks.GLASS).put(1, 0, 0, Blocks.GLASS).put(0, 1, 0, Blocks.GLASS)
                .put(-1, 0, 0, Blocks.TINTED_GLASS);
        RtGlassJoins south = world.look(0.5f, 0.5f, 1, Direction.SOUTH);
        assertTrue(south.side(Direction.EAST));
        assertTrue(south.side(Direction.UP));
        assertFalse(south.side(Direction.WEST), "another kind of glass");
        assertFalse(south.side(Direction.DOWN));
        assertFalse(south.corner(Direction.EAST, Direction.UP), "the inner corner of an L");
        world.put(1, 1, 0, Blocks.GLASS);
        assertTrue(south.corner(Direction.EAST, Direction.UP));

        // Where glass stands in front of the neighbour, the window ends in the corner between them.
        world.put(1, 0, 1, Blocks.GLASS);
        assertFalse(south.side(Direction.EAST));
        assertTrue(world.look(0.5f, 0.5f, 0, Direction.NORTH).side(Direction.EAST), "but not on the other side");
        world.put(1, 0, 1, Blocks.STONE);
        assertFalse(south.side(Direction.EAST), "a full block covers that face too");
    }

    @Test
    void panesJoinArmToArm() {
        World world = new World().put(0, 0, 0, pane(Blocks.GLASS_PANE, Direction.EAST, Direction.WEST))
                .put(1, 0, 0, pane(Blocks.GLASS_PANE, Direction.EAST, Direction.WEST))
                .put(-1, 0, 0, Blocks.STONE)
                .put(0, 1, 0, pane(Blocks.GLASS_PANE, Direction.EAST))
                .put(1, 1, 0, pane(Blocks.GLASS_PANE, Direction.WEST));
        RtGlassJoins east = world.look(0.8f, 0.5f, 0.56f, Direction.SOUTH);
        assertTrue(east.side(Direction.EAST));
        assertTrue(east.side(Direction.UP), "the pane above has this arm");
        assertTrue(east.corner(Direction.EAST, Direction.UP));
        assertFalse(east.side(Direction.DOWN));
        RtGlassJoins west = world.look(0.2f, 0.5f, 0.56f, Direction.SOUTH);
        assertFalse(west.side(Direction.WEST), "a wall");
        assertFalse(west.side(Direction.UP), "the pane above does not have this arm");
        assertTrue(world.look(0.5f, 0.5f, 0.56f, Direction.SOUTH).side(Direction.UP), "but it has a post");
    }

    /** Vanilla draws the upper and lower edges of panes that stand on each other: lines across the window. */
    @Test
    void noEdgesBetweenPanes() {
        BlockState both = pane(Blocks.GLASS_PANE, Direction.EAST, Direction.WEST);
        World world = new World().put(0, 0, 0, both).put(0, 1, 0, pane(Blocks.GLASS_PANE, Direction.EAST));
        assertTrue(world.look(0.8f, 1, 0.5f, Direction.UP).betweenPanes(world.quad, 48));
        assertTrue(world.look(0.5f, 1, 0.5f, Direction.UP).betweenPanes(world.quad, 48), "the post");
        assertFalse(world.look(0.2f, 1, 0.5f, Direction.UP).betweenPanes(world.quad, 48), "nothing above this arm");
        assertFalse(world.look(0.8f, 0, 0.5f, Direction.DOWN).betweenPanes(world.quad, 48), "the lower end");
        assertFalse(world.look(0.8f, 0.5f, 0.56f, Direction.SOUTH).betweenPanes(world.quad, 48));
        world.put(0, 0, 0, Blocks.GLASS).put(0, 1, 0, Blocks.GLASS);
        assertFalse(world.look(0.5f, 1, 0.5f, Direction.UP).betweenPanes(world.quad, 48), "only panes");
    }
}
