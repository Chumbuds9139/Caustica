package dev.comfyfluffy.caustica.rt;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code lampStandingOff} in lighting.slang: bounced light sees a wider, dimmer spot behind a torch, with the same total. */
final class RtLampSpreadTest {
    /** The flame of a torch on a wall is about this far from it. */
    private static final double FLAME = 0.17;

    @Test
    void aWallGetsTheSameLightWithoutTheGlaringSpot() throws IOException {
        String lighting = Files.readString(Path.of("shaders/world/lighting.slang"));
        double least = constant(lighting, "LAMP_SPREAD_MIN"), most = constant(lighting, "LAMP_SPREAD_MAX");
        double exact = total(FLAME);
        for (double spread : new double[]{least, most}) {
            double height = Math.hypot(FLAME, spread);
            assertEquals(1.0, total(height) / exact, 0.02);
            assertTrue(brightest(height) < 0.12 * brightest(FLAME));
            // A lamp out in the room lights its floor and walls as before.
            assertEquals(1.0, brightest(Math.hypot(3.0, spread)) / brightest(3.0), 0.11);
        }
    }

    /** What the camera sees keeps the lamp where it is: only light that has been scattered blurs it. */
    @Test
    void onlyScatteredLightSeesIt() throws IOException {
        String raygen = Files.readString(Path.of("shaders/world/world.rgen.slang")).replaceAll("\\s+", " ");
        assertTrue(raygen.contains("float spread = path.scatteredRough ? lampSpread(payload.hitT) : 0.0;"));
        assertTrue(raygen.contains("activeSss, spread, freshCandidates, seed, proposalSeed);"));
        assertTrue(raygen.contains("twoSidedEmitter, activeSss, spread, path.lobe == LOBE_OPEN && nrdEnabled());"));
        String lighting = Files.readString(Path.of("shaders/world/lighting.slang")).replaceAll("\\s+", " ");
        assertTrue(lighting.contains("if (spread <= 0.0) { return lamp; }"));
        // The shadow ray looks for the lamp itself, or it would pass whatever stands between the two places.
        assertTrue(lighting.contains("shot.target = s.pos;"));
    }

    private static double brightest(double height) {
        return 1.0 / (height * height);
    }

    /** All light a plane gets from a point lamp at this height, out to 60 blocks. */
    private static double total(double height) {
        double sum = 0.0, from = 0.0;
        for (double to = 0.001; to < 60.0; from = to, to *= 1.01) {
            double r = 0.5 * (from + to), d2 = r * r + height * height;
            sum += height / (d2 * Math.sqrt(d2)) * Math.PI * (to * to - from * from);
        }
        return sum;
    }

    private static double constant(String source, String name) {
        Matcher m = Pattern.compile(name + " = ([0-9.]+);").matcher(source);
        assertTrue(m.find(), name);
        return Double.parseDouble(m.group(1));
    }
}
