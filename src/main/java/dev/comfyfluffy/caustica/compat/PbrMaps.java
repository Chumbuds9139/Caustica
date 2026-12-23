package dev.comfyfluffy.caustica.compat;

import net.minecraft.resources.Identifier;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The normal and material maps of a LabPBR resource pack among the pictures of a sprite atlas.
 *
 * <p>Minecraft stitches every picture of a texture folder into the atlas, so a pack's {@code stone_n.png} and
 * {@code stone_s.png} end up there next to {@code stone.png}: three times the sprites, up to four times the video
 * memory, and no model ever shows them. The ray tracer reads them from the pack itself (RtBlockMaterials).
 */
public final class PbrMaps {
    private static final int SUFFIX_LENGTH = "_n.png".length();

    private PbrMaps() {
    }

    /**
     * The pictures without the maps among them. A picture named like a map is one when the picture it would belong
     * to is there too, except beside one that ends in {@code _w}: those are the sides of a block by compass direction.
     */
    public static <T> Map<Identifier, T> withoutMaps(Map<Identifier, T> pictures) {
        Map<Identifier, T> result = new LinkedHashMap<>(pictures);
        result.keySet().removeIf(id -> {
            String path = id.getPath();
            if (!path.endsWith("_n.png") && !path.endsWith("_s.png")) return false;
            String name = path.substring(0, path.length() - SUFFIX_LENGTH);
            return pictures.containsKey(id.withPath(name + ".png")) && !pictures.containsKey(id.withPath(name + "_w.png"));
        });
        return result;
    }
}
