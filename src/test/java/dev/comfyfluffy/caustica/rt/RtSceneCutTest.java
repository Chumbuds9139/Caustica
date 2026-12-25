package dev.comfyfluffy.caustica.rt;

import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RtSceneCutTest {
    private final RtSceneCut cut = new RtSceneCut();
    private final Object overworld = new Object();
    private final Object nether = new Object();

    private boolean frame(Object world, double x, double y, double z) {
        cut.frame(world, x, y, z, new Vector3f(0.0f, 0.0f, 1.0f), 0.0);
        return cut.now();
    }

    private boolean sun(double degrees) {
        cut.frame(overworld, 0.0, 64.0, 0.0, new Vector3f(0.0f, 0.0f, 1.0f), degrees);
        return cut.now();
    }

    private boolean turnedTo(double yawDegrees) {
        double yaw = Math.toRadians(yawDegrees);
        cut.frame(overworld, 0.0, 64.0, 0.0, new Vector3f((float) -Math.sin(yaw), 0.0f, (float) Math.cos(yaw)), 0.0);
        return cut.now();
    }

    @Test
    void theViewFromTheOtherSideIsACutAndLookingAroundIsNone() {
        turnedTo(0.0);
        assertFalse(turnedTo(90.0), "a hasty turn: part of the picture stays");
        assertFalse(turnedTo(180.0));
        assertTrue(turnedTo(0.0), "F5 from behind to the front");
        assertFalse(turnedTo(0.0), "only the frame after the turn");
    }

    /** What was behind the last camera must not claim to have been in the same pixel. */
    @Test
    void whatWasBehindTheCameraComesInFromOutsideThePicture() throws IOException {
        String guides = Files.readString(Path.of("shaders/world/guides.slang"));
        assertTrue(guides.contains("motion = motionFromBehind(prevClip.xy, size);"));
        assertTrue(guides.contains("prevValid ? (prevNdc - currentNdc) * 0.5 * size : motionFromBehind(prevNdc, size);"));
    }

    @Test
    void anotherTimeOfDayIsACutAndThePassingDayIsNone() {
        sun(359.0);
        assertFalse(sun(0.5), "past midnight or noon");
        assertFalse(sun(4.5));
        assertTrue(sun(184.5));
        assertFalse(sun(184.5), "only the frame after the jump");
        assertTrue(sun(90.0));
    }

    @Test
    void movingIsNoCutAndTeleportingIsOne() {
        assertTrue(frame(overworld, 1000.0, 64.0, 1000.0), "nothing came before the first frame");
        assertFalse(frame(overworld, 1000.0, 64.0, 1000.0));
        assertFalse(frame(overworld, 1020.0, 70.0, 1000.0), "a slow frame at full elytra speed");
        assertTrue(frame(overworld, 1020.0, 70.0, 1040.0));
        assertFalse(frame(overworld, 1020.0, 70.0, 1040.0), "only the frame after the jump");
    }

    @Test
    void anotherWorldIsACutEvenAtTheSameSpot() {
        frame(overworld, 0.0, 64.0, 0.0);
        assertTrue(frame(nether, 0.0, 64.0, 0.0));
        assertFalse(frame(nether, 0.1, 64.0, 0.0));
        assertTrue(frame(overworld, 0.1, 64.0, 0.0));
    }

    @Test
    void aBrokenPositionIsACut() {
        frame(overworld, 0.0, 64.0, 0.0);
        assertTrue(frame(overworld, Double.NaN, 64.0, 0.0));
        assertTrue(frame(overworld, 0.0, 64.0, 0.0));
        assertFalse(frame(overworld, 0.0, 64.0, 0.0));
    }

    @Test
    void everythingWithAHistoryHearsAboutIt() throws IOException {
        String composite = Files.readString(Path.of("src/main/java/dev/comfyfluffy/caustica/rt/RtComposite.java"));
        for (String user : new String[] {"RtDlssRr", "RtFsrUpscaler", "RtXessUpscaler", "RtNrdDenoiser", "RtFsrFrameGen"}) {
            assertTrue(composite.matches("(?s).*sceneCut\\.now\\(\\)\\) \\{\\s+" + user + "\\.INSTANCE\\.requestReset\\(\\);.*"),
                    user + " is not told about cuts");
        }
        assertTrue(composite.contains("svgfReset = !svgfHasHistory || sceneCut.now()"));
    }
}
