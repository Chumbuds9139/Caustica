package dev.comfyfluffy.caustica.rt.terrain;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidModel;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.FluidStateModelSet;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.function.Predicate;

/**
 * Custom fluid mesher used in place of vanilla {@link FluidRenderer} for every fluid in the RT terrain
 * pipeline. Adapted from {@code FluidRenderer.tesselate} (26.2), keeping its corner-height averaging
 * and flow-direction UVs, but fixing three habits that are invisible in a backface-culled rasterizer
 * and actively wrong once every emitted triangle is a real path-traced dielectric interface:
 *
 * <ul>
 *   <li><b>No back faces.</b> Vanilla doubles the top face when {@code shouldRenderBackwardUpFace} and
 *       doubles every non-overlay side face unconditionally, relying on backface culling to hide one
 *       copy. We trace both sides of every triangle, so this doubled the water prim count and any-hit
 *       shadow work, and (with a duplicated, oppositely-wound copy at the same position) made the
 *       geometric normal ambiguous for medium tracking.
 *   <li><b>No water face against glass.</b> Vanilla draws a fluid's face against every block it can be
 *       seen through — glass, stained glass, tinted glass, ice, slime, honey. For water each one is a
 *       spurious water→air interface (an underwater glass structure reads as an air-filled dome: Fresnel +
 *       total internal reflection at grazing angles, absorption ending where it shouldn't). The glass has
 *       a face of its own there, and that one is the boundary ({@link #hides}). Blocks with holes (leaves,
 *       doors, grates) are no such boundary, nor is anything one for lava, which is not looked through:
 *       behind those the fluid keeps its face, or it is not to be seen at all.
 *   <li><b>Full height under a ceiling that hides it.</b> Vanilla's {@code getHeight} only reports 1.0
 *       when the block above is the same fluid; a source block covered by an ordinary solid or a glass
 *       ceiling still reports {@code getOwnHeight()} (8/9), and its own occlusion special-case for the
 *       UP direction requires height==1.0 <em>and</em> a full occluder before it will cull that top
 *       face — so a covered fluid cell always gets a phantom top face (and, on the sides, a thin
 *       uncovered sliver up to y=1) that is merely invisible in vanilla (backface-culled from below, and
 *       no camera can be above an opaque ceiling to see the front). Here, a cell hidden from above
 *       (for water, by a glass ceiling too) reports height 1.0, matching the same-fluid-above rule and
 *       removing both the phantom face and the sliver.
 *   <li><b>Exact coordinates, except where something touches.</b> Vanilla draws all side faces 0.001
 *       inside the block. A ray needs that only where the face shares its place with another one, and
 *       there it matters which comes first: see {@link #reach}.
 * </ul>
 *
 * Per-vertex cardinal lighting and the leaves/glass overlay sprite are also dropped: {@link RtTerrain}'s
 * {@code FluidCapture} never reads the light/overlay/normal fields of the vertices it is handed (it
 * computes its own geometric normal and derives the water tint by averaging the raw per-vertex colour),
 * so there is nothing downstream to feed them for.
 *
 * <p>Since 26.4 vanilla's {@code FluidRenderer.Output} takes whole {@code BakedQuad}s rather than handing
 * out a {@code VertexConsumer}; this mesher never shared that path, so it now writes straight into the
 * capture's {@code VertexConsumer}. The emitted geometry is unchanged from 26.3.
 */
final class RtFluidMesher {
    /** {@link #reach} of a face that is not drawn. */
    static final float NO_FACE = Float.NaN;
    /**
     * Distance between a fluid's face and the face of a block in the same place. More than the 0.005 blocks by
     * which a ray leaves a water face (SURF_BIAS in world_core.slang), or that ray would step over the block's.
     */
    static final float CONTACT_GAP = 0.01f;

    private RtFluidMesher() {
    }

    private static boolean isNeighborSameFluid(FluidState fluidState, FluidState neighborFluidState) {
        return neighborFluidState.getType() == fluidState.getType();
    }

