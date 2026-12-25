package dev.comfyfluffy.caustica.rt.entity;

import com.google.common.collect.MapMaker;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.comfyfluffy.caustica.rt.RtCoplanarQuads;
import dev.comfyfluffy.caustica.rt.RtInsideOutBoxes;
import dev.comfyfluffy.caustica.rt.RtTint;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.util.ARGB;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector3fc;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A {@link VertexConsumer} that records the posed entity geometry vanilla emits — exactly the same bulk
 * {@code addVertex(x,y,z,color,u,v,overlay,light,nx,ny,nz)} that {@code ModelPart.Cube.compile} calls
 * (4 verts/quad → 2 triangles). {@link RtEntityCollector} drives it by calling
 * {@code model.renderToBuffer(pose, this, …)}.
 *
 * <p>Accumulators use the same layout as terrain's {@code SectionMesh} (positions, indices, atlas UV,
 * per-prim {@code {normal.xyz, reserved}, {tint.rgb, albedoSlot}, {materialId, flags, aux0, aux1}}) so entities
 * share the terrain upload + BLAS path verbatim.
 */
public final class RtEntityCapture implements VertexConsumer {
    private static final int DEFAULT_VERTEX_CAPACITY = 1024;
    // Same magnitude as RtTerrain.QuadCapture.OFFSET (2e-4 blocks) — proven large enough to break a BVH
    // depth tie without a visible gap at terrain/entity scale.
    private static final float ORDER_OFFSET = 2.0e-4f;

    final FloatArrayList verts = new FloatArrayList(DEFAULT_VERTEX_CAPACITY * 3);   // 3 floats/vertex (capture-space position)
    final IntArrayList idx = new IntArrayList(indexCapacity(DEFAULT_VERTEX_CAPACITY)); // 3 indices/triangle
    final FloatArrayList uvList = new FloatArrayList(DEFAULT_VERTEX_CAPACITY * 2);  // 2 floats/vertex (entity-texture UV)
    final FloatArrayList prim = new FloatArrayList(primCapacity(DEFAULT_VERTEX_CAPACITY)); // 12 floats/triangle
    // One classification per triangle in capture order. The upload path repacks indices + primitive
    // records into fixed {opaque, any-hit} BLAS geometries while positions/UVs stay shared. Keeping
    // capture order here preserves glow meshes, parity checks and motion topology.
    final IntArrayList alphaBuckets = new IntArrayList(indexCapacity(DEFAULT_VERTEX_CAPACITY) / 3);
    private final IntArrayList packedIdx = new IntArrayList(indexCapacity(DEFAULT_VERTEX_CAPACITY));
    private final FloatArrayList packedPrim = new FloatArrayList(primCapacity(DEFAULT_VERTEX_CAPACITY));
    private final int[] packedBucketTris = new int[RtAccel.ENTITY_BUCKETS];

