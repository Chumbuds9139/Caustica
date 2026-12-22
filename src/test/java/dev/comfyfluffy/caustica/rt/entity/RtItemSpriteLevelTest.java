package dev.comfyfluffy.caustica.rt.entity;

import net.minecraft.SharedConstants;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class RtItemSpriteLevelTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void itemsGlowLikeTheirBlock() {
        assertLevel(14, "block/torch");
        assertLevel(14, "block/copper_torch");
        assertLevel(10, "block/soul_torch");
        assertLevel(7, "block/redstone_torch");
        assertLevel(15, "item/lantern");
        assertLevel(15, "block/glowstone");
        assertLevel(15, "item/lava_bucket");
        assertLevel(14, "item/glow_berries");
        assertLevel(0, "block/torchflower");
        assertLevel(0, "item/torchflower_seeds");
        assertLevel(0, "block/redstone_lamp");
        assertLevel(0, "item/magma_cube_spawn_egg");
        assertLevel(0, "item/diamond");
    }

    private static void assertLevel(int level, String sprite) {
        assertEquals(level, RtEntityCollector.itemSpriteLevel(Identifier.withDefaultNamespace(sprite)), sprite);
    }
}