    /** Unchanged from vanilla: does THIS cell's own block state (a waterlogged partial block sharing
     *  the cell with the fluid) occlude the fluid's own face in {@code direction}? Only matters for
     *  waterlogged stairs/slabs/etc., which are solid-ish and already have a real occlusion shape. */
    private static boolean isFaceOccludedBySelf(BlockState state, Direction direction) {
        VoxelShape occluder = state.getFaceOcclusionShape(direction);
        if (occluder == Shapes.empty()) {
            return false;
        } else if (occluder == Shapes.block()) {
            return true;
        } else {
            VoxelShape shape = Shapes.box(0.0, 0.0, 0.0, 1.0, 1.0, 1.0);
            return Shapes.blockOccludes(shape, occluder, direction.getOpposite());
        }
    }

    private static boolean shouldRenderFace(FluidState fluidState, BlockState blockState, Direction direction,
                                            FluidState neighborFluidState) {
        return !isNeighborSameFluid(fluidState, neighborFluidState) && !isFaceOccludedBySelf(blockState, direction);
    }

    /**
     * Is a fluid's face towards {@code neighborState}, up to {@code height}, not to be drawn? Either the
     * neighbour hides it, as vanilla has it, or the fluid is water and the neighbour covers the face with one
     * that is itself looked through: glass, ice, slime or honey, whose own face is the boundary then.
     */
    static boolean hides(BlockGetter level, BlockPos neighborPos, BlockState neighborState, Direction towardNeighbor,
                         float height, boolean water, Predicate<BlockState> seeThrough) {
        if (towardNeighbor == Direction.UP && height < 1.0F) {
            return false; // a gap is left
        }
        VoxelShape occluder = neighborState.getFaceOcclusionShape(towardNeighbor.getOpposite());
        if (occluder == Shapes.block()) {
            return true;
        }
        VoxelShape shape = water ? neighborState.getShape(level, neighborPos) : Shapes.empty();
        if (occluder.isEmpty() && shape.isEmpty()) {
            return false;
        }
        VoxelShape face = Shapes.box(0.0, 0.0, 0.0, 1.0, height, 1.0);
        return Shapes.blockOccludes(face, occluder, towardNeighbor)
                || Shapes.blockOccludes(face, shape, towardNeighbor) && seeThrough.test(neighborState);
    }

    /**
     * How far beyond the boundary of its block a fluid's face towards {@code direction} lies, or
     * {@link #NO_FACE}.
     *
     * <p>A slab, a wall or a door beside the fluid has a face in the same place, and which of the two a ray
     * meets is up to the traversal. Seen through the water, the block must come first: were it the water's
     * face, the ray would leave the water into nothing and most of the slab was a mirror (total reflection).
     * So water reaches a little into a block that touches it; whatever of the face lies within that block is
     * never seen, the rest closes the water above the slab, and behind the leaves. A block standing in the
     * water comes first when seen from outside, where the water keeps back from it. So does lava from every
     * block, as it is only seen from outside.
     */
    static float reach(BlockGetter level, BlockPos pos, BlockState state, Direction direction, BlockState neighborState,
                       float height, boolean water, Predicate<BlockState> seeThrough) {
        BlockPos neighborPos = pos.relative(direction);
        if (hides(level, neighborPos, neighborState, direction, height, water, seeThrough)) {
            return NO_FACE;
        }
        if (touches(neighborState.getShape(level, neighborPos), direction.getOpposite())) {
            return water ? CONTACT_GAP : -CONTACT_GAP;
        }
        return touches(state.getShape(level, pos), direction) ? -CONTACT_GAP : 0.0f;
    }

    private static boolean touches(VoxelShape shape, Direction side) {
        return !shape.isEmpty() && !shape.getFaceShape(side).isEmpty();
    }