    // Bindless texture slot for the geometry currently being submitted (set by the collector per
    // submitModel, so body + feature layers get their own texture). Stored per-prim in tint.w;
    // the hit shader samples entityAlbedoTex[texSlot].
    int currentTexSlot;
    // Canonical MaterialHeader ID for this submission. Entity, block-entity and block-atlas geometry all
    // use the same table; albedo remains a separate bindless slot in tint.w.
    int currentMaterialId;
    // Conservative default: unknown submissions retain alpha testing instead of incorrectly becoming
    // opaque. RtEntityCollector assigns this from the RenderPipeline before every known submission.
    int currentAlphaBucket = RtAccel.ENTITY_BUCKET_ANY_HIT;
    // Extra coverage multiplier for alpha-blended submissions. Vertex/tint alpha is multiplied by this
    // and stored per primitive in aux0 (float bits); world.rahit then folds it into stochastic coverage.
    float currentOpacity = 1.0f;
    // Decal-stacking rank for the current submission (0 = no offset). Set by the collector from
    // SubmitNodeCollector#order(int) — see emitQuad's coincident-layer push.
    int currentOrder;
    // Per-primitive self-emission for quads arriving through addVertex (0 = lit normally). Set around a
    // single submission by the collector, e.g. the full-bright beacon beam, and cleared right after it.
    float currentEmission;
    // The vertex colours say how bright the quads are, besides their hue ({@link RtTint}). Particles do.
    boolean tintIsBrightness;
    // Portal classification for the current submission (world_common.slang TERRAIN_PRIM_PORTAL_*
    // values, 0 = none). Stamped into the prim's flags lane so world.rchit can shade held or
    // block-entity portal geometry (EndPortalRenderer's quad, endermen holding portal blocks) with
    // the procedural portal surfaces instead of the flat atlas texture.
    int currentPortalFlags;
    // Extra per-prim flags for the current submission, OR-ed into the same flags lane: the overlay of a hurt mob or
    // a swelling creeper, and the weather capture (PRIM_FLAG_WEATHER for rain/snow coverage, plus
    // PRIM_FLAG_WEATHER_SNOW on snow so raygen never refracts through a flake). Particles share the flags lane but
    // never carry portal tags, so these bits are unambiguous there.
    int currentPrimFlags;
    /** Mirrors world_common.slang's PRIM_OVERLAY_RED: vanilla's hurt/death red flash. */
    static final int PRIM_FLAG_OVERLAY_RED = 128;
    /** Mirrors world_common.slang's PRIM_OVERLAY_WHITE_SHIFT: the white-flash level (0..15) lives here. */
    static final int PRIM_OVERLAY_WHITE_SHIFT = 8;
    /** Mirrors world_common.slang's PRIM_WEATHER. */
    static final int PRIM_FLAG_WEATHER = 16;
    /**
     * Mirrors world_common.slang's PRIM_WEATHER_SNOW. Both precipitation kinds carry
     * {@link #PRIM_FLAG_WEATHER} (they share the capture path and the coverage dither); this extra bit
     * says the sheet is snow, which scatters light diffusely instead of refracting it.
     */
    static final int PRIM_FLAG_WEATHER_SNOW = 32;
    /** Mirrors world_common.slang's PRIM_LIGHT_PASSES: flames and beams, for the bucket ENTITY_BUCKET_ANY_HIT. */
    static final int PRIM_FLAG_LIGHT_PASSES = 64;
    /** Mirrors world_common.slang's PRIM_FULL_BRIGHT: glow ink, which has its own colour whatever the light there. */
    static final int PRIM_FLAG_FULL_BRIGHT = 4096;
    /** Mirrors world_common.slang's PRIM_GLINT (entity-only bit; terrain never sets it): see currentGlint. */
    static final int PRIM_FLAG_GLINT = 8;
    /**
     * Vanilla's enchantment glint on the quads that follow, 0 for none: the bindless slot of its texture, with the
     * size of the pattern (GLINT_*) in the bits above. world.rchit adds it to the finished surface.
     */
    int currentGlint;
    /** Mirrors world_common.slang's PRIM_ADDED: a layer that vanilla adds to what is behind it. */
    static final int PRIM_FLAG_ADDED = 16384;
    /** Mirrors world_common.slang's PRIM_DISSOLVE. */
    static final int PRIM_FLAG_DISSOLVE = 8192;
    /** The slot of the mask that eats holes into the quads that follow as their alpha falls, 0 for none. */
    int currentDissolve;
    /** Mirror world_common.slang's GLINT_*; an item's pattern has no bits set. */
    static final int GLINT_ENTITY = 1 << 16;
    static final int GLINT_ARMOUR = 2 << 16;
    // When a model textures from an atlas sprite (block entities: chests/signs/beds via a Material),
    // its ModelPart UVs are 0..1 in a virtual texture and must be remapped into the sprite's atlas
    // region — the work vanilla's sprite-coordinate-expander VertexConsumer does, which we bypass.
    // Off for full-texture models (mobs, sprite == null) and for baked quads (already atlas-space).
    private boolean uvRemap;
    private float uvU0, uvV0, uvDU, uvDV;

    private int n; // quad vertex accumulator (0..3)
    private final float[] qx = new float[4], qy = new float[4], qz = new float[4];
    private final float[] qu = new float[4], qv = new float[4];
    private final float[] qnx = new float[4], qny = new float[4], qnz = new float[4];
    private final int[] qcol = new int[4];
    private final float[] sx = new float[4], sy = new float[4], sz = new float[4], su = new float[4], sv = new float[4];
    private final Vector3f scratch = new Vector3f(); // baked-quad position transform scratch
    private static final int RESOLVE_CAP = 128; // quads of one model resolveCoplanar still compares pair by pair
    private final List<RtCoplanarQuads.Quad> modelQuads = new ArrayList<>(); // its scratch, reused
    /**
     * Models without a box turned inside out, with their number of quads. The search for one follows every edge
     * through the model, and the outline of a sword has many: it took a third of the time that a crowd of
     * villagers with something in their hands needed, anew in every frame.
     */
    private static final Map<Object, Integer> WITHOUT_BOX = new MapMaker().weakKeys().makeMap();

