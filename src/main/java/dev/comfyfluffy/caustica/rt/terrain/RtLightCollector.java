package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.rt.material.RtEmissionGrid;
import dev.comfyfluffy.caustica.rt.material.RtMaterialDesc;
import dev.comfyfluffy.caustica.rt.material.RtMaterialRegistry;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;

/**
 * RIS emitter-NEE light collection. Enumerates a section's emissive terrain quads into a
 * samplable light list, in <b>section-local</b> coordinates (flattened into rebased world space at
 * publish, see {@code RtTerrain.applyBuildChanges}). Runs on the meshing worker over the transient
 * per-bucket arrays, before packing — pure CPU + material-snapshot reads only.
 *
 * <p><b>One rectangle light per emissive quad.</b> {@code emit()}/{@code emitQuad()} always write a quad
 * as two lockstep triangles (0,1,2)(0,2,3) over 4 consecutive verts with prim/cornerUv records in step,
 * so quad {@code k} is triangles {@code 2k, 2k+1} and its corners are verts {@code 4k..4k+3}. The light is a
 * rectangle inside the glowing part of the quad (half-axes in the record), placed where most of its light
 * comes from: see {@link Footprint}. Its (s,t) parameterization <i>is</i> the affine sprite-local UV map
 * that the S3 exact-Le fetch needs.
 *
 * <p><b>Radiance matches the closest-hit.</b> Per-texel shaded emission is {@code albedo * mask *
 * emissionStrength}, where the mask source (LabPBR {@code _s} blue channel / heuristic mask x block
 * light / uniform block light) is exactly what {@code world.rchit.evaluateMaterial} resolves, and
 * {@code emissionStrength} is {@link RtMaterialDesc#emissionStrength()} — the material-compile-time
 * baseline times any resource-pack multiplier, the single strength knob shared with the shader. The
 * per-material {@link RtEmissionGrid} was premultiplied from the same canonical decode. The light's
 * radiance is even over its rectangle and such that its power equals the quad's true emissive integral:
 * {@code Le_rect * rectArea == quadArea * mean(albedo*mask)}.
 *
 * <p><b>Membership.</b> An in-buffer quad gets {@code TerrainPrim.flags} bit 0 set on both triangles, so
 * the raygen can gate its direct-hit emission term (S1). Emitters too weak or too sparse (fill-ratio
 * gate) stay excluded and are always-gathered on path hits — bit-identical to the no-NEE path.
 */
final class RtLightCollector {
    private RtLightCollector() {
    }

    /** Floats per packed light record — see {@link #append} for the 5-vec4 layout. */
    static final int FLOATS_PER_LIGHT = 20;

    /** {@code TerrainPrim.flags} bit 0: this emissive quad is in the light buffer (NEE membership). */
    static final int PRIM_FLAG_IN_LIGHT_BUFFER = 1;

    /** Block-light levels below this are non-emissive (smallest real level is 1/15). */
    private static final float EMISSION_EPS = 0.5f / 255f;

    /** Grid-cell mask weights below this don't count as emissive coverage (mirrors the summary's 1/255). */
    private static final float WEIGHT_EPS = 1.0f / 255f;

    /** Degenerate (zero-area) rectangles carry no power and would NaN the estimator — skip them. */
    private static final float AREA_EPS = 1.0e-9f;

    /**
     * An emitter whose rectangle-mean radiance luminance is below this is too weak to bother sampling:
     * keep it out of the buffer (always-gathered on hits instead).
     */
    private static final float LE_LUM_EPS = 0.005f;

    /** Least samples per axis over the quad's (a,b) parameter square; matches the emission grid resolution. */
    private static final int SCAN = RtEmissionGrid.SIZE;

    /**
     * Light blocks (minecraft:light) are invisible: vanilla gives them block light but no model, so there
     * is no emissive quad to collect and they lit nothing. Each one becomes a small cube of six
     * geometry-less rectangle lights at the block centre. Nothing can see or hit them (the NEE shadow ray
     * stops short of the sample point and never needs to reach an emitter), so they light the scene the
     * way the invisible block does in vanilla. Half-size 0.25 is exact at the half precision the GPU
     * record stores the axes in.
     */
    private static final float INVISIBLE_LIGHT_HALF = 0.25f;
    /** A level-15 light block gives what the same block gives in the hand (RtComposite.HAND_LIGHT_POWER). */
    private static final float INVISIBLE_LIGHT_POWER = 0.6f;
    /** The held light block's tint (RtComposite.TINT_DEFAULT), for the same reason. */
    private static final float[] INVISIBLE_LIGHT_TINT = {1.0f, 0.75f, 0.55f};