    /**
     * @param water      the fluid is looked through; false for lava
     * @param seeThrough tells the blocks whose own faces are looked through like water's
     */
    static void tesselate(BlockAndTintGetter level, BlockPos pos, VertexConsumer builder,
                          FluidStateModelSet fluidModels, BlockState blockState, FluidState fluidState,
                          boolean water, Predicate<BlockState> seeThrough) {
        BlockPos posDown = pos.below();
        BlockState blockStateDown = level.getBlockState(posDown);
        FluidState fluidStateDown = blockStateDown.getFluidState();
        BlockPos posUp = pos.above();
        BlockState blockStateUp = level.getBlockState(posUp);
        FluidState fluidStateUp = blockStateUp.getFluidState();
        BlockState blockStateNorth = level.getBlockState(pos.north());
        FluidState fluidStateNorth = blockStateNorth.getFluidState();
        BlockState blockStateSouth = level.getBlockState(pos.south());
        FluidState fluidStateSouth = blockStateSouth.getFluidState();
        BlockState blockStateWest = level.getBlockState(pos.west());
        FluidState fluidStateWest = blockStateWest.getFluidState();
        BlockState blockStateEast = level.getBlockState(pos.east());
        FluidState fluidStateEast = blockStateEast.getFluidState();
        boolean renderUp = !isNeighborSameFluid(fluidState, fluidStateUp);
        boolean renderDown = shouldRenderFace(fluidState, blockState, Direction.DOWN, fluidStateDown);
        boolean renderNorth = shouldRenderFace(fluidState, blockState, Direction.NORTH, fluidStateNorth);
        boolean renderSouth = shouldRenderFace(fluidState, blockState, Direction.SOUTH, fluidStateSouth);
        boolean renderWest = shouldRenderFace(fluidState, blockState, Direction.WEST, fluidStateWest);
        boolean renderEast = shouldRenderFace(fluidState, blockState, Direction.EAST, fluidStateEast);
        if (!(renderUp || renderDown || renderEast || renderWest || renderNorth || renderSouth)) {
            return;
        }

        FluidModel model = fluidModels.get(fluidState);
        BlockTintSource tintSource = model.tintSource();
        int tintColor = tintSource != null ? tintSource.colorInWorld(blockState, level, pos) : -1;
        Fluid type = fluidState.getType();
        float heightSelf = getHeight(level, type, pos, blockState, fluidState, water, seeThrough);
        float heightNorthEast;
        float heightNorthWest;
        float heightSouthEast;
        float heightSouthWest;
        if (heightSelf >= 1.0F) {
            heightNorthEast = 1.0F;
            heightNorthWest = 1.0F;
            heightSouthEast = 1.0F;
            heightSouthWest = 1.0F;
        } else {
            float heightNorth = getHeight(level, type, pos.north(), blockStateNorth, fluidStateNorth, water, seeThrough);
            float heightSouth = getHeight(level, type, pos.south(), blockStateSouth, fluidStateSouth, water, seeThrough);
            float heightEast = getHeight(level, type, pos.east(), blockStateEast, fluidStateEast, water, seeThrough);
            float heightWest = getHeight(level, type, pos.west(), blockStateWest, fluidStateWest, water, seeThrough);
            heightNorthEast = calculateAverageHeight(level, type, heightSelf, heightNorth, heightEast, pos.relative(Direction.NORTH).relative(Direction.EAST),
                    water, seeThrough);
            heightNorthWest = calculateAverageHeight(level, type, heightSelf, heightNorth, heightWest, pos.relative(Direction.NORTH).relative(Direction.WEST),
                    water, seeThrough);
            heightSouthEast = calculateAverageHeight(level, type, heightSelf, heightSouth, heightEast, pos.relative(Direction.SOUTH).relative(Direction.EAST),
                    water, seeThrough);
            heightSouthWest = calculateAverageHeight(level, type, heightSelf, heightSouth, heightWest, pos.relative(Direction.SOUTH).relative(Direction.WEST),
                    water, seeThrough);
        }

        float reachNorth = renderNorth ? reach(level, pos, blockState, Direction.NORTH, blockStateNorth,
                Math.max(heightNorthWest, heightNorthEast), water, seeThrough) : NO_FACE;
        float reachSouth = renderSouth ? reach(level, pos, blockState, Direction.SOUTH, blockStateSouth,
                Math.max(heightSouthEast, heightSouthWest), water, seeThrough) : NO_FACE;
        float reachWest = renderWest ? reach(level, pos, blockState, Direction.WEST, blockStateWest,
                Math.max(heightSouthWest, heightNorthWest), water, seeThrough) : NO_FACE;
        float reachEast = renderEast ? reach(level, pos, blockState, Direction.EAST, blockStateEast,
                Math.max(heightNorthEast, heightSouthEast), water, seeThrough) : NO_FACE;
        float reachDown = renderDown ? reach(level, pos, blockState, Direction.DOWN, blockStateDown,
                1.0F, water, seeThrough) : NO_FACE;

        // The box the faces are drawn on: the block, with the sides moved that share a place with something else.
        float x = pos.getX() & 15;
        float y = pos.getY() & 15;
        float z = pos.getZ() & 15;
        float west = x - orZero(reachWest);
        float east = x + 1.0F + orZero(reachEast);
        float north = z - orZero(reachNorth);
        float south = z + 1.0F + orZero(reachSouth);
        float bottom = y - orZero(reachDown);
        // The surface shares its place with nothing, so it always goes up to the edge of the block.
        float topWest = Math.min(x, west);
        float topEast = Math.max(x + 1.0F, east);
        float topNorth = Math.min(z, north);
        float topSouth = Math.max(z + 1.0F, south);
        if (renderUp && !hides(level, posUp, blockStateUp, Direction.UP,
                Math.min(Math.min(heightNorthWest, heightSouthWest), Math.min(heightSouthEast, heightNorthEast)),
                water, seeThrough)) {
            Vec3 flow = fluidState.getFlow(level, pos);
            float u00;
            float u01;
            float u10;
            float u11;
            float v00;
            float v01;
            float v10;
            float v11;
            if (flow.x == 0.0 && flow.z == 0.0) {
                TextureAtlasSprite stillSprite = model.stillMaterial().sprite();
                u00 = stillSprite.getU0();
                v00 = stillSprite.getV0();
                u01 = u00;
                v01 = stillSprite.getV1();
                u10 = stillSprite.getU1();
                v10 = v01;
                u11 = u10;
                v11 = v00;
            } else {
                float angle = (float) Mth.atan2(flow.z, flow.x) - (float) (Math.PI / 2);
                float s = Mth.sin(angle) * 0.25F;
                float c = Mth.cos(angle) * 0.25F;
                TextureAtlasSprite flowingSprite = model.flowingMaterial().sprite();
                u00 = flowingSprite.getU(0.5F + (-c - s));
                v00 = flowingSprite.getV(0.5F + (-c + s));
                u01 = flowingSprite.getU(0.5F + (-c + s));
                v01 = flowingSprite.getV(0.5F + (c + s));
                u10 = flowingSprite.getU(0.5F + (c + s));
                v10 = flowingSprite.getV(0.5F + (c - s));
                u11 = flowingSprite.getU(0.5F + (c - s));
                v11 = flowingSprite.getV(0.5F + (-c - s));
            }

            addFace(builder,
                    topWest, y + heightNorthWest, topNorth, u00, v00,
                    topWest, y + heightSouthWest, topSouth, u01, v01,
                    topEast, y + heightSouthEast, topSouth, u10, v10,
                    topEast, y + heightNorthEast, topNorth, u11, v11,
                    tintColor);
        }

        if (!Float.isNaN(reachDown)) {
            TextureAtlasSprite stillSprite = model.stillMaterial().sprite();
            float u0 = stillSprite.getU0();
            float u1 = stillSprite.getU1();
            float v0 = stillSprite.getV0();
            float v1 = stillSprite.getV1();
            addFace(builder,
                    west, bottom, north, u0, v0,
                    east, bottom, north, u1, v0,
                    east, bottom, south, u1, v1,
                    west, bottom, south, u0, v1,
                    tintColor);
        }

        for (Direction faceDir : Direction.Plane.HORIZONTAL) {
            float hh0;
            float hh1;
            float x0;
            float z0;
            float x1;
            float z1;
            boolean drawn;
            switch (faceDir) {
                case NORTH -> {
                    hh0 = heightNorthWest;
                    hh1 = heightNorthEast;
                    x0 = west;
                    x1 = east;
                    z0 = north;
                    z1 = north;
                    drawn = !Float.isNaN(reachNorth);
                }
                case SOUTH -> {
                    hh0 = heightSouthEast;
                    hh1 = heightSouthWest;
                    x0 = east;
                    x1 = west;
                    z0 = south;
                    z1 = south;
                    drawn = !Float.isNaN(reachSouth);
                }
                case WEST -> {
                    hh0 = heightSouthWest;
                    hh1 = heightNorthWest;
                    x0 = west;
                    x1 = west;
                    z0 = south;
                    z1 = north;
                    drawn = !Float.isNaN(reachWest);
                }
                case EAST -> {
                    hh0 = heightNorthEast;
                    hh1 = heightSouthEast;
                    x0 = east;
                    x1 = east;
                    z0 = north;
                    z1 = south;
                    drawn = !Float.isNaN(reachEast);
                }
                default -> throw new UnsupportedOperationException();
            }

            if (drawn) {
                TextureAtlasSprite sprite = model.flowingMaterial().sprite();
                float u0 = sprite.getU(0.0F);
                float u1 = sprite.getU(0.5F);
                float v01 = sprite.getV((1.0F - hh0) * 0.5F);
                float v02 = sprite.getV((1.0F - hh1) * 0.5F);
                float v1 = sprite.getV(0.5F);
                addFace(builder,
                        x0, y + hh0, z0, u0, v01,
                        x1, y + hh1, z1, u1, v02,
                        x1, bottom, z1, u1, v1,
                        x0, bottom, z0, u0, v1,
                        tintColor);
            }
        }
    }