    /** The bindless slot of a triangle's texture. */
    int textureSlot(int triangle) {
        return (int) prim.getFloat(triangle * 12 + 7);
    }

    /** Clear all accumulators for a fresh entity capture. */
    public void reset() {
        reset(0);
    }

    /** Clear and pre-size for a known previous topology to avoid add() growth during capture. */
    public void reset(int expectedVertices) {
        verts.clear();
        idx.clear();
        uvList.clear();
        prim.clear();
        alphaBuckets.clear();
        packedIdx.clear();
        packedPrim.clear();
        ensureVertexCapacity(expectedVertices);
        n = 0;
        currentTexSlot = 0;
        currentMaterialId = 0;
        currentAlphaBucket = RtAccel.ENTITY_BUCKET_ANY_HIT;
        currentOpacity = 1.0f;
        currentOrder = 0;
        currentPortalFlags = 0;
        currentPrimFlags = 0;
        currentGlint = 0;
        currentDissolve = 0;
        uvRemap = false;
    }

    private void ensureVertexCapacity(int vertexCount) {
        if (vertexCount <= 0) {
            return;
        }
        verts.ensureCapacity(vertexCount * 3);
        idx.ensureCapacity(indexCapacity(vertexCount));
        uvList.ensureCapacity(vertexCount * 2);
        prim.ensureCapacity(primCapacity(vertexCount));
        alphaBuckets.ensureCapacity(indexCapacity(vertexCount) / 3);
        packedIdx.ensureCapacity(indexCapacity(vertexCount));
        packedPrim.ensureCapacity(primCapacity(vertexCount));
    }

    /** Reserve room for an upcoming direct-model submission without changing any logical sizes. */
    void ensureAdditionalVertexCapacity(int additionalVertices) {
        if (additionalVertices > 0) {
            ensureVertexCapacity(verts.size() / 3 + additionalVertices);
        }
    }

    private static int indexCapacity(int vertexCount) {
        int quadCount = (vertexCount + 3) / 4;
        return quadCount * 6;
    }

    private static int primCapacity(int vertexCount) {
        int quadCount = (vertexCount + 3) / 4;
        return quadCount * 24;
    }

    /** Remap subsequent {@link #addVertex} (ModelPart) UVs from 0..1 into a sprite's atlas region. */
    public void setUvRemap(float u0, float v0, float u1, float v1) {
        uvRemap = true;
        uvU0 = u0;
        uvV0 = v0;
        uvDU = u1 - u0;
        uvDV = v1 - v0;
    }

    /** Use ModelPart UVs as-is (full-texture models). */
    public void clearUvRemap() {
        uvRemap = false;
    }

    /** Copy the per-submission material/UV state into a second capture used by the parity harness. */
    void copySubmissionStateTo(RtEntityCapture target) {
        target.currentTexSlot = currentTexSlot;
        target.currentMaterialId = currentMaterialId;
        target.currentAlphaBucket = currentAlphaBucket;
        target.currentOpacity = currentOpacity;
        target.currentOrder = currentOrder;
        target.currentPortalFlags = currentPortalFlags;
        target.currentPrimFlags = currentPrimFlags;
        target.currentGlint = currentGlint;
        target.currentDissolve = currentDissolve;
        target.currentEmission = currentEmission;
        target.uvRemap = uvRemap;
        target.uvU0 = uvU0;
        target.uvV0 = uvV0;
        target.uvDU = uvDU;
        target.uvDV = uvDV;
    }

