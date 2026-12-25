package dev.comfyfluffy.caustica.rt.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import dev.comfyfluffy.caustica.rt.gen.WorldPushData.BoatHull;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Float4;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

class RtBoatHullTest {
    /** The pose AbstractBoatRenderer gives a boat with that yaw, and the lid of BoatModel.createWaterPatch(). */
    private static BoatHull boat(float yaw, float x, float y, float z) {
        Matrix4f pose = new Matrix4f().translate(0f, 0.375f, 0f)
                .rotateY((float) Math.toRadians(180f - yaw))
                .scale(-1f, -1f, 1f)
                .rotateY((float) Math.toRadians(90f))
                .translate(0f, -3f / 16f, 1f / 16f)
                .rotateX((float) Math.toRadians(90f));
        RtBoatHull hull = RtBoatHull.under(pose, -14f / 16f, -9f / 16f, -3f / 16f, 14f / 16f, 7f / 16f, 0f);
        assertNotNull(hull);
        return hull.at(x, y, z);
    }

    private static boolean inside(BoatHull hull, float x, float y, float z) {
        return unit(hull.x(), x, y, z) && unit(hull.y(), x, y, z) && unit(hull.z(), x, y, z);
    }

    private static boolean unit(Float4 row, float x, float y, float z) {
        float at = row.x() * x + row.y() * y + row.z() * z + row.w();
        return at >= 0f && at <= 1f;
    }

    @Test
    void roomReachesFromThePlanksToTheRim() {
        BoatHull hull = boat(0f, 10f, 60f, -5f);
        assertEquals(false, inside(hull, 10f, 60.15f, -5f), "in the planks");
        assertEquals(true, inside(hull, 10f, 60.2f, -5f), "just above the planks");
        assertEquals(true, inside(hull, 10f, 60.37f, -5f), "where the water stands");
        assertEquals(true, inside(hull, 10f, 60.55f, -5f), "just under the rim");
        assertEquals(false, inside(hull, 10f, 60.6f, -5f), "above the rim");
    }

    @Test
    void roomIsAsLongAndWideAsTheBoat() {
        BoatHull along = boat(0f, 0f, 0f, 0f); // looks to +z
        assertEquals(true, inside(along, 0f, 0.4f, 0.85f));
        assertEquals(false, inside(along, 0f, 0.4f, 0.95f));
        assertEquals(true, inside(along, 0.45f, 0.4f, 0f));
        assertEquals(false, inside(along, 0.6f, 0.4f, 0f));
        BoatHull across = boat(90f, 0f, 0f, 0f);
        assertEquals(true, inside(across, 0.85f, 0.4f, 0f));
        assertEquals(false, inside(across, 0f, 0.4f, 0.85f));
    }
}
