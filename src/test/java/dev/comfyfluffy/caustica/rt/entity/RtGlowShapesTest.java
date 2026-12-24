package dev.comfyfluffy.caustica.rt.entity;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtGlowShapesTest {
    private static GpuTextureView texture() {
        return (GpuTextureView) Proxy.newProxyInstance(RtGlowShapesTest.class.getClassLoader(),
                new Class<?>[] {GpuTextureView.class}, (self, method, args) -> switch (method.getName()) {
                    case "equals" -> self == args[0];
                    case "hashCode" -> System.identityHashCode(self);
                    default -> null;
                });
    }

    private static void quad(RtEntityCapture capture, int slot) {
        capture.currentTexSlot = slot;
        capture.addDirectQuad(new float[] {0, 1, 1, 0}, new float[] {0, 0, 1, 1}, new float[4],
                new float[] {0, 0.5f, 0.5f, 0}, new float[] {0, 0, 0.25f, 0.25f}, 0f, 0f, 1f, -1);
    }

    @Test
    void keepsEachPartWithItsTextureAndColour() {
        GpuTextureView body = texture();
        GpuTextureView sword = texture();
        Map<Integer, GpuTextureView> slots = new HashMap<>(Map.of(3, body, 4, sword));
        RtGlowShapes shapes = new RtGlowShapes(slots::get);
        RtEntityCapture capture = new RtEntityCapture();
        quad(capture, 3);
        quad(capture, 4);
        quad(capture, 9); // its texture is gone
        shapes.add(capture, 0, 6, 0xFFFF0000, 10f, 20f, 30f);
        shapes.add(capture, 6, 18, 0xFF00FF00, 0f, 0f, 0f);

        Map<GpuTextureView, RtGlowShapes.Batch> batches = new HashMap<>();
        shapes.batches().forEach(e -> batches.put(e.getKey(), e.getValue()));
        assertEquals(2, batches.size());
        assertEquals(6, batches.get(body).colors().size());
        assertEquals(0xFFFF0000, batches.get(body).colors().getInt(5));
        assertEquals(0xFF00FF00, batches.get(sword).colors().getInt(0));
        assertEquals(6 * RtGlowShapes.VERTEX_FLOATS, batches.get(body).vertices().size());
        assertEquals(10f, batches.get(body).vertices().getFloat(0));
        assertEquals(20f, batches.get(body).vertices().getFloat(1));
        assertEquals(30f, batches.get(body).vertices().getFloat(2));
        assertFalse(shapes.isEmpty());
        shapes.clear();
        assertTrue(shapes.isEmpty());
    }

    @Test
    void slotKnowsItsTextureUntilThatIsGone() {
        RtBindlessSlotTable slots = new RtBindlessSlotTable(() -> 8);
        Object page = new Object();
        int slot = slots.perOwner(page, 0x1000L);
        assertEquals(page, slots.ownerOf(slot));
        slots.retireDeadOwners(owner -> owner == page, 1L);
        assertEquals(null, slots.ownerOf(slot));
    }
}
