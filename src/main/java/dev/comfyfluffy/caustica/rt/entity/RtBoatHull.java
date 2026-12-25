package dev.comfyfluffy.caustica.rt.entity;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.BoatHull;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Float4;
import net.minecraft.client.model.geom.ModelPart;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * The room inside a floating boat. The water's surface goes on through it, a hand above the planks, and the game hides
 * that stretch: it draws a lid over the boat into the depth buffer alone, and the water behind it fails the depth
 * test. Rays know no such trick, so the shaders are told where the room is and let every ray through the water in it.
 */
final class RtBoatHull {
    // Takes a point of the entity's own space to 0..1 along each edge of the room.
    private final Matrix4f toRoom;

    private RtBoatHull(Matrix4f toRoom) {
        this.toRoom = toRoom;
    }

    /** From the lid that the game draws, or null if there is none in that model. */
    static RtBoatHull under(ModelPart lid, PoseStack pose) {
        RtBoatHull[] found = new RtBoatHull[1];
        lid.visit(pose, (at, path, index, cube) -> {
            if (found[0] == null) {
                found[0] = under(at.pose(), cube.minX / 16f, cube.minY / 16f, cube.minZ / 16f,
                        cube.maxX / 16f, cube.maxY / 16f, cube.maxZ / 16f);
            }
        });
        return found[0];
    }

    static RtBoatHull under(org.joml.Matrix4fc pose, float x0, float y0, float z0, float x1, float y1, float z1) {
        Vector3f corner = pose.transformPosition(x0, y0, z0, new Vector3f());
        Vector3f[] edges = {
                pose.transformDirection(x1 - x0, 0f, 0f, new Vector3f()),
                pose.transformDirection(0f, y1 - y0, 0f, new Vector3f()),
                pose.transformDirection(0f, 0f, z1 - z0, new Vector3f())};
        // The lid covers the upper half of the room; the water stands lower than that where the boat floats high.
        Vector3f height = edges[0];
        for (Vector3f edge : edges) {
            if (Math.abs(edge.y) > Math.abs(height.y)) {
                height = edge;
            }
        }
        if (height.y > 0f) {
            corner.sub(height);
        }
        height.mul(2f);
        Matrix4f room = new Matrix4f(
                edges[0].x, edges[0].y, edges[0].z, 0f,
                edges[1].x, edges[1].y, edges[1].z, 0f,
                edges[2].x, edges[2].y, edges[2].z, 0f,
                corner.x, corner.y, corner.z, 1f);
        Matrix4f toRoom = room.invertAffine();
        return toRoom.isFinite() ? new RtBoatHull(toRoom) : null;
    }

    /** For the shaders, with the entity at that place. */
    BoatHull at(float x, float y, float z) {
        return new BoatHull(
                row(toRoom.m00(), toRoom.m10(), toRoom.m20(), toRoom.m30(), x, y, z),
                row(toRoom.m01(), toRoom.m11(), toRoom.m21(), toRoom.m31(), x, y, z),
                row(toRoom.m02(), toRoom.m12(), toRoom.m22(), toRoom.m32(), x, y, z));
    }

    private static Float4 row(float a, float b, float c, float d, float x, float y, float z) {
        return new Float4(a, b, c, d - (a * x + b * y + c * z));
    }
}