    /**
     * Blocks that give block light but have no glowing face to list: chests and conduits are drawn as block
     * entities, the end portal is a plane of stars. They get a cube like the light block's, just outside the
     * block so its own geometry does not shadow it. The kind picks the tint.
     */
    static final int GLOW_LIGHT_BLOCK = 0, GLOW_OTHER = 1, GLOW_ENDER = 2, GLOW_CONDUIT = 3, GLOW_END = 4;
    private static final float GLOW_BOX_HALF = 33.0f / 64.0f; // exact at half precision
    private static final float[][] GLOW_TINT = {INVISIBLE_LIGHT_TINT, {1.0f, 0.85f, 0.70f}, {0.35f, 1.0f, 0.80f},
            {0.65f, 0.90f, 1.0f}, {0.60f, 0.65f, 1.0f}};

    private static final int PRIM_FLOATS = 12; // TerrainPrim lanes per triangle
    private static final int PRIM_FLAGS_LANE = 9;
    /** Spare terrain lane: the mesher leaves {@link #lampGain} here (0 = none) and the collector clears it. */
    private static final int PRIM_GAIN_LANE = 11;
    /**
     * In that lane: a glowing face to look at that is no lamp. Marked as a listed one, so that a bounce ray
     * that happens to meet it does not bring its light either.
     */
    static final float GAIN_SEEN_ONLY = -1.0f;

    /**
     * Least light a level-15 block casts, in luminance x area seen from an average direction, at a block
     * slider of 1. It is what the same torch gives in the hand (RtComposite.HAND_LIGHT_POWER x the luminance
     * of its tint). The glow of a texture follows its brightness and its area, not the block's light level:
     * vanilla's torch came to 0.037, its redstone lamp to 0.33, a froglight to 4.7.
     */
    static final float LAMP_POWER = 0.4f;
    /** Only keeps the listed radiance finite: the block's total never passes {@link #LAMP_POWER}. */
    static final float LAMP_MAX_GAIN = 1.0e4f;

    /**
     * How much stronger the light cast by a block must be to reach {@link #LAMP_POWER} for its light level.
     * Never below 1. It scales only the listed light: what the camera sees of the flame stays the texture's.
     *
     * @param power the sum of {@link #quadPower} over ALL faces of the block, faces a neighbour hides too, so a
     *              lamp sunk into a wall still gives a sixth of a free one; less what the block's own faces
     *              keep in ({@link RtLampShade})
     */
    static float lampGain(float power, int level) {
        if (!(power > 0.0f) || level <= 0) {
            return 1.0f;
        }
        return Math.clamp(LAMP_POWER * level / 15.0f / power, 1.0f, LAMP_MAX_GAIN);
    }

    /**
     * Luminance x area / 4 of one face: its share of the block's light in an average direction. At the
     * engine's own emission strength, so a resource pack that dims a lamp is not undone by the gain.
     *
     * @param place receives where on the face the light is: aLo, aHi, bLo, bHi of its {@link Footprint}
     */
    static float quadPower(float[] x, float[] y, float[] z, float[] u, float[] v, TextureAtlasSprite sprite,
                           int materialId, float stateEmission, float tintR, float tintG, float tintB,
                           RtMaterialRegistry.Snapshot materials, float[] place) {
        RtMaterialDesc.EmissionSource source = materials.material(materialId).emissionSource();
        RtEmissionGrid grid = materials.emissionGrid(materialId);
        if (source == RtMaterialDesc.EmissionSource.NONE
                || (grid == null && source != RtMaterialDesc.EmissionSource.STATE_UNIFORM)) {
            return 0.0f;
        }
        float ex = x[1] - x[0], ey = y[1] - y[0], ez = z[1] - z[0];
        float fx = x[3] - x[0], fy = y[3] - y[0], fz = z[3] - z[0];
        float cx = ey * fz - ez * fy, cy = ez * fx - ex * fz, cz = ex * fy - ey * fx;
        float area = (float) Math.sqrt(cx * cx + cy * cy + cz * cz);
        Footprint glow = new Footprint();
        if (!glow.scan(u, v, sprite, grid)) {
            return 0.0f;
        }
        place[0] = glow.aLo;
        place[1] = glow.aHi;
        place[2] = glow.bLo;
        place[3] = glow.bHi;
        float factor = source == RtMaterialDesc.EmissionSource.LAB_PBR ? 1.0f : stateEmission;
        return luminance(glow.r * tintR, glow.g * tintG, glow.b * tintB)
                * factor * RtMaterialRegistry.EMISSIVE_STRENGTH * area * 0.25f;
    }