    /**
     * Require one submission appended to this capture to exactly match a standalone reference capture.
     * Float comparison uses raw bits because the entity cache hashes raw bits; numeric deltas are included
     * only to localize failures and never relax the pass criterion.
     */
    void assertSubmissionBitwiseIdentical(int vertStart, int idxStart, int uvStart, int primStart,
                                          RtEntityCapture reference, String label) {
        if (n != 0 || reference.n != 0) {
            throw new IllegalStateException(label + " left an incomplete quad: actual=" + n
                    + ", reference=" + reference.n);
        }
        assertFloatRange("positions", verts.elements(), vertStart, verts.size() - vertStart,
                reference.verts.elements(), reference.verts.size(), label);
        assertIndexRange(idx.elements(), idxStart, idx.size() - idxStart,
                reference.idx.elements(), reference.idx.size(), vertStart / 3, label);
        assertFloatRange("uvs", uvList.elements(), uvStart, uvList.size() - uvStart,
                reference.uvList.elements(), reference.uvList.size(), label);
        assertFloatRange("primitives", prim.elements(), primStart, prim.size() - primStart,
                reference.prim.elements(), reference.prim.size(), label);
        int triangleStart = idxStart / 3;
        int triangleCount = (idx.size() - idxStart) / 3;
        if (triangleCount != reference.alphaBuckets.size()) {
            throw new IllegalStateException(label + " alpha bucket size mismatch: actual=" + triangleCount
                    + ", reference=" + reference.alphaBuckets.size());
        }
        for (int i = 0; i < triangleCount; i++) {
            int actual = alphaBuckets.getInt(triangleStart + i);
            int expected = reference.alphaBuckets.getInt(i);
            if (actual != expected) {
                throw new IllegalStateException(label + " alpha bucket[" + i + "] mismatch: actual="
                        + actual + ", reference=" + expected);
            }
        }
    }

    private static void assertFloatRange(String component, float[] actual, int actualStart, int actualSize,
                                         float[] reference, int referenceSize, String label) {
        if (actualSize != referenceSize) {
            throw new IllegalStateException(label + " " + component + " size mismatch: actual="
                    + actualSize + ", reference=" + referenceSize);
        }
        for (int i = 0; i < actualSize; i++) {
            float a = actual[actualStart + i];
            float b = reference[i];
            int ab = Float.floatToRawIntBits(a);
            int bb = Float.floatToRawIntBits(b);
            if (ab != bb) {
                throw new IllegalStateException(label + " " + component + '[' + i + "] mismatch: actual="
                        + a + " (0x" + Integer.toHexString(ab) + "), reference=" + b + " (0x"
                        + Integer.toHexString(bb) + "), delta=" + (a - b));
            }
        }
    }

    private static void assertIndexRange(int[] actual, int actualStart, int actualSize,
                                         int[] reference, int referenceSize, int referenceBaseVertex,
                                         String label) {
        if (actualSize != referenceSize) {
            throw new IllegalStateException(label + " indices size mismatch: actual="
                    + actualSize + ", reference=" + referenceSize);
        }
        for (int i = 0; i < actualSize; i++) {
            int expected = reference[i] + referenceBaseVertex;
            if (actual[actualStart + i] != expected) {
                throw new IllegalStateException(label + " indices[" + i + "] mismatch: actual="
                        + actual[actualStart + i] + ", reference=" + expected
                        + " (local " + reference[i] + ")");
            }
        }
    }

    public boolean isEmpty() {
        return idx.isEmpty();
    }

    /**
     * Repack triangles into the fixed entity BLAS geometry order. PrimitiveIndex restarts at zero for
     * each Vulkan geometry, so the returned counts also define the triangle bases written to EntityGeom.
     */
    PackedGeometry packGeometry() {
        int triangleCount = idx.size() / 3;
        if (alphaBuckets.size() != triangleCount || prim.size() != triangleCount * 12) {
            throw new IllegalStateException("Malformed entity capture: triangles=" + triangleCount
                    + ", alphaBuckets=" + alphaBuckets.size() + ", primFloats=" + prim.size());
        }
        packedIdx.clear();
        packedPrim.clear();
        java.util.Arrays.fill(packedBucketTris, 0);
        packedIdx.ensureCapacity(idx.size());
        packedPrim.ensureCapacity(prim.size());
        int[] indices = idx.elements();
        float[] primitives = prim.elements();
        for (int bucket = 0; bucket < RtAccel.ENTITY_BUCKETS; bucket++) {
            for (int tri = 0; tri < triangleCount; tri++) {
                if (alphaBuckets.getInt(tri) != bucket) {
                    continue;
                }
                int indexBase = tri * 3;
                packedIdx.add(indices[indexBase]);
                packedIdx.add(indices[indexBase + 1]);
                packedIdx.add(indices[indexBase + 2]);
                int primBase = tri * 12;
                for (int lane = 0; lane < 12; lane++) {
                    packedPrim.add(primitives[primBase + lane]);
                }
                packedBucketTris[bucket]++;
            }
        }
        if (packedIdx.size() != idx.size() || packedPrim.size() != prim.size()) {
            throw new IllegalStateException("Entity capture contains an invalid alpha bucket");
        }
        return new PackedGeometry(packedIdx, packedPrim, packedBucketTris);
    }

