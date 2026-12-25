package dev.comfyfluffy.caustica.client;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A slider ends where its setting does. Beyond that the setting is clamped: the HDR sliders went to 1000 and 10000 nits,
 * the settings to 500 and 5000, so half of each did nothing.
 */
class RtVideoOptionsRangeTest {
    private static final Path SOURCES = Path.of("src/main/java/dev/comfyfluffy/caustica");
    private static final Pattern OPTION = Pattern.compile(
            "static OptionInstance<Integer> (\\w+)\\(\\) \\{(.*?)\\n    }\\n", Pattern.DOTALL);
    private static final Pattern SETTING = Pattern.compile("CausticaConfig\\.Rt\\.(\\w+)\\.(\\w+)");
    private static final Pattern RANGE = Pattern.compile("IntRange\\((-?\\d+), (-?\\d+)\\)");
    private static final Pattern SCALE = Pattern.compile("setting\\.set\\(\\w+ / (\\d+)\\.0f\\)");
    private static final Pattern PLAIN = Pattern.compile("setting\\.set\\(\\w+\\.floatValue\\(\\)\\)|setting::set");

    @Test
    void slidersCoverExactlyWhatTheirSettingsAllow() throws IOException {
        String options = Files.readString(SOURCES.resolve("client/RtVideoOptions.java"));
        String config = Files.readString(SOURCES.resolve("CausticaConfig.java"));
        int compared = 0;
        Matcher option = OPTION.matcher(options);
        while (option.find()) {
            String body = option.group(2);
            Matcher setting = SETTING.matcher(body);
            Matcher range = RANGE.matcher(body);
            Matcher scale = SCALE.matcher(body);
            boolean scaled = scale.find();
            if (!setting.find() || !range.find() || !scaled && !PLAIN.matcher(body).find()) {
                continue;
            }
            Matcher limits = Pattern.compile("class " + setting.group(1) + " \\{.*?\\b" + setting.group(2)
                    + "\\s*=\\s*\\w+\\(\"[^\"]*\",\\s*\"[^\"]*\",\\s*[^,;]+,\\s*(-?[\\d.]+)f?,\\s*(-?[\\d.]+)f?\\);",
                    Pattern.DOTALL).matcher(config);
            if (!limits.find()) {
                continue;
            }
            double unit = scaled ? Double.parseDouble(scale.group(1)) : 1.0;
            assertEquals(Double.parseDouble(limits.group(1)), Integer.parseInt(range.group(1)) / unit, 1e-6,
                    option.group(1) + " starts elsewhere than its setting");
            assertEquals(Double.parseDouble(limits.group(2)), Integer.parseInt(range.group(2)) / unit, 1e-6,
                    option.group(1) + " ends elsewhere than its setting");
            compared++;
        }
        assertTrue(compared >= 8, "only " + compared + " sliders found, the pattern no longer fits the code");
    }
}