    private static float orZero(float reach) {
        return Float.isNaN(reach) ? 0.0F : reach;
    }

    private static void addFace(VertexConsumer builder,
                                float x0, float y0, float z0, float u0, float v0,
                                float x1, float y1, float z1, float u1, float v1,
                                float x2, float y2, float z2, float u2, float v2,
                                float x3, float y3, float z3, float u3, float v3,
                                int color) {
        vertex(builder, x0, y0, z0, color, u0, v0);
        vertex(builder, x1, y1, z1, color, u1, v1);
        vertex(builder, x2, y2, z2, color, u2, v2);
        vertex(builder, x3, y3, z3, color, u3, v3);
    }

    private static void vertex(VertexConsumer builder,
                               float x, float y, float z, int color, float u, float v) {
        // light/overlay/normal are unused by RtTerrain.FluidCapture (it computes its own geometric
        // normal and never reads light/overlay), so these are placeholders, not vanilla's real values.
        builder.addVertex(x, y, z, color, u, v, OverlayTexture.NO_OVERLAY, 0, 0.0F, 1.0F, 0.0F);
    }

    private static float calculateAverageHeight(BlockAndTintGetter level, Fluid type, float heightSelf,
                                                float height2, float height1, BlockPos cornerPos,
                                                boolean water, Predicate<BlockState> seeThrough) {
        if (!(height1 >= 1.0F) && !(height2 >= 1.0F)) {
            float[] weightedHeight = new float[2];
            if (height1 > 0.0F || height2 > 0.0F) {
                BlockState cornerState = level.getBlockState(cornerPos);
                float heightCorner = getHeight(level, type, cornerPos, cornerState, cornerState.getFluidState(),
                        water, seeThrough);
                if (heightCorner >= 1.0F) {
                    return 1.0F;
                }

                addWeightedHeight(weightedHeight, heightCorner);
            }

            addWeightedHeight(weightedHeight, heightSelf);
            addWeightedHeight(weightedHeight, height1);
            addWeightedHeight(weightedHeight, height2);
            return weightedHeight[0] / weightedHeight[1];
        } else {
            return 1.0F;
        }
    }

    private static void addWeightedHeight(float[] weightedHeight, float height) {
        if (height >= 0.8F) {
            weightedHeight[0] += height * 10.0F;
            weightedHeight[1] += 10.0F;
        } else if (height >= 0.0F) {
            weightedHeight[0] += height;
            weightedHeight[1]++;
        }
    }

    /** Vanilla plus one addition: a cell hidden from above by anything (not just the same fluid) reports full
     *  height, so the mesh has no phantom top face / sliver under a ceiling — see the class doc's third bullet. */
    private static float getHeight(BlockAndTintGetter level, Fluid fluidType, BlockPos pos, BlockState state,
                                   FluidState fluidState, boolean water, Predicate<BlockState> seeThrough) {
        if (fluidType != fluidState.getType()) {
            return !state.isSolid() ? 0.0F : -1.0F;
        }
        BlockPos abovePos = pos.above();
        BlockState aboveState = level.getBlockState(abovePos);
        if (fluidType == aboveState.getFluidState().getType()) {
            return 1.0F;
        }
        if (hides(level, abovePos, aboveState, Direction.UP, 1.0F, water, seeThrough)) {
            return 1.0F;
        }
        return fluidState.getOwnHeight();
    }
}
