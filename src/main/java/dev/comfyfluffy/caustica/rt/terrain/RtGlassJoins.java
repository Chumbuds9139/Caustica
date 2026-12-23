package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.rt.RtCoplanarQuads;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CrossCollisionBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.world.level.block.WaterloggedTransparentBlock;
import net.minecraft.world.level.block.state.BlockState;

/** Where the glass of a block goes on in the blocks around it. */
final class RtGlassJoins implements RtConnectedGlass.Joins {
    private final BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
    private BlockGetter view;
    private BlockPos pos;
    private BlockState state;
    private boolean pane;
    /** Of a glass block: the side that the face is on. */
    private Direction face;
    /** Of a pane: the direction in which the arm that the face belongs to reaches out, or null for the post. */
    private Direction arm;

    /** Whether these blocks are glass: full ones, or panes. Their see-through faces are what is meant. */
    static boolean isGlass(Block block) {
        return block instanceof IronBarsBlock
                || block instanceof TransparentBlock && !(block instanceof WaterloggedTransparentBlock); // copper grates
    }

    /** Whether the face is one of the two large ones of a pane, which is an eighth of a block thick, and not an edge. */
    static boolean isSideOfPane(BlockState state, RtCoplanarQuads.Quad q, float originX, float originZ) {
        if (!(state.getBlock() instanceof IronBarsBlock) || Math.abs(q.ny) > 0.5f) {
            return false;
        }
        float fromMiddle = Math.abs(q.nx) > 0.5f ? q.x[0] - originX - 0.5f : q.z[0] - originZ - 0.5f;
        return Math.abs(fromMiddle) < 0.1f;
    }

    /** Look at a face of the glass at {@code pos}. The origin is that of the block in the quad's coordinates. */
    void look(BlockGetter view, BlockPos pos, BlockState state, RtCoplanarQuads.Quad q,
              float originX, float originZ) {
        this.view = view;
        this.pos = pos;
        this.state = state;
        pane = state.getBlock() instanceof IronBarsBlock;
        face = Direction.getApproximateNearest(q.nx, q.ny, q.nz);
        float x = 0.0f, z = 0.0f;
        for (int k = 0; k < 4; k++) {
            x += q.x[k] / 4;
            z += q.z[k] / 4;
        }
        arm = pane ? arm(x - originX - 0.5f, z - originZ - 0.5f) : null;
    }

    /** The arm of a pane that has something in the middle at this distance from the middle of the block. */
    private static Direction arm(float x, float z) {
        float ax = Math.abs(x), az = Math.abs(z);
        if (Math.max(ax, az) < 0.1f) { // the post is an eighth of a block wide
            return null;
        }
        return ax > az ? x > 0.0f ? Direction.EAST : Direction.WEST : z > 0.0f ? Direction.SOUTH : Direction.NORTH;
    }

    /**
     * Whether the face is the top or the bottom of a pane that goes on there. Vanilla draws the edges of both, in the
     * middle of the glass.
     */
    boolean betweenPanes(RtCoplanarQuads.Quad q, float originY) {
        if (!pane || face.getAxis().isHorizontal()) {
            return false;
        }
        float border = originY + (face == Direction.UP ? 1.0f : 0.0f);
        return Math.abs(q.y[0] - border) < 0.01f && side(face);
    }

    @Override
    public boolean side(Direction toward) {
        BlockState next = view.getBlockState(at.setWithOffset(pos, toward));
        if (next.getBlock() != state.getBlock()) {
            return false;
        }
        if (!pane) {
            return showsFace(next);
        }
        return toward.getAxis().isHorizontal() ? hasArm(next, toward.getOpposite()) : arm == null || hasArm(next, arm);
    }

    @Override
    public boolean corner(Direction one, Direction other) {
        BlockState next = view.getBlockState(at.setWithOffset(pos, one).move(other));
        if (next.getBlock() != state.getBlock()) {
            return false;
        }
        return pane ? hasArm(next, (one.getAxis().isHorizontal() ? one : other).getOpposite()) : showsFace(next);
    }

    /** Whether the face of the same side is to be seen on the block that {@link #at} is at. */
    private boolean showsFace(BlockState next) {
        return Block.shouldRenderFace(next, view.getBlockState(at.move(face)), face);
    }

    private static boolean hasArm(BlockState pane, Direction toward) {
        return pane.getValue(CrossCollisionBlock.PROPERTY_BY_DIRECTION.get(toward));
    }
}
