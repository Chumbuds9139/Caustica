package dev.comfyfluffy.caustica.rt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** nearLampPoint in lighting.slang: the light of a lamp stays what it was, only without the specks beside it. */
class RtNearLampTest {
    /** Point on a lamp in the plane {@code z = height} as seen from the origin, and how much likelier it was. */
    private record Aimed(double x, double y, double density) {
    }

    private static Aimed aim(double x0, double x1, double y0, double y1, double height, double u, double v) {
        double h2 = height * height;
        double left = x0 / Math.sqrt(h2 + x0 * x0);
        double right = x1 / Math.sqrt(h2 + x1 * x1);
        double near = y0 / Math.sqrt(h2 + y0 * y0);
        double far = y1 / Math.sqrt(h2 + y1 * y1);
        double before = 2.0 * Math.PI - Math.acos(far * left) - Math.acos(-left * near);
        double solidAngle = Math.acos(near * right) + Math.acos(-right * far) - before;
        double angle = u * solidAngle + before;
        double f = (-Math.cos(angle) * near - far) / Math.sin(angle);
        double cosine = Math.clamp(Math.copySign(1.0, f) / Math.sqrt(f * f + near * near), -0.9999999, 0.9999999);
        double x = Math.clamp(-cosine * height / Math.sqrt(1.0 - cosine * cosine), x0, x1);
        double column2 = x * x + h2;
        double slopeNear = y0 / Math.sqrt(column2 + y0 * y0);
        double slope = slopeNear + (y1 / Math.sqrt(column2 + y1 * y1) - slopeNear) * v;
        double y = Math.clamp(slope * Math.sqrt(column2 / Math.max(1.0 - slope * slope, 1.0e-9)), y0, y1);
        double distance2 = column2 + y * y;
        return new Aimed(x, y, (x1 - x0) * (y1 - y0) * -height / (solidAngle * distance2 * Math.sqrt(distance2)));
    }

    @Test
    void sameLightWithoutTheOutliers() {
        // The floor 3 cm from the foot of a glowstone: the lamp stands upright (x is up), the floor's normal is x.
        double height = -0.03;
        Random random = new Random(7);
        int count = 400_000;
        double evenSum = 0.0;
        double evenMax = 0.0;
        double aimedSum = 0.0;
        double aimedMax = 0.0;
        for (int i = 0; i < count; i++) {
            double u = random.nextDouble();
            double v = random.nextDouble();
            double even = light(u, v - 0.6, height);
            evenSum += even;
            evenMax = Math.max(evenMax, even);
            Aimed at = aim(0.0, 1.0, -0.6, 0.4, height, u, v);
            double aimed = light(at.x, at.y, height) / at.density;
            aimedSum += aimed;
            aimedMax = Math.max(aimedMax, aimed);
        }
        assertEquals(evenSum / count, aimedSum / count, 0.05);
        assertTrue(evenMax > 50.0, "an even choice of the point is what made the specks: " + evenMax);
        assertTrue(aimedMax < 2.0 * Math.PI, "no point can give more than a sky full of lamp: " + aimedMax);
    }

    private static double light(double x, double y, double height) {
        double distance2 = x * x + y * y + height * height;
        return x * -height / (distance2 * distance2);
    }

    @Test
    void theShaderWeighsThePointByItsDensity() throws IOException {
        String lighting = Files.readString(Path.of("shaders/world/lighting.slang"));
        assertTrue(lighting.contains("float w = phat * sight / max(sourcePdf * density, 1.0e-20);"));
        assertTrue(lighting.contains(
                "if (spread > 0.0 || !nearLampPoint(centre, halfU, halfV, hitPos, onLamp, sp, density)) {"));
    }
}