    /**
     * Where on its quad a texture glows, and how much. (a, b) in 0..1 run along the quad's edges 0-1 and 0-3.
     *
     * <p>The rectangle that stands for the glow has the centre and the spread of the light: a torch glows in the
     * top two rows of its texture, and a lamp that covered every texel with a trace of glow had it shine from
     * the middle of the stick, an eighth of a block too low, with its foot in the floor it lights.
     */
    private static final class Footprint {
        /** Below this share of the glowing texels' extent the rectangle is worth tightening. */
        private static final float SPREAD_OUT = 0.8f;

        private final float[] u = new float[4], v = new float[4]; // local to the sprite
        /** Mean over the whole quad of albedo x mask. */
        float r, g, b;
        /** Extent of all glowing texels as a share of the quad, and how much of that extent glows. */
        float extent, fill;
        /** The rectangle. */
        float aLo, aHi, bLo, bHi;

        /** False when nothing glows. Without a grid all of the quad glows white; a null sprite is read by position. */
        boolean scan(float[] atlasU, float[] atlasV, TextureAtlasSprite sprite, RtEmissionGrid grid) {
            if (grid == null) {
                r = g = b = extent = fill = aHi = bHi = 1.0f;
                aLo = bLo = 0.0f;
                return true;
            }
            if (sprite != null) {
                localize(atlasU, sprite.getU0(), sprite.getU1(), u);
                localize(atlasV, sprite.getV0(), sprite.getV1(), v);
            } else { // fluids: approximate in place, exact in colour, and lava glows nearly evenly
                u[0] = u[3] = v[0] = v[1] = 0.0f;
                u[1] = u[2] = v[2] = v[3] = 1.0f;
            }
            int na = samples(Math.max(Math.abs(u[1] - u[0]), Math.abs(v[1] - v[0])));
            int nb = samples(Math.max(Math.abs(u[3] - u[0]), Math.abs(v[3] - v[0])));
            double sumR = 0.0, sumG = 0.0, sumB = 0.0;
            double all = 0.0, atA = 0.0, atB = 0.0, atAA = 0.0, atBB = 0.0; // luminance and its moments
            int glowing = 0;
            int aMin = na, aMax = -1, bMin = nb, bMax = -1;
            for (int sb = 0; sb < nb; sb++) {
                float q = (sb + 0.5f) / nb;
                for (int sa = 0; sa < na; sa++) {
                    float p = (sa + 0.5f) / na;
                    int cx = RtEmissionGrid.cellIndex(bilinear(p, q, u));
                    int cy = RtEmissionGrid.cellIndex(bilinear(p, q, v));
                    float cr = grid.r(cx, cy), cg = grid.g(cx, cy), cb = grid.b(cx, cy);
                    sumR += cr;
                    sumG += cg;
                    sumB += cb;
                    double light = luminance(cr, cg, cb);
                    all += light;
                    atA += light * p;
                    atB += light * q;
                    atAA += light * p * p;
                    atBB += light * q * q;
                    if (grid.weight(cx, cy) > WEIGHT_EPS) {
                        glowing++;
                        aMin = Math.min(aMin, sa);
                        aMax = Math.max(aMax, sa);
                        bMin = Math.min(bMin, sb);
                        bMax = Math.max(bMax, sb);
                    }
                }
            }
            float scale = 1.0f / (na * nb);
            r = (float) sumR * scale;
            g = (float) sumG * scale;
            b = (float) sumB * scale;
            if (glowing == 0 || !(all > 0.0)) {
                return false;
            }
            aLo = aMin / (float) na;
            aHi = (aMax + 1) / (float) na;
            bLo = bMin / (float) nb;
            bHi = (bMax + 1) / (float) nb;
            extent = (aHi - aLo) * (bHi - bLo);
            fill = glowing * scale / extent;

            float midA = (float) (atA / all), midB = (float) (atB / all);
            float halfA = evenHalfWidth(atAA / all - atA / all * (atA / all), na);
            float halfB = evenHalfWidth(atBB / all - atB / all * (atB / all), nb);
            float aFrom = Math.max(aLo, midA - halfA), aTo = Math.min(aHi, midA + halfA);
            float bFrom = Math.max(bLo, midB - halfB), bTo = Math.min(bHi, midB + halfB);
            if ((aTo - aFrom) * (bTo - bFrom) < SPREAD_OUT * extent) {
                aLo = aFrom;
                aHi = aTo;
                bLo = bFrom;
                bHi = bTo;
            }
            return true;
        }