    record PackedGeometry(IntArrayList indices, FloatArrayList primitives, int[] bucketTris) {
        int[] copyBucketTris() {
            return bucketTris.clone();
        }
    }

    @Override
    public void addVertex(float x, float y, float z, int color, float u, float v,
                          int overlay, int light, float nx, float ny, float nz) {
        if (uvRemap) { // ModelPart 0..1 UV → sprite's atlas region (block-entity Material sprites)
            u = uvU0 + u * uvDU;
            v = uvV0 + v * uvDV;
        }
        qx[n] = x; qy[n] = y; qz[n] = z;
        qu[n] = u; qv[n] = v;
        qnx[n] = nx; qny[n] = ny; qnz[n] = nz;
        qcol[n] = color;
        if (++n == 4) {
            emitQuad();
            n = 0;
        }
    }

    /**
     * Capture a {@link BakedQuad} (held/dropped items via {@code submitItem}, falling blocks via {@code
     * submitBlockModel}) — its 4 positions transformed by {@code pose}, atlas UV from {@code packedUV},
     * a flat {@code color} tint. These quads carry no authored normal, so emitQuad computes a geometric
     * one. They sample the block atlas (the capture's {@code currentTexSlot} = 0, the bindless fallback).
     */
    public void addBakedQuad(Matrix4f pose, BakedQuad quad, int color) {
        addBakedQuad(pose, quad, color, 0.0f);
    }

    /** Same as {@link #addBakedQuad(Matrix4f, BakedQuad, int)}, with a block-light emission strength. */
    public void addBakedQuad(Matrix4f pose, BakedQuad quad, int color, float emission) {
        for (int i = 0; i < 4; i++) {
            Vector3fc p = quad.position(i);
            pose.transformPosition(p.x(), p.y(), p.z(), scratch);
            long uv = quad.packedUV(i);
            qx[n] = scratch.x; qy[n] = scratch.y; qz[n] = scratch.z;
            qu[n] = Float.intBitsToFloat((int) (uv >>> 32));
            qv[n] = Float.intBitsToFloat((int) uv);
            qnx[n] = 0f; qny[n] = 0f; qnz[n] = 0f; // no authored normal → emitQuad falls back to geometric
            qcol[n] = color;
            if (++n == 4) {
                appendQuad(qx, qy, qz, null, qu, qv, qnx[0], qny[0], qnz[0], qcol[0], false, Math.max(emission, currentEmission));
                n = 0;
            }
        }
    }

