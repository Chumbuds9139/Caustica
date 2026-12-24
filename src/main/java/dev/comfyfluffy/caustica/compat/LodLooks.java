package dev.comfyfluffy.caustica.compat;

import java.util.List;

/**
 * What the faces of distant terrain look like, for a source that knows the blocks they belong to (Voxy). Quads name
 * an entry by its place in the list ({@link DhQuadLayout#look}); place 0 is none.
 *
 * <p>Materials are looked up when the list is made, so it is good for one epoch of the material registry.
 */
public record LodLooks(List<Look> looks) {
    public static final LodLooks NONE = new LodLooks(List.of());

    /**
     * @param materialId as in the terrain nearby
     * @param u0         corner of the sprite in the block atlas; a block shows it once, however large the quad
     * @param du         its extent
     * @param light      TerrainPrim.normal.w: light level (0..1) of the face, plus 2 unless it is solid
     * @param flags      TerrainPrim.flags, apart from those of the rain
     * @param plainTint  the shaders want the colour as it is stored, not in linear light (water)
     */
    public record Look(int materialId, float u0, float v0, float du, float dv, float light, int flags,
                       boolean plainTint) {
    }

    public Look get(int id) {
        return looks.get(id);
    }
}