        /** Half the width of an evenly bright strip with this variance, taken from samples 1/n wide. */
        private static float evenHalfWidth(double variance, int n) {
            return (float) Math.sqrt(3.0 * Math.max(0.0, variance) + 0.25 / (n * n));
        }

        private static void localize(float[] atlas, float from, float to, float[] local) {
            float inverse = Math.abs(to - from) > 1.0e-12f ? 1.0f / (to - from) : 0.0f;
            for (int k = 0; k < 4; k++) {
                local[k] = (atlas[k] - from) * inverse;
            }
        }

        /** Enough samples that every texel along an axis gets the same number of them. */
        private static int samples(float span) {
            int texels = Math.round(span * RtEmissionGrid.SIZE);
            if (texels == 0 || Math.abs(span * RtEmissionGrid.SIZE - texels) > 0.01f) {
                return 2 * SCAN;
            }
            return texels * ((SCAN + texels - 1) / texels);
        }
    }

    private static float luminance(float r, float g, float b) {
        return 0.2126f * r + 0.7152f * g + 0.0722f * b;
    }

    /**
     * Collect one geometry bucket's emissive quads into {@code out} (packed light records,
     * section-local) and stamp NEE membership into the bucket's prim records in place. Only the opaque
     * and cutout buckets can emit: glass is shaded with zero emission and water never emits (lava lives
     * in the opaque bucket).
     */
    static void collectBucket(FloatArrayList out, FloatArrayList verts, FloatArrayList prim,
                              FloatArrayList cornerUv, TextureAtlasSprite[] sprites,
                              RtMaterialRegistry.Snapshot materials, float minFillRatio) {
        int quads = prim.size() / (2 * PRIM_FLOATS);
        float[] v = verts.elements();
        float[] p = prim.elements();
        float[] uv = cornerUv.elements();
        Footprint glow = new Footprint();
        float[] u = new float[4], w = new float[4];
        for (int k = 0; k < quads; k++) {
            int pb = k * 2 * PRIM_FLOATS;
            float gain = p[pb + PRIM_GAIN_LANE];
            p[pb + PRIM_GAIN_LANE] = p[pb + PRIM_FLOATS + PRIM_GAIN_LANE] = 0.0f;
            int materialId = Float.floatToRawIntBits(p[pb + 8]);
            RtMaterialDesc desc = materials.material(materialId);
            RtMaterialDesc.EmissionSource source = desc.emissionSource();
            if (source == RtMaterialDesc.EmissionSource.NONE) {
                continue;
            }

            // normal.w = block-light emission (0..1) + the +2 non-SOLID flag (see RtTerrainMesher.emit).
            float ew = p[pb + 3];
            float stateEmission = ew >= 1.5f ? ew - 2.0f : ew;
            float factor = switch (source) {
                case LAB_PBR -> 1.0f; // authored _s emission REPLACES block light
                case HEURISTIC_MASK, STATE_UNIFORM -> stateEmission;
                case NONE -> 0.0f;
            };
            if (factor <= EMISSION_EPS) {
                continue;
            }
            if (gain == GAIN_SEEN_ONLY) {
                markListed(p, pb);
                continue;
            }
            gain = Math.max(1.0f, gain);
            RtEmissionGrid grid = materials.emissionGrid(materialId);
            if (grid == null && source != RtMaterialDesc.EmissionSource.STATE_UNIFORM) {
                continue; // masked source with no emissive texels
            }

            // Quad corners: 4 consecutive verts. Parallelogram frame (exact for block faces, the same
            // approximation the barycentric UV map below already makes for irregular model quads).
            int vb = k * 12;
            float c0x = v[vb], c0y = v[vb + 1], c0z = v[vb + 2];
            float e01x = v[vb + 3] - c0x, e01y = v[vb + 4] - c0y, e01z = v[vb + 5] - c0z;
            float e03x = v[vb + 9] - c0x, e03y = v[vb + 10] - c0y, e03z = v[vb + 11] - c0z;
            float crx = e01y * e03z - e01z * e03y;
            float cry = e01z * e03x - e01x * e03z;
            float crz = e01x * e03y - e01y * e03x;
            float quadArea = (float) Math.sqrt(crx * crx + cry * cry + crz * crz);
            if (quadArea <= AREA_EPS) {
                continue;
            }

            // Corner atlas UVs: triangle A carries corners 0,1,2 (6 floats at 12k), triangle B's third
            // vertex is corner 3 (floats 12k+6+4, +5).
            int ub = k * 12;
            for (int c = 0; c < 4; c++) {
                int at = ub + (c < 3 ? 2 * c : 10);
                u[c] = uv[at];
                w[c] = uv[at + 1];
            }
            TextureAtlasSprite sprite = sprites[2 * k];
            if (!glow.scan(u, w, sprite, grid)) {
                continue;
            }
            float aLo = glow.aLo, aHi = glow.aHi, bLo = glow.bLo, bHi = glow.bHi;
            float share = (aHi - aLo) * (bHi - bLo);
            float rectArea = quadArea * share;
            if (rectArea <= AREA_EPS) {
                continue;
            }

            // The quad's mean radiance over the rectangle's share of it preserves its power. emissionStrength()
            // is the material's final HDR strength (EMISSIVE_STRENGTH baseline * any JSON multiplier,
            // baked in RtMaterialRegistry). The shader applies the runtime block-emissive global scale
            // consistently to this RIS path and to world.rchit's direct-hit emission.
            float scale = factor * desc.emissionStrength() * gain / share;
            float leR = glow.r * scale * p[pb + 4];
            float leG = glow.g * scale * p[pb + 5];
            float leB = glow.b * scale * p[pb + 6];
            // A block that needs the gain is listed however sparse its glow: left out, it would stay dim.
            if (luminance(leR, leG, leB) * share < LE_LUM_EPS * glow.extent
                    || (glow.fill < minFillRatio && gain <= 1.0f)) {
                continue; // excluded: always-gathered on path hits, no energy lost
            }

            float aC = 0.5f * (aLo + aHi);
            float bC = 0.5f * (bLo + bHi);
            // Sprite-local UV frame of the rectangle (S3 exact-Le fetch): affine map from the light's
            // (s,t) in [-1,1]^2 to sprite-local UV, evaluated from the same bilinear corner map.
            float uvCu = aC, uvCv = bC;
            float uvHuU = 0.5f * (aHi - aLo), uvHuV = 0.0f;
            float uvHvU = 0.0f, uvHvV = 0.5f * (bHi - bLo);
            if (sprite != null && grid != null) {
                uvCu = bilinear(aC, bC, glow.u);
                uvCv = bilinear(aC, bC, glow.v);
                uvHuU = bilinear(aHi, bC, glow.u) - uvCu;
                uvHuV = bilinear(aHi, bC, glow.v) - uvCv;
                uvHvU = bilinear(aC, bHi, glow.u) - uvCu;
                uvHvV = bilinear(aC, bHi, glow.v) - uvCv;
            }

            append(out,
                    c0x + aC * e01x + bC * e03x, c0y + aC * e01y + bC * e03y, c0z + aC * e01z + bC * e03z,
                    rectArea,
                    p[pb], p[pb + 1], p[pb + 2], materialId,
                    0.5f * (aHi - aLo) * e01x, 0.5f * (aHi - aLo) * e01y, 0.5f * (aHi - aLo) * e01z,
                    packHalf2(uvHuU, uvHuV),
                    0.5f * (bHi - bLo) * e03x, 0.5f * (bHi - bLo) * e03y, 0.5f * (bHi - bLo) * e03z,
                    packHalf2(uvHvU, uvHvV),
                    leR, leG, leB, packHalf2(uvCu, uvCv));

            markListed(p, pb);
        }
    }

