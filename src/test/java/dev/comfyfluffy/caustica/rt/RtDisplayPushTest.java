package dev.comfyfluffy.caustica.rt;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The display pass gets its settings as bare numbers: what {@code RtDisplayPipeline} writes is what the shader reads. */
final class RtDisplayPushTest {
    @Test
    void everySettingIsWhereTheShaderReadsIt() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        while (!Files.isDirectory(root.resolve("shaders/display"))) {
            root = root.getParent();
        }
        String shader = Files.readString(root.resolve("shaders/display/display.comp"));
        String pipeline = Files.readString(root.resolve(
                "src/main/java/dev/comfyfluffy/caustica/rt/pipeline/RtDisplayPipeline.java"));

        Matcher block = Pattern.compile("uniform Push \\{(.*?)\\} pc;", Pattern.DOTALL).matcher(shader);
        assertTrue(block.find());
        List<String> read = new ArrayList<>();
        Matcher field = Pattern.compile("(?m)^\\s*(int|float) (\\w+);").matcher(block.group(1));
        while (field.find()) {
            read.add(field.group(1) + " " + field.group(2));
        }
        List<String> written = new ArrayList<>();
        Matcher put = Pattern.compile("push\\.put(Int|Float)\\((\\d+), (\\w+)").matcher(pipeline);
        while (put.find()) {
            assertEquals(4 * written.size(), Integer.parseInt(put.group(2)), "offset of " + put.group(3));
            written.add(put.group(1).toLowerCase(Locale.ROOT) + " " + put.group(3));
        }
        assertEquals(read, written);
        assertTrue(pipeline.contains("PUSH_BYTES = " + read.size() + " * Integer.BYTES;"));
    }
}