    /**
     * Sort out the quads of one block or item model that share a place ({@link RtCoplanarQuads}): the
     * overlay on a grass block's side, the two sides of a plant. The glow around a redstone torch's head
     * ({@link RtInsideOutBoxes}) is left out: only terrain faces can be seen from one side alone. The model is
     * everything captured since vertex {@code firstVertex}. ModelPart cubes do not come here: their flat parts
     * are painted on one side only.
     *
     * @param model an object that belongs to this model alone, or null when there is none
     */
    void resolveCoplanar(int firstVertex, Object model) {
        int count = verts.size() / 12 - firstVertex / 4;
        if (count < 2 || count > RESOLVE_CAP) {
            return;
        }
        float[] position = verts.elements(), uv = uvList.elements(), record = prim.elements();
        for (int i = 0; i < count; i++) {
            if (i == modelQuads.size()) {
                modelQuads.add(new RtCoplanarQuads.Quad());
            }
            RtCoplanarQuads.Quad q = modelQuads.get(i);
            int vertex = firstVertex + 4 * i;
            for (int k = 0; k < 4; k++) {
                q.x[k] = position[3 * (vertex + k)];
                q.y[k] = position[3 * (vertex + k) + 1];
                q.z[k] = position[3 * (vertex + k) + 2];
                q.uv[k] = UVPair.pack(uv[2 * (vertex + k)], uv[2 * (vertex + k) + 1]);
            }
            int p = 6 * vertex; // 12 lanes for each of a quad's two triangles
            q.nx = record[p];
            q.ny = record[p + 1];
            q.nz = record[p + 2];
            q.emission = record[p + 3];
            q.tr = record[p + 4];
            q.tg = record[p + 5];
            q.tb = record[p + 6];
            q.tinted = q.tr != 1.0f || q.tg != 1.0f || q.tb != 1.0f;
            q.materialId = Float.floatToRawIntBits(record[p + 8]);
            q.kind = Float.floatToRawIntBits(record[p + 9]) ^ (int) record[p + 7] << 16; // flags, texture slot
            q.cutout = alphaBuckets.getInt(vertex / 2) != RtAccel.ENTITY_BUCKET_OPAQUE;
            q.twoSided = q.lightOnly = q.insideOut = false;
        }
        RtCoplanarQuads.resolve(modelQuads, count);
        Integer known = model != null ? WITHOUT_BOX.get(model) : null;
        if ((known == null || known != count) && !RtInsideOutBoxes.mark(modelQuads, count) && model != null) {
            WITHOUT_BOX.put(model, count);
        }

        // Write them back without the ones another quad now stands for.
        int kept = 0;
        for (int i = 0; i < count; i++) {
            RtCoplanarQuads.Quad q = modelQuads.get(i);
            if (q.lightOnly || q.insideOut) {
                continue;
            }
            int from = firstVertex + 4 * i, to = firstVertex + 4 * kept++;
            for (int k = 0; k < 4; k++) {
                position[3 * (to + k)] = q.x[k];
                position[3 * (to + k) + 1] = q.y[k];
                position[3 * (to + k) + 2] = q.z[k];
                uv[2 * (to + k)] = Float.intBitsToFloat((int) (q.uv[k] >>> 32));
                uv[2 * (to + k) + 1] = Float.intBitsToFloat((int) q.uv[k]);
            }
            System.arraycopy(record, 6 * from, record, 6 * to, 24);
            for (int t = 0; t < 2; t++) {
                alphaBuckets.set(to / 2 + t, alphaBuckets.getInt(from / 2 + t));
            }
        }
        int vertices = firstVertex + 4 * kept; // the indices of a quad follow from its place in the list
        verts.size(3 * vertices);
        uvList.size(2 * vertices);
        prim.size(6 * vertices);
        alphaBuckets.size(vertices / 2);
        idx.size(vertices / 4 * 6);
    }

    private void emitQuad() {
        if (qcol[0] != qcol[1] || qcol[0] != qcol[2] || qcol[0] != qcol[3]) {
            emitGradient();
            return;
        }
        appendQuad(qx, qy, qz, null, qu, qv, qnx[0], qny[0], qnz[0], qcol[0], false, currentEmission);
    }

    /** How many strips stand in for a quad whose corners have different colours. */
    static final int GRADIENT_STRIPS = 12;

    /**
     * A primitive has one colour, but the beam of an end crystal fades from black to white over its whole length. So
     * such a quad becomes strips across the direction in which it changes most.
     */
    private void emitGradient() {
        boolean along = difference(qcol[0], qcol[1]) + difference(qcol[3], qcol[2])
                >= difference(qcol[0], qcol[3]) + difference(qcol[1], qcol[2]);
        // The strips go from the edge a-b to the edge d-c.
        int a = 0, b = along ? 3 : 1, c = 2, d = along ? 1 : 3;
        int step = Math.max(Math.max(channelStep(qcol[a], qcol[d]), channelStep(qcol[b], qcol[c])), 1);
        int strips = Math.min(GRADIENT_STRIPS, step);
        for (int s = 0; s < strips; s++) {
            float from = (float) s / strips, to = (float) (s + 1) / strips, middle = 0.5f * (from + to);
            stripCorner(a, a, d, from);
            stripCorner(d, a, d, to);
            stripCorner(b, b, c, from);
            stripCorner(c, b, c, to);
            int color = ARGB.srgbLerp(0.5f, ARGB.srgbLerp(middle, qcol[a], qcol[d]), ARGB.srgbLerp(middle, qcol[b], qcol[c]));
            appendQuad(sx, sy, sz, null, su, sv, qnx[0], qny[0], qnz[0], color, false, currentEmission);
        }
    }