    /**
     * Stamp the light-buffer membership on both triangles of the quad whose records start at {@code pb}. OR
     * (never overwrite) so unrelated TerrainPrim.flags bits — the portal tags written by RtTerrainMesher —
     * survive.
     */
    private static void markListed(float[] p, int pb) {
        for (int flags = pb + PRIM_FLAGS_LANE; flags < pb + 2 * PRIM_FLOATS; flags += PRIM_FLOATS) {
            p[flags] = Float.intBitsToFloat(Float.floatToRawIntBits(p[flags]) | PRIM_FLAG_IN_LIGHT_BUFFER);
        }
    }

    /** Packs a light for {@link #appendInvisibleLights}: section-local position, light level and GLOW_ kind. */
    static int packInvisibleLight(int lx, int ly, int lz, int level, int kind) {
        return lx | (ly << 4) | (lz << 8) | (level << 12) | (kind << 16);
    }

    /** Append the stand-in lights of a section's light blocks (see {@link #INVISIBLE_LIGHT_HALF}). */
    static void appendInvisibleLights(FloatArrayList out, IntArrayList blocks) {
        float[] n = new float[3];
        float[] u = new float[3];
        float[] w = new float[3];
        for (int i = 0; i < blocks.size(); i++) {
            int packed = blocks.getInt(i);
            int level = (packed >>> 12) & 15;
            if (level <= 0) {
                continue;
            }
            int kind = packed >>> 16;
            float[] tint = GLOW_TINT[kind];
            float h = kind == GLOW_LIGHT_BLOCK ? INVISIBLE_LIGHT_HALF : GLOW_BOX_HALF;
            float area = 4.0f * h * h; // 4 * |halfU x halfV|, exactly what the shader derives from the axes
            float power = kind == GLOW_LIGHT_BLOCK ? INVISIBLE_LIGHT_POWER
                    : LAMP_POWER / (0.2126f * tint[0] + 0.7152f * tint[1] + 0.0722f * tint[2]);
            // Seen from an average direction the cube shows a quarter of its six faces.
            float le = power * level / 15.0f / (6.0f * area * 0.25f);
            float cx = (packed & 15) + 0.5f;
            float cy = ((packed >>> 4) & 15) + 0.5f;
            float cz = ((packed >>> 8) & 15) + 0.5f;
            for (int axis = 0; axis < 3; axis++) {
                for (int sign = -1; sign <= 1; sign += 2) {
                    java.util.Arrays.fill(n, 0.0f);
                    java.util.Arrays.fill(u, 0.0f);
                    java.util.Arrays.fill(w, 0.0f);
                    n[axis] = sign;
                    u[(axis + 1) % 3] = h;
                    w[(axis + 2) % 3] = h;
                    append(out,
                            cx + n[0] * h, cy + n[1] * h, cz + n[2] * h, area,
                            n[0], n[1], n[2], 0,
                            u[0], u[1], u[2], 0.0f,
                            w[0], w[1], w[2], 0.0f,
                            le * tint[0], le * tint[1], le * tint[2], 0.0f);
                }
            }
        }
    }

