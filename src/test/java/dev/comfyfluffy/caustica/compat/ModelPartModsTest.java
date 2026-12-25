package dev.comfyfluffy.caustica.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import org.junit.jupiter.api.Test;

class ModelPartModsTest {
    private static final Class<?>[] DRAWING = {PoseStack.class, VertexConsumer.class, int.class, int.class, int.class};

    @Test
    void knowsWhoseCodeRunsWhenAPartIsDrawn() {
        assertEquals("some-mod", ModelPartMods.drawnBy("handler$zlp000$some-mod$render", DRAWING));
        assertEquals("some_mod", ModelPartMods.drawnBy("wrapOperation$abc123$some_mod$own$name", DRAWING));
        assertNull(ModelPartMods.drawnBy("render", DRAWING), "the game's own");
        assertNull(ModelPartMods.drawnBy("lambda$render$0", DRAWING), "the game's own");
        assertNull(ModelPartMods.drawnBy("handler$zlp000$some_mod$loadPose", new Class<?>[]{PoseStack.class}),
                "nothing to do with drawing");
    }
}
