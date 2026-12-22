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
 * so quad {@code k} is triangles {@code 2k, 2k+1} and its corners are verts {@code 4k..4k+3}. Unlike the
 * old branch's disc, the light is the emissive footprint's <b>bounding rectangle</b> (half-axes in the
 * record): it doesn't overshoot the emitter shape, and its (s,t) parameterization <i>is</i> the affine
 * sprite-local UV map that the S3 exact-Le fetch needs.
 *
 * <p><b>Radiance matches the closest-hit.</b> Per-texel shaded emission is {@code albedo * mask *
 * emissionStrength}, where the mask source (LabPBR {@code _s} blue channel / heuristic mask x block
 * light / uniform block light) is exactly what {@code world.rchit.evaluateMaterial} resolves, and
 * {@code emissionStrength} is {@link RtMaterialDesc#emissionStrength()} — the material-compile-time
 * baseline times any resource-pack multiplier, the single strength knob shared with the shader. The
 * per-material {@link RtEmissionGrid} was premultiplied from the same canonical decode. The light's
 * radiance is the mean over its bounding rectangle (dark texels included — a uniform-rectangle
 * approximation), so total power equals the quad's true emissive integral: the rectangle contains every
 * emissive sample, hence {@code Le_rect * rectArea == quadArea * mean(albedo*mask)}.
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

    /** Samples per axis over the quad's (a,b) parameter square; matches the emission grid resolution. */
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
     * @param power the sum of {@link #quadPower} over ALL faces of the block, hidden ones too, so a lamp
     *              sunk into a wall still gives a sixth of a free one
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
     */
    static float quadPower(float[] x, float[] y, float[] z, float[] u, float[] v, TextureAtlasSprite sprite,
                           int materialId, float stateEmission, float tintR, float tintG, float tintB,
                           RtMaterialRegistry.Snapshot materials) {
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
        // Without a sprite the texture is read by position, as in collectBucket.
        float su0 = sprite != null ? sprite.getU0() : 0.0f, sv0 = sprite != null ? sprite.getV0() : 0.0f;
        float du = sprite != null ? sprite.getU1() - su0 : 1.0f, dv = sprite != null ? sprite.getV1() - sv0 : 1.0f;
        float invDu = Math.abs(du) > 1.0e-12f ? 1.0f / du : 0.0f;
        float invDv = Math.abs(dv) > 1.0e-12f ? 1.0f / dv : 0.0f;
        float sum = 0.0f;
        for (int sb = 0; sb < SCAN; sb++) {
            for (int sa = 0; sa < SCAN; sa++) {
                float a = (sa + 0.5f) / SCAN, b = (sb + 0.5f) / SCAN;
                if (grid == null) {
                    sum += 0.2126f * tintR + 0.7152f * tintG + 0.0722f * tintB;
                    continue;
                }
                int gx = RtEmissionGrid.cellIndex(sprite == null ? a
                        : localU(a, b, u[0], u[1], u[2], u[3], su0, invDu));
                int gy = RtEmissionGrid.cellIndex(sprite == null ? b
                        : localU(a, b, v[0], v[1], v[2], v[3], sv0, invDv));
                sum += 0.2126f * grid.r(gx, gy) * tintR + 0.7152f * grid.g(gx, gy) * tintG
                        + 0.0722f * grid.b(gx, gy) * tintB;
            }
        }
        float factor = source == RtMaterialDesc.EmissionSource.LAB_PBR ? 1.0f : stateEmission;
        return sum / (SCAN * SCAN) * factor * RtMaterialRegistry.EMISSIVE_STRENGTH * area * 0.25f;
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
        for (int k = 0; k < quads; k++) {
            int pb = k * 2 * PRIM_FLOATS;
            float gain = Math.max(1.0f, p[pb + PRIM_GAIN_LANE]);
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
            float u0 = uv[ub], v0 = uv[ub + 1];
            float u1 = uv[ub + 2], v1 = uv[ub + 3];
            float u2 = uv[ub + 4], v2 = uv[ub + 5];
            float u3 = uv[ub + 10], v3 = uv[ub + 11];
            TextureAtlasSprite sprite = sprites[2 * k];
            float su0 = 0.0f, sv0 = 0.0f, invDu = 1.0f, invDv = 1.0f;
            boolean localUv = sprite != null;
            if (localUv) {
                su0 = sprite.getU0();
                sv0 = sprite.getV0();
                float du = sprite.getU1() - su0;
                float dv = sprite.getV1() - sv0;
                invDu = Math.abs(du) > 1.0e-12f ? 1.0f / du : 0.0f;
                invDv = Math.abs(dv) > 1.0e-12f ? 1.0f / dv : 0.0f;
            }

            // Footprint scan over the quad's (a,b) parameter square. Fluid quads (null sprite) can't be
            // localized into the sprite rect; they sample the grid by (a,b) directly — positionally
            // approximate but color-exact, and fluid emitters (lava) are near-uniform anyway.
            float sumR = 0.0f, sumG = 0.0f, sumB = 0.0f;
            int emissive = 0;
            int aMin = SCAN, aMax = -1, bMin = SCAN, bMax = -1;
            for (int sb = 0; sb < SCAN; sb++) {
                float b = (sb + 0.5f) / SCAN;
                for (int sa = 0; sa < SCAN; sa++) {
                    float a = (sa + 0.5f) / SCAN;
                    float lu;
                    float lv;
                    if (localUv) {
                        float au = (1 - a) * (1 - b) * u0 + a * (1 - b) * u1 + a * b * u2 + (1 - a) * b * u3;
                        float av = (1 - a) * (1 - b) * v0 + a * (1 - b) * v1 + a * b * v2 + (1 - a) * b * v3;
                        lu = (au - su0) * invDu;
                        lv = (av - sv0) * invDv;
                    } else {
                        lu = a;
                        lv = b;
                    }
                    float w;
                    float r;
                    float g;
                    float bl;
                    if (grid != null) {
                        int cx = RtEmissionGrid.cellIndex(lu);
                        int cy = RtEmissionGrid.cellIndex(lv);
                        w = grid.weight(cx, cy);
                        r = grid.r(cx, cy);
                        g = grid.g(cx, cy);
                        bl = grid.b(cx, cy);
                    } else {
                        w = 1.0f; // uniform source without a grid: flat white (albedo unknown)
                        r = 1.0f;
                        g = 1.0f;
                        bl = 1.0f;
                    }
                    sumR += r;
                    sumG += g;
                    sumB += bl;
                    if (w > WEIGHT_EPS) {
                        emissive++;
                        if (sa < aMin) aMin = sa;
                        if (sa > aMax) aMax = sa;
                        if (sb < bMin) bMin = sb;
                        if (sb > bMax) bMax = sb;
                    }
                }
            }
            if (emissive == 0) {
                continue;
            }

            // Emissive-footprint bounding rectangle in (a,b), expanded to the scan cells' outer edges.
            float aLo = aMin / (float) SCAN, aHi = (aMax + 1) / (float) SCAN;
            float bLo = bMin / (float) SCAN, bHi = (bMax + 1) / (float) SCAN;
            int rectSamples = (aMax - aMin + 1) * (bMax - bMin + 1);
            float fill = emissive / (float) rectSamples;
            float rectArea = quadArea * (aHi - aLo) * (bHi - bLo);
            if (rectArea <= AREA_EPS) {
                continue;
            }

            // Rectangle-mean radiance: every emissive sample lies inside the rectangle, so
            // sum/rectSamples preserves the quad's total emissive power at rectArea. emissionStrength()
            // is the material's final HDR strength (EMISSIVE_STRENGTH baseline * any JSON multiplier,
            // baked in RtMaterialRegistry). The shader applies the runtime block-emissive global scale
            // consistently to this RIS path and to world.rchit's direct-hit emission.
            float tintR = p[pb + 4], tintG = p[pb + 5], tintB = p[pb + 6];
            float scale = factor * desc.emissionStrength() * gain / rectSamples;
            float leR = sumR * scale * tintR;
            float leG = sumG * scale * tintG;
            float leB = sumB * scale * tintB;
            float lum = 0.2126f * leR + 0.7152f * leG + 0.0722f * leB;
            // A block that needs the gain is listed however sparse its glow: left out, it would stay dim.
            if (lum < LE_LUM_EPS || (fill < minFillRatio && gain <= 1.0f)) {
                continue; // excluded: always-gathered on path hits, no energy lost
            }

            float aC = 0.5f * (aLo + aHi);
            float bC = 0.5f * (bLo + bHi);
            // Sprite-local UV frame of the rectangle (S3 exact-Le fetch): affine map from the light's
            // (s,t) in [-1,1]^2 to sprite-local UV, evaluated from the same bilinear corner map.
            float uvCu;
            float uvCv;
            float uvHuU;
            float uvHuV;
            float uvHvU;
            float uvHvV;
            if (localUv) {
                uvCu = localU(aC, bC, u0, u1, u2, u3, su0, invDu);
                uvCv = localU(aC, bC, v0, v1, v2, v3, sv0, invDv);
                uvHuU = localU(aHi, bC, u0, u1, u2, u3, su0, invDu) - uvCu;
                uvHuV = localU(aHi, bC, v0, v1, v2, v3, sv0, invDv) - uvCv;
                uvHvU = localU(aC, bHi, u0, u1, u2, u3, su0, invDu) - uvCu;
                uvHvV = localU(aC, bHi, v0, v1, v2, v3, sv0, invDv) - uvCv;
            } else {
                uvCu = aC;
                uvCv = bC;
                uvHuU = 0.5f * (aHi - aLo);
                uvHuV = 0.0f;
                uvHvU = 0.0f;
                uvHvV = 0.5f * (bHi - bLo);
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

            // OR (never overwrite) so unrelated TerrainPrim.flags bits — the portal tags written by
            // RtTerrainMesher — survive the light-buffer membership stamp on both triangles.
            int flagsA = Float.floatToRawIntBits(p[pb + PRIM_FLAGS_LANE]) | PRIM_FLAG_IN_LIGHT_BUFFER;
            int flagsB = Float.floatToRawIntBits(p[pb + PRIM_FLOATS + PRIM_FLAGS_LANE]) | PRIM_FLAG_IN_LIGHT_BUFFER;
            p[pb + PRIM_FLAGS_LANE] = Float.intBitsToFloat(flagsA);
            p[pb + PRIM_FLOATS + PRIM_FLAGS_LANE] = Float.intBitsToFloat(flagsB);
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

    /** Bilinear corner interpolation localized into the sprite rect (shared by U and V lanes). */
    private static float localU(float a, float b, float q0, float q1, float q2, float q3,
                                float origin, float inverse) {
        float atlas = (1 - a) * (1 - b) * q0 + a * (1 - b) * q1 + a * b * q2 + (1 - a) * b * q3;
        return (atlas - origin) * inverse;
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
