package dev.comfyfluffy.caustica.rt;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The light cache's buffer is laid out by {@code sharc.slang} and allocated by {@link RtSharc}: they have to agree. */
final class RtSharcTest {
    private static final Path SHADERS = shaders();

    @Test
    void theBufferHoldsAllFourArrays() throws IOException {
        String source = Files.readString(SHADERS.resolve("sharc.slang"));
        assertTrue(source.contains("sharcKeys(uint64_t buffer) { return DevicePtr<uint>(buffer); }"));
        int seen = offset(source, "sharcSeen");
        int light = offset(source, "sharcLight");
        int sums = offset(source, "sharcSums");
        assertEquals(4, seen, "behind a uint per slot");
        assertEquals(seen + 4, light, "behind another");
        assertEquals(light + 16, sums, "behind a float4");
        assertEquals(sums + 16, RtSharc.SLOT_BYTES, "and a uint4 at the end");
        assertEquals(RtSharc.BUCKET, number(source, "uint SHARC_BUCKET = (\\d+)u;"));
        // Every array but the first starts where a float4 may.
        assertEquals(0, seen * RtSharc.BUCKET % 16);
        assertEquals(0, light * RtSharc.BUCKET % 16);
        assertEquals(0, sums * RtSharc.BUCKET % 16);
    }

    /** A sum that ran over would start again at zero: a black blot, or a coloured one. */
    @Test
    void noSumCanOverflow() throws IOException {
        String source = Files.readString(SHADERS.resolve("sharc.slang"));
        double visits = number(source, "uint +SHARC_MOST_VISITS = (\\d+)u;");
        double brightest = number(source, "float SHARC_BRIGHTEST = (\\d+)\\.0;");
        double units = number(source, "float SHARC_UNITS = (\\d+)\\.0;");
        // The surface's own light, and while it is among the last two that of the next two surfaces and the haze
        // before each.
        assertTrue(visits * 5 * (brightest * units + 0.5) < 0x1p32, "a sum of " + visits * 5 * brightest * units);
        String resolve = Files.readString(SHADERS.resolve("sharc_resolve.comp.slang"));
        assertTrue(number(resolve, "uint WANTED_VISITS = (\\d+)u;") <= visits / 2,
                "a frame that brings twice as many as the last loses none");
    }

    /**
     * An entry's light is taken for the same on all sides. Walls that shine toward the camera, as down a tunnel with a
     * lamp at its end, would otherwise light the whole tunnel, and more so the straighter the camera looks at them.
     */
    @Test
    void theGlossTheCameraSeesStaysOut() throws IOException {
        String source = Files.readString(SHADERS.resolve("world.rgen.slang"));
        assertTrue(source.contains("reflected += (isMetal ? brdfDiff + brdfSpec : brdfDiff) * arriving;"), "sun");
        assertTrue(source.contains("reflected += isMetal ? lamp : lamp - lampSpecular;"), "lamps");
        assertTrue(source.contains("path.updatesSharc || (path.lobe == LOBE_OPEN && nrdEnabled())"),
                "and the lamps' gloss is known for every path that updates the cache");
        int glossLobe = source.indexOf("if (rndf(seed) < ps) {");
        int forgets = source.indexOf("sharcForgetLast(sharcState);");
        assertTrue(glossLobe > 0 && forgets > glossLobe && forgets - glossLobe < 120, "nor what lies behind it");
    }

    /** What the pass is told goes into a push constant block without names: order and types have to match. */
    @Test
    void theResolvePassReadsWhatIsPushed() throws IOException {
        String shader = Files.readString(SHADERS.resolve("sharc_resolve.comp.slang"));
        Matcher block = Pattern.compile("struct ResolvePush \\{(.*?)\\};", Pattern.DOTALL).matcher(shader);
        assertTrue(block.find());
        assertEquals("uint64_t buffer uint slots uint frame float kept uint lifetime",
                block.group(1).replaceAll("//[^\n]*", "").replace(";", "").trim().replaceAll("\\s+", " "));
        String java = Files.readString(SHADERS.resolve(
                "../../src/main/java/dev/comfyfluffy/caustica/rt/pipeline/RtSharcResolvePipeline.java"));
        assertTrue(java.contains("PUSH_BYTES = 24;"));
        assertTrue(java.contains("push.putLong(0, buffer).putInt(8, slots).putInt(12, frame).putFloat(16, kept)"
                + ".putInt(20, lifetime);"));
    }

    @Test
    void theHistoryIsAWindowOfFrames() {
        assertEquals(7f / 8f, RtSharc.kept(0.125f), 1.0e-6f);
        assertEquals(1f / 2f, RtSharc.kept(0.99f), 1.0e-6f, "never less than two frames");
        assertEquals(1023f / 1024f, RtSharc.kept(0f), 1.0e-6f);
    }

    private static int offset(String source, String array) {
        return number(source, array + "\\(uint64_t buffer, uint slots\\) \\{ return DevicePtr<\\w+>\\(buffer \\+ (\\d+)ull \\* slots\\); }");
    }

    private static Path shaders() {
        for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            if (Files.isDirectory(dir.resolve("shaders/world")) && Files.isDirectory(dir.resolve("src/main/java"))) {
                return dir.resolve("shaders/world");
            }
        }
        throw new IllegalStateException("could not locate the repository root");
    }

    private static int number(String source, String pattern) {
        Matcher matcher = Pattern.compile(pattern).matcher(source);
        assertTrue(matcher.find(), pattern);
        return Integer.parseInt(matcher.group(1));
    }
}
