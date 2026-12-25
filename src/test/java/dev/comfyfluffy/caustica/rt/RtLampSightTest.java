package dev.comfyfluffy.caustica.rt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** Lamps picked by how likely they can be seen ({@code lampsight.slang}). */
class RtLampSightTest {
    private static final int LAMPS = 12;
    private static final int SEEN = 2;
    private static final int CANDIDATES = 4;

    /** Mean and variance of the light a surface gets from twelve lamps of which two can be seen. */
    private static double[] light(double sightOfHidden, double sightOfSeen) {
        Random random = new Random(7);
        double sum = 0.0;
        double squares = 0.0;
        int count = 400_000;
        for (int i = 0; i < count; i++) {
            double weights = 0.0;
            int picked = 0;
            for (int c = 0; c < CANDIDATES; c++) {
                int lamp = random.nextInt(LAMPS);
                double weight = brightness(lamp) * (lamp < SEEN ? sightOfSeen : sightOfHidden) * LAMPS;
                weights += weight;
                if (random.nextDouble() * weights < weight) {
                    picked = lamp;
                }
            }
            double sight = picked < SEEN ? sightOfSeen : sightOfHidden;
            double arrives = picked < SEEN ? weights / (CANDIDATES * sight) : 0.0;
            sum += arrives;
            squares += arrives * arrives;
        }
        double mean = sum / count;
        return new double[] {mean, squares / count - mean * mean};
    }

    private static double brightness(int lamp) {
        return 1.0 + lamp % 3;
    }

    @Test
    void whatTheTableSaysChangesTheGrainAndNotTheLight() {
        double exact = brightness(0) + brightness(1);
        double[] unasked = light(1.0, 1.0);
        double[] learned = light(0.1, 1.0);
        double[] wrong = light(1.0, 0.1);
        assertEquals(exact, unasked[0], 0.06);
        assertEquals(exact, learned[0], 0.06);
        assertEquals(exact, wrong[0], 0.15);
        assertTrue(learned[1] < 0.6 * unasked[1], learned[1] + " against " + unasked[1]);
    }

    @Test
    void theTableHasTheSizeTheShaderTakesItToHave() throws IOException {
        String table = Files.readString(Path.of("shaders/world/lampsight.slang"));
        long elements = constant(table, "LAMP_SIGHT_ELEMENTS")
                + constant(table, "KNOWN_LAMP_LISTS") * constant(table, "KNOWN_LAMPS");
        assertEquals(RtComposite.LAMP_SIGHT_BYTES, elements * 4L);
    }

    private static long constant(String source, String name) {
        Matcher matcher = Pattern.compile("static const uint " + name + " = (\\d+)u;").matcher(source);
        assertTrue(matcher.find(), name);
        return Long.parseLong(matcher.group(1));
    }

    @Test
    void everyWayALampCouldHaveComeUpCounts() throws IOException {
        String lighting = Files.readString(Path.of("shaders/world/lighting.slang")).replaceAll("\\s+", " ");
        assertTrue(lighting.contains("lerp(proposalPdf(lg, rawLe, gridCell, gridCellCoord, localProbability), "
                + "known.chance(li), knownProbability)"));
        assertTrue(lighting.contains("float localProbability = float(localCandidateCount) / float(otherCandidateCount);"));
        for (int candidates = 1; candidates <= 32; candidates++) {
            assertTrue(candidates - candidates / 2 >= 1, "none is left for the lamps nobody knows");
        }
    }

    @Test
    void whateverALampIsPickedByIsDividedOutAgain() throws IOException {
        String lighting = Files.readString(Path.of("shaders/world/lighting.slang")).replaceAll("\\s+", " ");
        assertTrue(lighting.contains("float w = phat * sight / max(sourcePdf * density, 1.0e-20);"));
        assertTrue(lighting.contains("r.wSum / (r.M * r.phat * r.sight)"));
        assertTrue(lighting.contains("result.W * result.M * initial.phat * initial.sight"));
        assertTrue(lighting.contains("result.wSum / (result.M * result.phat * result.sight)"));
    }
}
