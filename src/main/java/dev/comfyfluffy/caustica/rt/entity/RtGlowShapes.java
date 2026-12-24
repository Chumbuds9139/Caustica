package dev.comfyfluffy.caustica.rt.entity;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.IntFunction;

/**
 * What vanilla draws into its outline buffer for the entities that glow: the parts that were submitted with an outline
 * colour, each with its texture, whose holes are holes of the outline too. Flames and leashes are no such parts.
 * Positions are in the rebased space of the frame.
 */
public final class RtGlowShapes {
    /** Floats per vertex: x, y, z, u, v. */
    public static final int VERTEX_FLOATS = 5;

    /** The triangles of one texture; {@code colors} holds one outline colour (ARGB) per vertex. */
    public record Batch(FloatArrayList vertices, IntArrayList colors) {
    }

    private final Map<GpuTextureView, Batch> batches = new LinkedHashMap<>();
    private final IntFunction<GpuTextureView> textures;

    RtGlowShapes(IntFunction<GpuTextureView> textures) {
        this.textures = textures;
    }

    void clear() {
        batches.clear();
    }

    public boolean isEmpty() {
        return batches.isEmpty();
    }

    public Collection<Map.Entry<GpuTextureView, Batch>> batches() {
        return batches.entrySet();
    }

    /** Take the triangles {@code from} to {@code to} (indices, not triangles) of a capture that stands at {@code x, y, z}. */
    void add(RtEntityCapture shape, int from, int to, int color, float x, float y, float z) {
        int slot = -1;
        Batch batch = null;
        for (int i = from; i + 2 < to; i += 3) {
            int wanted = shape.textureSlot(i / 3);
            if (wanted != slot) {
                slot = wanted;
                GpuTextureView view = textures.apply(slot);
                batch = view == null ? null : batches.computeIfAbsent(view,
                        v -> new Batch(new FloatArrayList(), new IntArrayList()));
            }
            if (batch == null) {
                continue;
            }
            for (int corner = 0; corner < 3; corner++) {
                int v = shape.idx.getInt(i + corner);
                batch.vertices.add(shape.verts.getFloat(v * 3) + x);
                batch.vertices.add(shape.verts.getFloat(v * 3 + 1) + y);
                batch.vertices.add(shape.verts.getFloat(v * 3 + 2) + z);
                batch.vertices.add(shape.uvList.getFloat(v * 2));
                batch.vertices.add(shape.uvList.getFloat(v * 2 + 1));
                batch.colors.add(color);
            }
        }
    }
}
