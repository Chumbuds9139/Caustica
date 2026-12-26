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

    /**
     * The list of known lamps, as lampsight.slang keeps it, among lamps that are seen with odds of 0.35, 0.25, 0.1 and,
     * for sixty of them, 0.005. A lamp that matters must never drop off it: every pixel nearby would go dark at once.
     */
    @Test
    void aLampThatMattersStaysOnTheList() throws IOException {
        String table = Files.readString(Path.of("shaders/world/lampsight.slang")).replaceAll("\\s+", " ");
        assertTrue(table.contains("return (lamp ^ (lamp >> 2u) ^ (lamp >> 5u)) & 3u;"));
        assertTrue(table.contains("list[first + i] = element + KNOWN_LAMP_ONCE;"));
        assertTrue(table.contains("list[first + i] = elementAt(row, i) - KNOWN_LAMP_ONCE;"));
        assertTrue(table.contains("else if (any(free)) { list[first + firstOf(free)] = wanted | KNOWN_LAMP_ONCE;"));
        double[] odds = {0.35, 0.6, 0.7};
        int[] lamps = new int[16], times = new int[16];
        Random random = new Random(3);
        double least = 1.0, mean = 0.0;
        int rays = 200_000, warm = 2_000;
        for (int ray = 0; ray < rays; ray++) {
            double r = random.nextDouble();
            int lamp = r < odds[0] ? 1 : r < odds[1] ? 2 : r < odds[2] ? 3 : 4 + (int) ((r - 0.7) / 0.005);
            int free = -1, at = -1, row = row(lamp);
            for (int i = 4 * row; i < 4 * row + 4; i++) {
                if (times[i] == 0) free = i;
                else if (lamps[i] == lamp) at = i;
            }
            if (at >= 0 && times[at] < 63) {
                times[at]++;
            } else if (at >= 0) {
                for (int i = 0; i < 16; i++) times[i] >>= 1;
            } else if (free >= 0) {
                lamps[free] = lamp;
                times[free] = 1;
            } else {
                times[4 * row + random.nextInt(4)]--;
            }
            if (ray >= warm) {
                double all = 0.0, first = 0.0;
                for (int i = 0; i < 16; i++) {
                    all += times[i];
                    if (lamps[i] == 1) first += times[i];
                }
                least = Math.min(least, first / all);
                mean += first / all / (rays - warm);
            }
        }
        assertTrue(least > 0.2, "at its worst " + least);
        assertTrue(mean > 0.35, "on average " + mean);
    }

    private static int row(int lamp) {
        return (lamp ^ lamp >> 2 ^ lamp >> 5) & 3;
    }

    @Test
    void lampsSideBySideSpreadOverTheRows() {
        for (int apart : new int[] {1, 2, 3, 4, 5, 6, 8, 12, 16}) {
            int[] lamps = new int[4];
            for (int i = 0; i < 1024; i++) lamps[row(i * apart)]++;
            for (int count : lamps) assertEquals(256, count, 64, "numbers " + apart + " apart");
        }
    }

    @Test
    void everyWayALampCouldHaveComeUpCounts() throws IOException {
        String lighting = Files.readString(Path.of("shaders/world/lighting.slang")).replaceAll("\\s+", " ");
        assertTrue(lighting.contains("lerp(proposalPdf(lg, rawLe, gridCell, gridCellCoord, localProbability), "
                + "knownChance, knownProbability)"));
        assertTrue(lighting.contains("knownChance = knownCandidateCount > 0u ? known.chance(li) : 0.0;"));
        assertTrue(lighting.contains("li = known.pick(rndf(proposalSeed), knownChance);"));
        assertTrue(lighting.contains("float localProbability = float(localCandidateCount) / float(otherCandidateCount);"));
        for (int candidates = 1; candidates <= 32; candidates++) {
            assertTrue(candidates - candidates / 2 >= 1, "none is left for the lamps nobody knows");
        }
    }

    @Test
    void whateverALampIsPickedByIsDividedOutAgain() throws IOException {
        String lighting = Files.readString(Path.of("shaders/world/lighting.slang")).replaceAll("\\s+", " ");
        assertTrue(lighting.contains("float w = phat * sight / max(sourcePdf * density, 1.0e-20);"));
        assertTrue(lighting.contains("wSum / (float(candidateCount) * r.phat * r.sight)"));
        assertTrue(lighting.contains("restirMaxSampleLuminance() / phat)) * M * phat * sight;"));
        assertTrue(lighting.contains("restirMaxSampleLuminance()) * seen * acceptedM;"));
        assertTrue(lighting.contains("wSum / (M * phat * sight)"));
    }
}
