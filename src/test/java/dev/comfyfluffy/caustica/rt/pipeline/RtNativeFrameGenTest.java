package dev.comfyfluffy.caustica.rt.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** native_fg_interp.comp: which surface is at a place between two pictures, along one line of pixels. */
class RtNativeFrameGenTest {
    private static final int WIDTH = 200;
    private static final int[] STARTS = {0, 5, -5, 12, -12};
    private static final double LEFT = 0.5; // half way

    /** A wall that stands still (depth 0.01) with a post, 6 wide and nearer, at {@code post} in the current picture. */
    private static double motion(double x, int post, double postMotion) {
        int i = Math.clamp((int) Math.floor(x), 0, WIDTH - 1);
        return i >= post && i < post + 6 ? postMotion : 0.0;
    }

    private static double depth(double x, int post) {
        return motion(x, post, 1.0) != 0.0 ? 0.1 : 0.01;
    }

    /** The search of the shader: motion of the surface seen at x, or NaN when the current picture does not have it. */
    private static double seen(double x, int post, double postMotion) {
        boolean found = false;
        double nearest = -1.0;
        double seen = Double.NaN;
        for (int start : STARTS) {
            double m = motion(x + start, post, postMotion);
            if (found && Math.abs(m - seen) * LEFT < 1.0) {
                continue;
            }
            for (int i = 0; i < 3; i++) {
                m = motion(x - m * LEFT, post, postMotion);
            }
            double its = motion(x - m * LEFT, post, postMotion);
            double itsDepth = depth(x - m * LEFT, post);
            if (Math.abs(its - m) * LEFT < 1.0 && itsDepth > nearest) {
                found = true;
                nearest = itsDepth;
                seen = its;
            }
        }
        return seen;
    }

    @Test
    void aPostThatPassesAWallStandsHalfWay() {
        // It was at 100 and is at 110 now: motion says previous minus current, so -10.
        for (int i = 60; i < 160; i++) {
            double motion = seen(i + 0.5, 110, -10.0);
            boolean onPost = i >= 105 && i < 111;
            if (onPost) {
                assertEquals(-10.0, motion, "the post belongs at pixel " + i);
            } else if (i < 110 || i >= 116) {
                assertEquals(0.0, motion, "the wall is seen at pixel " + i);
            } else {
                // Covered by the post in the current picture: only the previous one shows the wall here.
                assertTrue(Double.isNaN(motion), "covered in the current picture at pixel " + i);
            }
        }
    }

    @Test
    void theShaderSearchesTheSameWayAndGetsAllItsImages() throws IOException {
        String shader = Files.readString(Path.of("shaders/display/native_fg_interp.comp")).replaceAll("\\s+", " ");
        assertTrue(shader.contains("vec2(5.0, 0.0), vec2(-5.0, 0.0)"));
        assertTrue(shader.contains("vec2(12.0, 0.0), vec2(-12.0, 0.0)"));
        assertTrue(shader.contains("const int STEPS = 3;"));
        assertTrue(shader.contains("m = motionAt(here - m * left);"));
        assertTrue(shader.contains("if (length(itsMotion - m) * left < 1.0 && itsDepth > nearest) {"));
        assertTrue(shader.contains("if (found && length(m - seen) * left < 1.0) { continue;"));
        // Sky has a depth of 0, or a hair below: it is not hidden by itself.
        assertTrue(shader.contains("max(nearest, 0.0) * NEARER + 1.0e-5"));

        String pipeline = Files.readString(
                Path.of("src/main/java/dev/comfyfluffy/caustica/rt/pipeline/RtNativeFrameGenPipeline.java"));
        int types = pipeline.split("VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE", -1).length - 1;
        assertEquals(6, types);
        for (int binding = 0; binding < types; binding++) {
            assertTrue(shader.contains("layout(binding = " + binding + ","), "binding " + binding);
        }
    }
}