    /** What lies at (a, b) of a quad with these values at its corners. */
    private static float bilinear(float a, float b, float[] q) {
        return (1 - a) * (1 - b) * q[0] + a * (1 - b) * q[1] + a * b * q[2] + (1 - a) * b * q[3];
    }

    /** Two halves in one float lane (world_common.slang {@code unpackHalf2} order: x low, y high). */
    private static float packHalf2(float x, float y) {
        int bits = (Float.floatToFloat16(y) << 16) | (Float.floatToFloat16(x) & 0xFFFF);
        return Float.intBitsToFloat(bits);
    }

    /**
     * Packed light record, 5 vec4s / 80 B (matches the S1 shader struct):
     * {@code {pos.xyz, rectArea} {normal.xyz, materialId} {halfU.xyz, packHalf2(uvHu)}
     * {halfV.xyz, packHalf2(uvHv)} {Le.rgb, packHalf2(uvCenter)}}. Positions/axes section-local here;
     * publish adds the section-origin-minus-rebase offset to pos only.
     */
    private static void append(FloatArrayList out,
                               float px, float py, float pz, float area,
                               float nx, float ny, float nz, int materialId,
                               float hux, float huy, float huz, float uvHu,
                               float hvx, float hvy, float hvz, float uvHv,
                               float leR, float leG, float leB, float uvC) {
        out.add(px);
        out.add(py);
        out.add(pz);
        out.add(area);
        out.add(nx);
        out.add(ny);
        out.add(nz);
        out.add(Float.intBitsToFloat(materialId));
        out.add(hux);
        out.add(huy);
        out.add(huz);
        out.add(uvHu);
        out.add(hvx);
        out.add(hvy);
        out.add(hvz);
        out.add(uvHv);
        out.add(leR);
        out.add(leG);
        out.add(leB);
        out.add(uvC);
    }
}