    private void stripCorner(int corner, int from, int to, float t) {
        sx[corner] = qx[from] + (qx[to] - qx[from]) * t;
        sy[corner] = qy[from] + (qy[to] - qy[from]) * t;
        sz[corner] = qz[from] + (qz[to] - qz[from]) * t;
        su[corner] = qu[from] + (qu[to] - qu[from]) * t;
        sv[corner] = qv[from] + (qv[to] - qv[from]) * t;
    }

    private static int difference(int a, int b) {
        return Math.abs(ARGB.alpha(a) - ARGB.alpha(b)) + Math.abs(ARGB.red(a) - ARGB.red(b))
                + Math.abs(ARGB.green(a) - ARGB.green(b)) + Math.abs(ARGB.blue(a) - ARGB.blue(b));
    }

    /** Strips worth having between two colours: neighbours differ by 8 of 255 or more. */
    private static int channelStep(int a, int b) {
        return Math.max(Math.max(Math.abs(ARGB.alpha(a) - ARGB.alpha(b)), Math.abs(ARGB.red(a) - ARGB.red(b))),
                Math.max(Math.abs(ARGB.green(a) - ARGB.green(b)), Math.abs(ARGB.blue(a) - ARGB.blue(b)))) / 8;
    }

    /**
     * Append one already-transformed model quad without routing its four vertices through the
     * {@link VertexConsumer} accumulator. The direct cuboid path supplies the same polygon order,
     * authored normal, UVs and flat submission colour as {@code ModelPart.Cube.compile}.
     */
    void addDirectQuad(float[] x, float[] y, float[] z, float[] u, float[] v,
                       float nx, float ny, float nz, int color) {
        addDirectQuad(x, y, z, u, v, nx, ny, nz, color, 0f);
    }

    /** Append a direct quad with an explicit per-primitive emission strength. */
    void addDirectQuad(float[] x, float[] y, float[] z, float[] u, float[] v,
                       float nx, float ny, float nz, int color, float emission) {
        appendQuad(x, y, z, null, u, v, nx, ny, nz, color, uvRemap, Math.max(emission, currentEmission));
    }

    /** Fail fast before a later submission can accidentally complete a malformed custom-geometry quad. */
    void requireCompleteQuads(String label) {
        if (n != 0) {
            int incomplete = n;
            n = 0;
            throw new IllegalStateException(label + " left an incomplete quad (" + incomplete + " vertices)");
        }
    }

    /** Append a face whose positions reference a transformed eight-corner cube template. */
    void addIndexedDirectQuad(float[] x, float[] y, float[] z, int[] corners, float[] u, float[] v,
                              float nx, float ny, float nz, int color) {
        appendQuad(x, y, z, corners, u, v, nx, ny, nz, color, uvRemap, currentEmission);
    }

