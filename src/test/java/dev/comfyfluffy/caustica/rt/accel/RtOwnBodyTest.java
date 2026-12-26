package dev.comfyfluffy.caustica.rt.accel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** The ground under the feet of the player whose own body is not seen was a black rectangle. */
class RtOwnBodyTest {
    @Test
    void onlyTheOwnBodyInFirstPersonIsHollow() {
        assertEquals(0, RtAccel.instanceFlags(RtAccel.MASK_OWN_BODY));
        for (int mask : new int[] {0xF7, 0xD7, 0x23, 0x02, 0x08, 0}) {
            assertEquals(VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR, RtAccel.instanceFlags(mask));
        }
    }

    @Test
    void everyRayThatCanMeetItLeavesItThroughItsInside() throws IOException {
        for (String file : new String[] {"trace.slang", "trace_ser.slang"}) {
            String source = Files.readString(Path.of("shaders/world", file));
            assertTrue(source.contains("TraceRay(topLevelAS, RAY_FLAGS_SECONDARY, cullMask"), file);
            assertFalse(source.contains("TraceRay(topLevelAS, RAY_FLAG_NONE, CULL_SECONDARY"), file);
        }
        assertTrue(Files.readString(Path.of("shaders/world/trace.slang")).contains(
                "RayQuery<RAY_FLAG_ACCEPT_FIRST_HIT_AND_END_SEARCH | RAY_FLAG_CULL_BACK_FACING_TRIANGLES> gv_shadowQuery;"));
    }
}
