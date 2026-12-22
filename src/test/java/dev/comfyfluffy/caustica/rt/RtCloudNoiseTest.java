package dev.comfyfluffy.caustica.rt;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The tables behind the volumetric clouds. A mistake in them shows as a seam, a grid or an empty sky in the
 * game and nowhere else, so what the shader takes for granted is measured on the bytes that are uploaded.
 */
final class RtCloudNoiseTest {
    private static final Path CLOUDS = repoRoot().resolve("shaders/world/clouds.slang");
    private static final int SIZE = RtCloudNoise.LATTICE_SIZE;
    private static final int XZ = RtCloudNoise.VOLUME_XZ;
    private static final int Y = RtCloudNoise.VOLUME_Y;

    private static RtCloudNoise.Tables tables;

    @BeforeAll
    static void computeTables() {
        tables = RtCloudNoise.take();
    }

    /** Sizes that are written on both sides. */
    @Test
    void shaderReadsTheTablesAtTheirSize() throws IOException {
        String shader = Files.readString(CLOUDS);
        assertEquals(SIZE, constant(shader, "CLOUD_PERIOD_CELLS"));
        assertEquals(RtCloudNoise.VOLUME_XZ_BLOCKS, constant(shader, "CLOUD_VOLUME_XZ_BLOCKS"));
        assertEquals(RtCloudNoise.VOLUME_Y_BLOCKS, constant(shader, "CLOUD_VOLUME_Y_BLOCKS"));
        assertEquals(SIZE * SIZE * 4, tables.latticeA().length);
        assertEquals(SIZE * SIZE * 4, tables.latticeB().length);
        assertEquals(XZ * Y * XZ * 2, tables.volume().length);
    }

    /** A cell size that does not fit the volume would leave a seam where the volume repeats. */
    @Test
    void everyCellSizeFitsTheVolume() {
        int[] acrossBlocks = {RtCloudNoise.BROAD_XZ, RtCloudNoise.LOBE_XZ, RtCloudNoise.DETAIL_XZ};
        int[] upBlocks = {RtCloudNoise.BROAD_Y, RtCloudNoise.LOBE_Y, RtCloudNoise.DETAIL_Y};
        for (int i = 0; i < acrossBlocks.length; i++) {
            assertEquals(0, acrossBlocks[i] % 2 + upBlocks[i] % 2, "the second octave needs cells of half the size");
            assertEquals(0, RtCloudNoise.VOLUME_XZ_BLOCKS % acrossBlocks[i]);
            assertEquals(0, RtCloudNoise.VOLUME_Y_BLOCKS % upBlocks[i]);
        }
    }

    /** Every field is random: all values equally common, and neither neighbours nor fields alike. */
    @Test
    void latticeFieldsAreUniformAndUnrelated() {
        for (byte[] table : new byte[][] {tables.latticeA(), tables.latticeB()}) {
            for (int field = 0; field < 4; field++) {
                double sum = 0.0;
                double squares = 0.0;
                double withNextCell = 0.0;
                double withNextField = 0.0;
                int cells = SIZE * SIZE;
                for (int i = 0; i < cells; i++) {
                    double value = centred(table, i * 4 + field);
                    sum += value;
                    squares += value * value;
                    withNextCell += value * centred(table, (i + 1) % cells * 4 + field);
                    withNextField += value * centred(table, i * 4 + (field + 1) % 4);
                }
                assertEquals(0.0, sum / cells, 0.005, "mean of field " + field);
                assertEquals(1.0 / 12.0, squares / cells, 0.001, "spread of field " + field);
                assertEquals(0.0, withNextCell / cells * 12.0, 0.01, "field " + field + " against the next cell");
                assertEquals(0.0, withNextField / cells * 12.0, 0.01, "field " + field + " against the next field");
            }
        }
    }

    /**
     * The volume is smooth, also across the edges where it repeats: the step from the last texel to the first
     * is as small as any other.
     */
    @Test
    void volumeRepeatsWithoutASeam() {
        for (int channel = 0; channel < 2; channel++) {
            double[] inside = new double[3];
            double[] across = new double[3];
            for (int a = 0; a < XZ; a++) {
                for (int b = 0; b < XZ; b++) {
                    inside[0] += Math.abs(texel(100, a % Y, b, channel) - texel(101, a % Y, b, channel));
                    across[0] += Math.abs(texel(XZ - 1, a % Y, b, channel) - texel(0, a % Y, b, channel));
                    inside[1] += Math.abs(texel(a, 20, b, channel) - texel(a, 21, b, channel));
                    across[1] += Math.abs(texel(a, Y - 1, b, channel) - texel(a, 0, b, channel));
                    inside[2] += Math.abs(texel(b, a % Y, 100, channel) - texel(b, a % Y, 101, channel));
                    across[2] += Math.abs(texel(b, a % Y, XZ - 1, channel) - texel(b, a % Y, 0, channel));
                }
            }
            for (int axis = 0; axis < 3; axis++) {
                assertTrue(across[axis] < inside[axis] * 1.4,
                        "channel " + channel + " jumps where the volume repeats along axis " + axis + ": "
                                + across[axis] + " against " + inside[axis] + " inside");
                assertTrue(inside[axis] / (XZ * XZ) < 0.1, "channel " + channel + " is not smooth");
            }
        }
    }

    /**
     * How much of the volume becomes cloud follows from how its values are spread, so a change to the noise
     * that moves them also changes the coverage every slider position gives.
     */
    @Test
    void shapeKeepsItsDistribution() {
        int texels = XZ * Y * XZ;
        double[] mean = new double[2];
        double[] squares = new double[2];
        for (int i = 0; i < texels; i++) {
            for (int channel = 0; channel < 2; channel++) {
                double value = (tables.volume()[i * 2 + channel] & 255) / 255.0;
                mean[channel] += value / texels;
                squares[channel] += value * value / texels;
            }
        }
        assertEquals(0.485, mean[0], 0.02, "mean of the shape");
        assertEquals(0.088, Math.sqrt(squares[0] - mean[0] * mean[0]), 0.01, "spread of the shape");
        assertEquals(0.53, mean[1], 0.03, "mean of the erosion distance");
    }

    private static double centred(byte[] table, int at) {
        return ((table[at] & 255) + 0.5) / 256.0 - 0.5;
    }

    private static double texel(int x, int y, int z, int channel) {
        return (tables.volume()[((z * Y + y) * XZ + x) * 2 + channel] & 255) / 255.0;
    }

    private static double constant(String shader, String name) {
        var match = Pattern.compile("public static const \\w+\\s+" + name + "\\s*=\\s*([\\d.]+);").matcher(shader);
        assertTrue(match.find(), "clouds.slang must declare " + name);
        return Double.parseDouble(match.group(1));
    }

    private static Path repoRoot() {
        for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            if (Files.isDirectory(dir.resolve("shaders/world"))) {
                return dir;
            }
        }
        throw new IllegalStateException("could not locate the repository root");
    }
}
