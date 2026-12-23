package dev.comfyfluffy.caustica.compat;

import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class PbrMapsTest {
    @Test
    void onlyTheMapsOfAPictureThatIsThereAreLeftOut() {
        assertEquals(ids("stone", "stone_bricks", "oak_logs", "lone_n", "stone_e"), kept("stone", "stone_n", "stone_s",
                "stone_bricks", "stone_bricks_s", "oak_logs", "lone_n", "stone_e"));
    }

    @Test
    void sidesNamedByCompassDirectionStay() {
        assertEquals(ids("pipe", "pipe_n", "pipe_e", "pipe_s", "pipe_w"),
                kept("pipe", "pipe_n", "pipe_e", "pipe_s", "pipe_w"));
    }

    @Test
    void aPictureOfAnotherModDoesNotCount() {
        Identifier map = Identifier.fromNamespaceAndPath("some_mod", "textures/block/stone_n.png");
        Map<Identifier, Integer> pictures = Map.of(id("stone"), 1, map, 2);
        assertEquals(pictures, PbrMaps.withoutMaps(pictures));
    }

    private static Set<Identifier> kept(String... names) {
        return PbrMaps.withoutMaps(ids(names).stream().collect(Collectors.toMap(Function.identity(), id -> 1))).keySet();
    }

    private static Set<Identifier> ids(String... names) {
        return Stream.of(names).map(PbrMapsTest::id).collect(Collectors.toSet());
    }

    private static Identifier id(String name) {
        return Identifier.withDefaultNamespace("textures/block/" + name + ".png");
    }
}
