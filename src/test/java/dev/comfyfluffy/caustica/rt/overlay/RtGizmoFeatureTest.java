package dev.comfyfluffy.caustica.rt.overlay;

import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class RtGizmoFeatureTest {
    private final RtGizmoFeature.Shapes shapes = new RtGizmoFeature.Shapes(100, 64, -100);

    private float[] of(RtGizmoFeature.Look look) {
        return shapes.vertices.get(look).toFloatArray();
    }

    @Test
    void linesOfOneLookGoTogether() {
        shapes.addLine(new Vec3(100, 64, -100), new Vec3(101, 64, -100), 0xFFFF0000, 2f);
        shapes.addLine(new Vec3(100, 65, -100), new Vec3(100, 66, -99), 0xFF00FF00, 2f);
        shapes.addLine(new Vec3(100, 64, -98), new Vec3(100, 63, -98), 0xFFFF0000, 2f);
        assertEquals(2, shapes.vertices.size());
        assertArrayEquals(new float[]{0, 0, 0, 1, 0, 0, 0, 0, 2, 0, -1, 2},
                of(new RtGizmoFeature.Look(0xFFFF0000, 2f, true, false)));
        shapes.seeThrough = true;
        shapes.addLine(new Vec3(100, 64, -100), new Vec3(101, 64, -100), 0xFFFF0000, 2f);
        assertEquals(3, shapes.vertices.size());
    }

    @Test
    void surfacesBecomeTriangles() {
        Vec3 a = new Vec3(100, 64, -100), b = new Vec3(101, 64, -100), c = new Vec3(101, 65, -100), d = new Vec3(100, 65, -100);
        shapes.addQuad(a, b, c, d, 0x80FFFFFF);
        float[] quad = of(new RtGizmoFeature.Look(0x80FFFFFF, 1f, false, false));
        assertEquals(6 * 3, quad.length);
        shapes.addTriangleFan(new Vec3[]{a, b, c, d}, 0x40FFFFFF);
        assertArrayEquals(quad, of(new RtGizmoFeature.Look(0x40FFFFFF, 1f, false, false)));
    }

    @Test
    void whatCannotBeSeenIsLeftOut() {
        shapes.addLine(Vec3.ZERO, new Vec3(1, 0, 0), 0x00FFFFFF, 1f);
        assertEquals(0, shapes.vertices.size());
    }
}