    private void appendQuad(float[] x, float[] y, float[] z, int[] corners, float[] u, float[] v,
                            float nx, float ny, float nz, int color, boolean remapUv, float emission) {
        // Authored model normal (pose-transformed by compile); planar quad, so vertex 0's normal is the
        // face normal. Baked quads (items/blocks) pass no normal → fall back to a geometric one from the
        // quad edges. The closest-hit flips it toward the viewer, as for terrain. Computed BEFORE the
        // positions are staged so a same-order offset (below) can push along it.
        float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (len <= 1.0e-6f) {
            int p0 = positionIndex(corners, 0);
            int p1 = positionIndex(corners, 1);
            int p2 = positionIndex(corners, 2);
            float ex1 = x[p1] - x[p0], ey1 = y[p1] - y[p0], ez1 = z[p1] - z[p0];
            float ex2 = x[p2] - x[p0], ey2 = y[p2] - y[p0], ez2 = z[p2] - z[p0];
            nx = ey1 * ez2 - ez1 * ey2;
            ny = ez1 * ex2 - ex1 * ez2;
            nz = ex1 * ey2 - ey1 * ex2;
            len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        }
        if (len > 1.0e-6f) {
            nx /= len;
            ny /= len;
            nz /= len;
        }
        // Stacked decal layers (banner/shield patterns: base cloth + per-pattern cutout layers, all the
        // SAME coplanar mesh submitted repeatedly via SubmitNodeCollector#order) tie exactly in the BVH —
        // push each later layer outward along the face normal by rank, same fix as terrain's coincident
        // grass-overlay resolution (RtTerrain.QuadCapture), so any-hit cutout lets the ray fall through a
        // discarded pattern texel to the layer behind instead of a random BVH pick.
        boolean offset = currentOrder != 0 && len > 1.0e-6f;
        float off = offset ? ORDER_OFFSET * currentOrder : 0f;

        int base = verts.size() / 3;
        for (int i = 0; i < 4; i++) {
            int p = positionIndex(corners, i);
            verts.add(offset ? x[p] + nx * off : x[p]);
            verts.add(offset ? y[p] + ny * off : y[p]);
            verts.add(offset ? z[p] + nz * off : z[p]);
            uvList.add(remapUv ? uvU0 + u[i] * uvDU : u[i]);
            uvList.add(remapUv ? uvV0 + v[i] * uvDV : v[i]);
        }
        idx.add(base);
        idx.add(base + 1);
        idx.add(base + 2);
        idx.add(base);
        idx.add(base + 2);
        idx.add(base + 3);
        // Vertex colour as a flat per-prim tint (ARGB → rgb). White (-1) for most models → grey when lit.
        // Keep alpha separately as stochastic coverage for blended render types; RGB stays un-premultiplied
        // because accepted samples shade the actual surface colour, while world.rahit decides whether the
        // ray sees through to the layer behind.
        int c = color;
        float tr = ((c >> 16) & 0xFF) * (1f / 255f);
        float tg = ((c >> 8) & 0xFF) * (1f / 255f);
        float tb = (c & 0xFF) * (1f / 255f);
        float ta = ((c >>> 24) & 0xFF) * (1f / 255f);
        float strength = tintIsBrightness || emission > 0.0f ? Math.max(tr, Math.max(tg, tb)) : 1.0f;
        tr = RtTint.linear(tr, strength);
        tg = RtTint.linear(tg, strength);
        tb = RtTint.linear(tb, strength);
        float opacity = Math.max(0.0f, Math.min(1.0f, ta * currentOpacity));
        for (int t = 0; t < 2; t++) { // one {normal+emission, tint, mat} record per triangle
            prim.add(nx);
            prim.add(ny);
            prim.add(nz);
            prim.add(emission);
            prim.add(tr);
            prim.add(tg);
            prim.add(tb);
            prim.add((float) currentTexSlot); // tint.w = bindless texture slot
            prim.add(Float.intBitsToFloat(currentMaterialId));
            // flags lane: portal tags (terrain shading) OR the weather bit (unlit rain/snow in raygen).
            prim.add(Float.intBitsToFloat(currentPortalFlags | currentPrimFlags
                    | (currentGlint != 0 ? PRIM_FLAG_GLINT : currentDissolve != 0 ? PRIM_FLAG_DISSOLVE : 0)));
            prim.add(opacity); // aux0 = primitive coverage multiplier (read asfloat(aux0) in shaders)
            prim.add(Float.intBitsToFloat(currentGlint != 0 ? currentGlint : currentDissolve)); // aux1
            alphaBuckets.add(currentAlphaBucket);
        }
    }

    /** Put a glint (see {@link #currentGlint}) on triangles that are already captured. */
    void addGlint(int fromTriangle, int toTriangle, int glint) {
        for (int record = 12 * fromTriangle; record < 12 * toTriangle; record += 12) {
            int flags = Float.floatToRawIntBits(prim.getFloat(record + 9));
            prim.set(record + 9, Float.intBitsToFloat(flags & ~PRIM_FLAG_DISSOLVE | PRIM_FLAG_GLINT));
            prim.set(record + 11, Float.intBitsToFloat(glint));
        }
    }

    private static int positionIndex(int[] corners, int vertex) {
        return corners == null ? vertex : corners[vertex];
    }

    // Unused VertexConsumer surface — ModelPart.Cube.compile only calls the bulk addVertex above.
    @Override public VertexConsumer addVertex(float x, float y, float z) { return this; }
    @Override public VertexConsumer setColor(int r, int g, int b, int a) { return this; }
    @Override public VertexConsumer setColor(int color) { return this; }
    @Override public VertexConsumer setUv(float u, float v) { return this; }
    @Override public VertexConsumer setUv1(int u, int v) { return this; }
    @Override public VertexConsumer setUv2(int u, int v) { return this; }
    @Override public VertexConsumer setUv3(float u, float v) { return this; }
    @Override public VertexConsumer setNormal(float x, float y, float z) { return this; }
    @Override public VertexConsumer setLineWidth(float width) { return this; }
}
