// What a surface is like where a ray stops at it: its colour, its normal and its material, from the tables the mesher
// and the resource pack left behind. Lighting is worked out in raygen.
//
// The closest-hit shaders ask here (world.rchit.slang).
//
// The addresses of the hit tables come with the push constants, not through the WorldPush struct: they are read at every
// single hit, and going through worldPushAddr first would cost a load just to find the address of the one that counts.
import world_common;
import math;
import portals;
import alpha;

// Compact canonical material-page bundles (binding 0 of this set holds the entity textures, see alpha.slang).
[[vk::binding(1, 1)]] Sampler2D materialSurface0Tex[];
[[vk::binding(2, 1)]] Sampler2D materialNormalAoTex[];
[[vk::binding(3, 1)]] Sampler2D materialSurface1Tex[];

public void payloadSetPacked(inout Payload payload, uint material, float roughness, float metalness,
        float emission, float sss, float ior, float transmission, uint emissionSource) {
    payload.flags = material | (emissionSource << PAYLOAD_EMISSION_SOURCE_SHIFT);
    payload.roughMetal = packHalf2(float2(roughness, metalness));
    payload.emissionSss = packHalf2(float2(emission, sss));
    payload.iorTransmission = packHalf2(float2(ior, transmission));
}

// Which side of a dielectric face this hit is on, shared by every hit path. Comes from the face
// orientation, so it is re-derived at each crossing instead of toggled (see PAYLOAD_DIELECTRIC_ENTERING).
public void payloadSetDielectric(inout Payload payload, uint material, bool entering) {
    if (material != MATERIAL_WATER && material != MATERIAL_DIELECTRIC) return;
    if (entering) payload.flags |= PAYLOAD_DIELECTRIC_ENTERING;
}

public uint materialEmissionSource(MaterialHeader header, float emission) {
    if (emission <= 0.0) return EMISSION_SOURCE_NONE;
    if ((header.features & MATERIAL_FEATURE_SPEC_EMISSION) != 0u) return EMISSION_SOURCE_LAB_PBR;
    if ((header.features & MATERIAL_FEATURE_HEURISTIC_EMISSION) != 0u) return EMISSION_SOURCE_HEURISTIC;
    return EMISSION_SOURCE_UNIFORM;
}

// Strength of the LabPBR _n ambient-occlusion (blue) applied to albedo. Kept mild because the path
// tracer already computes its own AO from sky-visibility rays (avoid double-darkening).
static const float NORMAL_AO_STRENGTH = 0.5;

// World-anchored raindrop rings for wet solid terrain. These are much smaller than the water-body
// ripples: each impact only perturbs the shading normal, so the ground reads as scattered little
// splashes catching the sky rather than as a displaced, wobbly block mesh.
float groundRippleHash(float2 p) {
    float3 q = frac(float3(p.x, 19.19, p.y) * 0.1031);
    q += dot(q, q.yzx + 33.33);
    return frac((q.x + q.y) * q.z);
}

float2 groundRainRippleGrad(float2 worldXZ, float timeSeconds, float rain, float footprint) {
    float strength = smoothstep(0.01, 0.24, saturate(rain))
            * (1.0 - smoothstep(0.16, 1.10, max(footprint, 0.0)));
    if (strength <= 1.0e-4) return float2(0.0, 0.0);

    static const float CELL = 0.55;
    static const float LIFE = 0.60;
    static const float SPEED = 0.46;
    static const float WIDTH = 0.038;
    static const float WAVE = 64.0;
    static const float AMPLITUDE = 0.0022;
    float2 baseCell = floor(worldXZ / CELL);
    float2 gradient = float2(0.0, 0.0);
    [unroll]
    for (int z = -1; z <= 1; ++z) {
        [unroll]
        for (int x = -1; x <= 1; ++x) {
            float2 cell = baseCell + float2(float(x), float(z));
            float h0 = groundRippleHash(cell + float2(11.7, 3.1));
            float h1 = groundRippleHash(cell + float2(37.2, 9.2));
            float h2 = groundRippleHash(cell + float2(73.4, 2.7));
            float2 impact = (cell + float2(0.15 + 0.70 * h0, 0.15 + 0.70 * h1)) * CELL;
            float age = frac(timeSeconds / LIFE + h2) * LIFE;
            float2 delta = worldXZ - impact;
            float radius = length(delta);
            if (radius < 1.0e-3) continue;
            float ringDistance = radius - age * SPEED;
            float ringUnit = ringDistance / WIDTH;
            if (abs(ringUnit) > 2.5) continue;
            float envelope = exp(-0.5 * ringUnit * ringUnit) * exp(-1.25 * age);
            float phase = ringDistance * WAVE;
            float slope = AMPLITUDE * envelope
                    * (-sin(phase) * WAVE - cos(phase) * ringDistance / (WIDTH * WIDTH));
            gradient += slope * (delta / radius);
        }
    }
    return gradient * strength;
}

static const float RAY_CONE_MIN_WIDTH = 1.0e-5;
static const float RAY_CONE_MIN_TEXEL_FOOTPRINT = 1.0e-4;
static const float RAY_CONE_MAX_LOD = 12.0;

public float2 texSizePx(Sampler2D t) {
    uint w, h;
    t.GetDimensions(w, h);
    return float2(w, h);
}

float rayConeHitWidth(uint rayCone, float t) {
    float2 cone = unpackHalf2(rayCone);
    return max(cone.x + cone.y * max(t, 0.0), RAY_CONE_MIN_WIDTH);
}

float edgeTexelsPerWorld(float3 p0, float3 p1, float2 uv0, float2 uv1, float2 textureSizePx) {
    float worldLen = length(p1 - p0);
    if (worldLen <= 1.0e-7) {
        return 0.0;
    }
    return length((uv1 - uv0) * textureSizePx) / worldLen;
}

// How many texels a pixel covers here, as a mip level: below 0 where a texel is larger than a pixel.
public float rayConeTexelScale(uint rayCone, float t, float2 textureSizePx, float3 p0, float3 p1, float3 p2,
        float2 uv0, float2 uv1, float2 uv2) {
    float texelsPerWorld = max(edgeTexelsPerWorld(p0, p1, uv0, uv1, textureSizePx),
            max(edgeTexelsPerWorld(p1, p2, uv1, uv2, textureSizePx),
                edgeTexelsPerWorld(p2, p0, uv2, uv0, textureSizePx)));
    return log2(max(rayConeHitWidth(rayCone, t) * texelsPerWorld, RAY_CONE_MIN_TEXEL_FOOTPRINT));
}

public float textureLod(float texelScale) {
    return clamp(texelScale, 0.0, RAY_CONE_MAX_LOD);
}

float rayConeUnitUvLod(uint rayCone, float t, float2 textureSizePx) {
    float footprint = max(rayConeHitWidth(rayCone, t) * max(textureSizePx.x, textureSizePx.y), RAY_CONE_MIN_TEXEL_FOOTPRINT);
    return clamp(log2(footprint), 0.0, RAY_CONE_MAX_LOD);
}

// LabPBR _n decode (shared): rotate the tangent-space normal into world space via a TBN built from the
// hit triangle's vertex positions (VK_KHR_ray_tracing_position_fetch) + UVs. `n` must already be
// oriented toward the viewer (`vdir`). Clamps the result above the horizon so grazing perturbations
// don't invert it through the surface (the black-spot fix). Returns AO (blue) via `ao`; falls back to
// `n` on a degenerate UV triangle. Instance transforms are translation-only, so object edges equal
// world edges.
float3 perturbNormal(float3 n, float3 p0, float3 p1, float3 p2, float2 t0, float2 t1, float2 t2, float3 vdir, float4 ntex, out float ao) {
    ao = 1.0;
    float2 g1 = t1 - t0;
    float2 g2 = t2 - t0;
    float det = g1.x * g2.y - g1.y * g2.x;
    if (abs(det) <= 1.0e-12) {
        return n;
    }
    float r = 1.0 / det;
    float3 traw = ((p1 - p0) * g2.y - (p2 - p0) * g1.y) * r;
    float3 T = normalize(traw - n * dot(n, traw));       // Gram-Schmidt against the viewer-oriented normal
    float3 B = cross(n, T) * (det < 0.0 ? -1.0 : 1.0);   // handedness from the UV winding
    float2 nxy = ntex.xy * 2.0 - 1.0;                    // R,G = tangent-space X,Y
    float nz = sqrt(max(0.0, 1.0 - dot(nxy, nxy)));      // reconstruct Z
    float3 nm = normalize(nxy.x * T + nxy.y * B + nz * n);
    float NoV = dot(nm, vdir);
    if (NoV < 0.02) {
        nm = normalize(nm + vdir * (0.02 - NoV));        // keep above the horizon (no flip)
    }
    ao = lerp(1.0, ntex.b, NORMAL_AO_STRENGTH);
    return nm;
}

public struct Surface {
    public float3 normal;
    public float3 f0;
    public float roughness;
    public float metalness;
    public float emission;
    public float sss;
    public float ao;
};

// Canonical material pages use a compact page index shared by their three dedicated arrays.
// When height-map smoothing is disabled (WORLD_FLAG_POM_SMOOTHING off), every LabPBR channel snaps to
// exact mip texel centres, so "off" is genuinely pixel-aligned rather than merely applying nearest
// filtering to some channels while leaving the mapped normals smooth. The height field itself is not
// affected by the toggle any more: POM intersects it as per-texel columns, which is texel-exact by
// construction (parallaxColumnHeight).
bool pomSmoothingEnabled(WorldPushConstants pc) {
    return (ConstPtr<WorldPush>(pc.worldPushAddr)[0].flags & WORLD_FLAG_POM_SMOOTHING) != 0u;
}

float2 snapUvToTexelCentre(Sampler2D pageTex, float2 uv, inout float lod) {
    uint w, h;
    pageTex.GetDimensions(w, h);
    float mip = floor(lod);
    float2 size = max(float2(1.0, 1.0), floor(float2(w, h) / exp2(mip)));
    lod = mip;
    return (floor(uv * size) + 0.5) / size;
}

float4 samplePageSurface0(WorldPushConstants pc, uint page, float2 uv, float lod) {
    Sampler2D pageTex = materialSurface0Tex[NonUniformResourceIndex(page)];
    if (!pomSmoothingEnabled(pc)) uv = snapUvToTexelCentre(pageTex, uv, lod);
    return pageTex.SampleLevel(uv, lod);
}
float4 samplePageSurface1(WorldPushConstants pc, uint page, float2 uv, float lod) {
    Sampler2D pageTex = materialSurface1Tex[NonUniformResourceIndex(page)];
    if (!pomSmoothingEnabled(pc)) uv = snapUvToTexelCentre(pageTex, uv, lod);
    return pageTex.SampleLevel(uv, lod);
}
float4 samplePageNormalAo(WorldPushConstants pc, uint page, float2 uv, float lod) {
    Sampler2D pageTex = materialNormalAoTex[NonUniformResourceIndex(page)];
    if (!pomSmoothingEnabled(pc)) uv = snapUvToTexelCentre(pageTex, uv, lod);
    return pageTex.SampleLevel(uv, lod);
}

// ---- Parallax Occlusion Mapping -------------------------------------------------------------------
//
// The LabPBR height field (alpha of the _n page) is intersected as REAL geometry, exactly the way the
// classic cloud deck is (see cloudClassicBoxes in clouds.slang): every height texel is a box column
// standing on the base plane, and the view ray walks that 2D texel grid — Amanatides & Woo, the same
// walk the cloud cells use — stopping at the first column it cannot pass. That is what a layer march
// fundamentally cannot do: sampling the field at N fixed depths only ever produces a stack of flat
// slices, so a grazing or very close view sees the slices themselves, and sees THROUGH them, because a
// layer has no sides. Walking the grid gives every texel its four side walls for free. The hit is
// either a column TOP (flat, keeps the LabPBR normal map) or a column SIDE WALL, reported with the
// wall's own normal so it shades — and visually occludes — like the solid face it stands for.
//
// The base plane at relief depth 1 closes the volume, so the walk always terminates on a surface; a
// ray never escapes out of the bottom of the field.
//
// Cost per step is the same single height sample the layer march paid, but a step is now a texel
// crossing: a head-on view resolves in one sample instead of always paying the full layer count, and
// only grazing views walk far. parallaxParams.y bounds that walk (see PARALLAX_MIN/MAX_CROSSINGS).

// Relief is traced where a texel is at least this large on the screen, in log2(1 / pixels), and fades to the flat face
// over the first range of distances: from 4 pixels on in full, below 1.5 not at all. A column's side is narrower than
// its texel. Farther away it is a dark dot of one pixel that comes and goes with the jitter, and noise to any
// denoiser. The normal map shows the relief from there.
static const float PARALLAX_FULL_TEXEL_SCALE = -2.0;
static const float PARALLAX_FLAT_TEXEL_SCALE = -0.6;

public struct ParallaxHit {
    public float2 uv;      // atlas UV to shade with (displaced when the height field moved the hit)
    public float3 normal;  // world-space normal of the surface that was actually hit
    public bool wall;      // true when a column side wall was hit: `normal` is a tangent axis, not the face normal
};

public ParallaxHit parallaxFlat(float2 atlasUv, float3 geometricNormal) {
    ParallaxHit hit;
    hit.uv = atlasUv;
    hit.normal = geometricNormal;
    hit.wall = false;
    return hit;
}

// Height of one column. The columns ARE texels, so this always samples the texel centre of a whole mip
// level: a bilinear tap between two texels would round the box corners back off and reintroduce exactly
// the smeared, sideless relief the grid walk exists to remove.
float parallaxColumnHeight(MaterialHeader header, int2 texel, float2 grid, float mip) {
    float2 pageUv = header.materialUv.xy + ((float2(texel) + 0.5) / grid) * header.materialUv.zw;
    return materialNormalAoTex[NonUniformResourceIndex(header.texturePage)].SampleLevel(pageUv, mip).a;
}

// The texel of the sprite that stands at `cell` of the endless grid the walk crosses. Never one of a neighbouring
// atlas sprite. Past a border the next block goes on, and if it is the same block (TERRAIN_PRIM_GOES_ON_*) so does the
// picture, from its other border. If it is not, this one comes back the way it went: started again there, the earth of
// a grass block ended in a line of the green of its upper edge.
int2 parallaxTexel(int2 cell, int2 grid, uint primFlags) {
    int2 tile = int2(floor(float2(cell) / float2(grid)));
    int2 texel = cell - tile * grid;
    uint aside = tile.x < 0 ? TERRAIN_PRIM_GOES_ON_LEFT : TERRAIN_PRIM_GOES_ON_RIGHT;
    uint along = tile.y < 0 ? TERRAIN_PRIM_GOES_ON_UP : TERRAIN_PRIM_GOES_ON_DOWN;
    if ((tile.x & 1) != 0 && (primFlags & aside) == 0u) texel.x = grid.x - 1 - texel.x;
    if ((tile.y & 1) != 0 && (primFlags & along) == 0u) texel.y = grid.y - 1 - texel.y;
    return clamp(texel, int2(0, 0), grid - int2(1, 1));
}

// The grass that hangs over the side of a grass block is a picture of its own in front of this one, which has it
// painted on as well, in a green that vanilla never shows. A ray that comes to such a texel has gone in below the
// hanging grass: there is earth, of which the lower half of the sprite is full.
int2 parallaxBehindOverlay(MaterialHeader header, int2 texel, int2 grid, float mip) {
    if ((header.features & MATERIAL_FEATURE_UNDER_OVERLAY) == 0u) {
        return texel;
    }
    float2 pageUv = header.materialUv.xy + ((float2(texel) + 0.5) / float2(grid)) * header.materialUv.zw;
    float hidden = materialSurface1Tex[NonUniformResourceIndex(header.texturePage)].SampleLevel(pageUv, mip).a;
    return hidden > 0.5 ? int2(texel.x, min(texel.y + grid.y / 2, grid.y - 1)) : texel;
}

// Column grid of one sprite at a whole mip level: one cell per height texel.
float2 parallaxGrid(MaterialHeader header, float mip) {
    uint pageWidth, pageHeight;
    materialNormalAoTex[NonUniformResourceIndex(header.texturePage)].GetDimensions(pageWidth, pageHeight);
    float2 pageTexels = max(float2(1.0, 1.0), floor(float2(pageWidth, pageHeight) / exp2(mip)));
    return max(float2(1.0, 1.0), floor(pageTexels * header.materialUv.zw + 0.5));
}

// Trace the height field for one hit. The configured camera distance keeps full relief through 80% of
// its range, then fades continuously so the cutoff cannot visibly pop.
//
// `repeat` says whether the walk may go on past the border of the sprite. On blocks it does (parallaxTexel; `primFlags`
// are the terrain triangle's), so the relief runs uninterrupted into the block border. That is what removes the old
// inward "suction" at block edges: the previous code faded the displacement to zero over the last texels of the sprite,
// which squeezed the whole border band toward the middle of the face. Entity textures are model atlases whose islands
// must not bleed into each other, so they keep the narrow border fade and stop at the sprite instead.
public ParallaxHit parallaxTrace(WorldPushConstants pc, RayCandidate hit, MaterialHeader header, float2 atlasUv, float texelScale,
        float3 geometricNormal, float3 p0, float3 p1, float3 p2, float2 uv0, float2 uv1, float2 uv2, float3 vdir, bool repeat,
        uint primFlags) {
    ParallaxHit flatHit = parallaxFlat(atlasUv, geometricNormal);
    if ((header.features & MATERIAL_FEATURE_NORMAL) == 0u || texelScale >= PARALLAX_FLAT_TEXEL_SCALE) {
        return flatHit;
    }

    float2 g1 = uv1 - uv0;
    float2 g2 = uv2 - uv0;
    float det = g1.x * g2.y - g1.y * g2.x;
    if (abs(det) <= 1.0e-12) {
        return flatHit;
    }

    float3 n = geometricNormal;
    float r = 1.0 / det;
    float3 traw = ((p1 - p0) * g2.y - (p2 - p0) * g1.y) * r;
    float3 T = normalize(traw - n * dot(n, traw));
    float3 B = cross(n, T) * (det < 0.0 ? -1.0 : 1.0);
    float rawNoV = max(dot(vdir, n), 0.0);
    float3 viewTs = float3(dot(vdir, T), dot(vdir, B), max(rawNoV, 0.08));

    float2 localUv = clamp((atlasUv - header.albedoUv.xy) * header.albedoUv.zw,
            float2(0.0, 0.0), float2(1.0, 1.0));
    WorldPush worldPush = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    float4 parallaxParams = worldPush.parallaxParams;
    float maxDistance = max(parallaxParams.w, 1.0);
    float3 hitPosition = hit.origin + hit.dir * hit.t;
    float cameraDistance = length(hitPosition - worldPush.camOffset);
    float distanceFade = 1.0 - smoothstep(maxDistance * 0.8, maxDistance, cameraDistance);
    // Only suppress the singular near-horizontal case; a wider fade would override the distance slider.
    float grazingFade = smoothstep(0.002, 0.006, rawNoV);
    // Block sprites need no border fade at all: the walk goes on. Entity sprites still get one, because for them the
    // walk has to stop at the border and a hard stop would pop.
    float edgeFade = 1.0;
    if (!repeat) {
        float edgeDistance = min(min(localUv.x, 1.0 - localUv.x), min(localUv.y, 1.0 - localUv.y));
        edgeFade = smoothstep(0.015, 0.09, edgeDistance);
    }
    float sizeFade = 1.0 - smoothstep(PARALLAX_FULL_TEXEL_SCALE, PARALLAX_FLAT_TEXEL_SCALE, texelScale);
    float reliefDepth = parallaxParams.x * distanceFade * grazingFade * edgeFade * sizeFade;
    if (reliefDepth <= 1.0e-5) {
        return flatHit;
    }

    // Column grid: one cell per texel of the sprite. The texels are larger than a pixel here, so this is mip 0.
    float maxMaterialLod = float((header.features >> MATERIAL_MAX_LOD_SHIFT) & MATERIAL_MAX_LOD_MASK);
    float mip = 0.0;
    int maxCrossings = clamp(int(round(parallaxParams.y)), PARALLAX_MIN_CROSSINGS, PARALLAX_MAX_CROSSINGS);
    float2 grid = parallaxGrid(header, mip);

    // Walk parameter is the relief depth itself: z = 0 at the geometric face, z = 1 at the base plane.
    // fullDelta is the local UV the ray travels over that whole range, so the crossings the walk would
    // need are its extent in texels. A very grazing view of a high-resolution pack can need thousands;
    // rather than truncate the ray (which smears a band exactly where the relief is most visible), drop
    // to a coarser mip — fewer, bigger columns — until the full depth range fits inside the budget.
    float2 fullDelta = -(viewTs.xy / viewTs.z) * reliefDepth;
    float needed = abs(fullDelta.x) * grid.x + abs(fullDelta.y) * grid.y + 1.0;
    if (needed > float(maxCrossings)) {
        mip = min(mip + ceil(log2(needed / float(maxCrossings))), maxMaterialLod);
        grid = parallaxGrid(header, mip);
    }

    float2 texelPos = localUv * grid;
    float2 dirTexels = fullDelta * grid;   // texels travelled per unit of relief depth
    int2 cell = clamp(int2(floor(texelPos)), int2(0, 0), int2(grid) - int2(1, 1));
    int2 firstCell = cell;
    int2 texel = cell;
    int2 stepDir = int2(dirTexels.x >= 0.0 ? 1 : -1, dirTexels.y >= 0.0 ? 1 : -1);
    float2 tDelta = float2(abs(dirTexels.x) > 1.0e-8 ? 1.0 / abs(dirTexels.x) : 1.0e30,
                           abs(dirTexels.y) > 1.0e-8 ? 1.0 / abs(dirTexels.y) : 1.0e30);
    float2 edge = float2(stepDir.x > 0 ? float(cell.x) + 1.0 : float(cell.x),
                         stepDir.y > 0 ? float(cell.y) + 1.0 : float(cell.y));
    float2 tMax = float2(abs(dirTexels.x) > 1.0e-8 ? (edge.x - texelPos.x) / dirTexels.x : 1.0e30,
                         abs(dirTexels.y) > 1.0e-8 ? (edge.y - texelPos.y) / dirTexels.y : 1.0e30);

    float enterDepth = 0.0;   // depth at which the ray entered `cell`
    int enterAxis = -1;       // 0 = crossed a u wall, 1 = a v wall, -1 = started here (no wall behind it)
    float hitDepth = 0.0;
    int wallAxis = -1;
    bool resolved = false;

    [loop]
    for (int crossing = 0; crossing < maxCrossings; ++crossing) {
        // A column occupies [top, 1] in depth; top == 0 is a texel flush with the face, top == 1 an
        // empty cell that only the base plane closes.
        texel = parallaxTexel(cell, int2(grid), primFlags);
        float top = 1.0 - parallaxColumnHeight(header, texel, grid, mip);
        float exitDepth = min(min(tMax.x, tMax.y), 1.0);
        if (exitDepth >= top) {
            // The ray reaches this column's height before leaving the cell, so this is the hit. If it
            // was already below the top when it entered, it never saw the top face: it ran into the
            // side WALL at the cell boundary — the surface a layer march has no representation for.
            resolved = true;
            if (enterAxis >= 0 && enterDepth > top) {
                hitDepth = enterDepth;
                wallAxis = enterAxis;
            } else {
                hitDepth = max(top, enterDepth);
            }
            break;
        }
        if (tMax.x < tMax.y) {
            enterDepth = tMax.x;
            cell.x += stepDir.x;
            tMax.x += tDelta.x;
            enterAxis = 0;
        } else {
            enterDepth = tMax.y;
            cell.y += stepDir.y;
            tMax.y += tDelta.y;
            enterAxis = 1;
        }
        if (!repeat && (any(cell < int2(0, 0)) || any(cell >= int2(grid)))) {
            return flatHit; // model atlas: leaving the sprite must not sample a neighbouring island
        }
    }
    if (!resolved) {
        // Crossing budget spent (very grazing view, very deep relief, or a high-resolution pack): stop
        // the ray where it stands instead of snapping back to the flat face, which would pop.
        hitDepth = enterDepth;
        texel = parallaxTexel(cell, int2(grid), primFlags);
    }
    if (any(cell != firstCell)) {
        texel = parallaxBehindOverlay(header, texel, int2(grid), mip);
    }

    // Where in the texel. Not on its rim: the last texel's is the first of the next atlas sprite.
    float2 within = clamp(texelPos + dirTexels * hitDepth - float2(cell), float2(0.01, 0.01), float2(0.99, 0.99));
    // A wall belongs to the column it closes, so shade it with that column's own texel: sampling
    // exactly on the boundary would blend in the neighbour the ray just left.
    if (wallAxis == 0) {
        within.x = 0.5;
    } else if (wallAxis == 1) {
        within.y = 0.5;
    }
    float2 hitLocalUv = (float2(texel) + within) / grid;

    ParallaxHit found;
    found.uv = header.albedoUv.xy + hitLocalUv / header.albedoUv.zw;
    found.wall = wallAxis >= 0;
    found.normal = geometricNormal;
    if (wallAxis >= 0) {
        // A wall faces back along the axis the ray crossed, so it always faces the viewer by
        // construction. It is tilted PARALLAX_WALL_TILT toward the face because the renderer reuses the
        // shading normal as the ray-spawn basis: a normal exactly parallel to the face would offset the
        // next bounce along the face plane and send half of its cosine hemisphere into the solid block.
        // The tangent-space normal map stays out of it — it is authored for the face, not for a side.
        float3 wall = wallAxis == 0 ? T * float(-stepDir.x) : B * float(-stepDir.y);
        found.normal = normalize(wall + geometricNormal * PARALLAX_WALL_TILT);
    }
    return found;
}

// Texels darker than this share of the brightest do not glow: RtEmissionHeuristic.DARK_FLOOR.
static const float GLOW_DARK_FLOOR = 0.1;

// Metal reflects in its own colour. Hoppers, anvils, chains and netherite were black that way: they showed a twentieth
// of the room around them. Below BARE_METAL a texel turns to paint in its colour, with a dull shine on top.
static const float DARK_METAL = 0.08;
static const float BARE_METAL = 0.25;
static const float3 DARK_METAL_F0 = float3(0.09, 0.09, 0.09);

// RtEmissionHeuristic.brightness: how bright a texel looks as a light.
float glowBrightness(float3 texel) {
    return 0.5 * (luminance(texel) + max(texel.r, max(texel.g, texel.b)));
}

// The sole terrain/entity material evaluation path. LabPBR categorical bytes have already been
// decoded on the CPU; every sample below is a continuously filterable physical channel with semantic mips.
// texel: the sprite's own colour, without tint.
public Surface evaluateMaterial(WorldPushConstants pc, MaterialHeader header, float2 atlasUv, float lod, float3 albedo,
        float3 geometricNormal, float3 p0, float3 p1, float3 p2,
        float2 uv0, float2 uv1, float2 uv2, float3 vdir,
        float fallbackRoughness, float fallbackMetalness, float fallbackEmission, bool allowSss,
        float3 texel) {
    Surface surface;
    surface.normal = geometricNormal;
    surface.roughness = fallbackRoughness;
    float bare = smoothstep(DARK_METAL, BARE_METAL, max(albedo.r, max(albedo.g, albedo.b)));
    surface.metalness = fallbackMetalness * bare;
    surface.f0 = lerp(float3(0.04, 0.04, 0.04), lerp(DARK_METAL_F0 + 0.8 * albedo, albedo, bare), fallbackMetalness);
    surface.emission = fallbackEmission;
    surface.sss = 0.0;
    surface.ao = 1.0;

    float2 localUv = clamp((atlasUv - header.albedoUv.xy) * header.albedoUv.zw,
            float2(0.0, 0.0), float2(1.0, 1.0));
    float2 pageUv = header.materialUv.xy + localUv * header.materialUv.zw;
    float maxMaterialLod = float((header.features >> MATERIAL_MAX_LOD_SHIFT) & MATERIAL_MAX_LOD_MASK);
    float materialLod = min(lod, maxMaterialLod);
    uint page = header.texturePage;
    if ((header.features & (MATERIAL_FEATURE_SPEC | MATERIAL_FEATURE_HEURISTIC_EMISSION)) != 0u) {
        float4 surface0 = samplePageSurface0(pc, page, pageUv, materialLod);
        if ((header.features & MATERIAL_FEATURE_SPEC) != 0u) {
            float4 surface1 = samplePageSurface1(pc, page, pageUv, materialLod); // LabPBR F0
            surface.roughness = surface0.r;
            surface.metalness = surface0.g;
            surface.sss = allowSss ? surface0.a : 0.0;
            surface.f0 = surface1.rgb;
        }
        if ((header.features & MATERIAL_FEATURE_SPEC_EMISSION) != 0u) {
            surface.emission = surface0.b;
        } else if ((header.features & MATERIAL_FEATURE_HEURISTIC_EMISSION) != 0u) {
            // Eligibility is compiled from block-state semantics; the primitive's exact light level
            // supplies strength, while the page supplies only the normalized spatial mask.
            float mask = surface0.b;
            if (header.animatedGlow > 0.0) {
                float brightness = min(glowBrightness(texel) / header.animatedGlow, 1.0);
                float shown = brightness >= GLOW_DARK_FLOOR ? brightness * brightness * brightness : 0.0;
                mask = lerp(shown, mask, saturate(lod)); // from afar the mean over the frames, as in the page
            }
            surface.emission = mask * fallbackEmission;
        }
    }
    // Final HDR emission strength (EMISSIVE_STRENGTH baseline * any JSON multiplier), baked in Java at
    // material-compile time and packed unconditionally — see MATERIAL_EMISSION_STRENGTH_SHIFT. 0 for
    // non-emissive materials, so this multiply is always safe (and a no-op) when nothing above ran.
    // Runtime global light scales are applied later in raygen so block and dynamic emitters can differ.
    float strength = float((header.features >> MATERIAL_EMISSION_STRENGTH_SHIFT)
            & MATERIAL_EMISSION_STRENGTH_MASK)
            * (MATERIAL_MAX_EMISSION_STRENGTH / float(MATERIAL_EMISSION_STRENGTH_MASK));
    if (strength <= 0.0 && fallbackEmission > 0.0) {
        strength = MATERIAL_DEFAULT_DYNAMIC_EMISSION_STRENGTH;
    }
    surface.emission *= strength;
    if ((header.features & MATERIAL_FEATURE_NORMAL) != 0u) {
        float4 normalAo = samplePageNormalAo(pc, page, pageUv, materialLod);
        surface.normal = perturbNormal(geometricNormal, p0, p1, p2, uv0, uv1, uv2,
                vdir, normalAo, surface.ao);
    }
    return surface;
}

// Block-breaking overlay: shared by opaque terrain AND stained-glass/ice. Reconstructs the hit position
// in the same rebased space the breaking list was pushed in, nudges it into the solid block along
// -normal to get the block's integer coordinate, then decal-projects the local [0,1] position onto
// whichever axis pair the normal is most aligned with (same idea as vanilla's
// SheetedDecalTextureGenerator) and blends the matching destroy-stage crack texture in.
float3 applyBreaking(WorldPushConstants pc, RayCandidate hit, float3 albedo, uint rayCone, float3 n) {
    ConstPtr<WorldPush> pcRef = ConstPtr<WorldPush>(pc.worldPushAddr);
    uint breakCount = pcRef[0].breakCount;
    if (breakCount == 0u) {
        return albedo;
    }
    float3 hitPos = hit.origin + hit.dir * hit.t;
    int3 blockPos = int3(floor(hitPos - n * 0.01));
    for (uint bi = 0u; bi < breakCount; ++bi) {
        int4 ps = pcRef[0].breaking[bi].posSlot;
        if (all(ps.xyz == blockPos)) {
            return underCracks(pc, uint(ps.w), hitPos - float3(blockPos), n, albedo, rayCone, hit.t);
        }
    }
    return albedo;
}

// A colour with the cracks of that texture slot over it, at a place given within the block. Vanilla multiplies the two
// as they show on the display and doubles the result, so a crack has a dark bottom and a bright edge.
public float3 underCracks(WorldPushConstants pc, uint textureSlot, float3 local, float3 n, float3 albedo,
                          uint rayCone, float hitT) {
    float3 an = abs(n);
    float2 decalUv = (an.x >= an.y && an.x >= an.z) ? local.zy
                   : (an.y >= an.z) ? local.xz
                   : local.xy;
    float decalLod = rayConeUnitUvLod(rayCone, hitT, texSizePx(entityAlbedoTex[NonUniformResourceIndex(safeTextureSlot(textureSlot, pc.debugViewPacked))]));
    float4 crack = entityAlbedoTex[NonUniformResourceIndex(safeTextureSlot(textureSlot, pc.debugViewPacked))].SampleLevel(decalUv, decalLod);
    float3 blended = srgbToLinear(saturate(2.0 * crack.rgb * linearToSrgb(saturate(albedo))));
    return lerp(albedo, blended, crack.a);
}

// Distant Horizons / Voxy mini-material shading defaults. The coarse VBO retains only a one-byte
// material class, so these map that class onto plausible PBR parameters.
float dhMaterialRoughness(uint material, float fallbackRoughness) {
    if (material == DH_MATERIAL_METAL) return 0.28;
    if (material == DH_MATERIAL_SNOW) return 0.38;
    if (material == DH_MATERIAL_WOOD) return 0.72;
    if (material == DH_MATERIAL_STONE) return 0.78;
    if (material == DH_MATERIAL_DEEPSLATE) return 0.84;
    if (material == DH_MATERIAL_TERRACOTTA) return 0.76;
    if (material == DH_MATERIAL_LEAVES) return 0.84;
    if (material == DH_MATERIAL_GRASS) return 0.92;
    if (material == DH_MATERIAL_DIRT) return 0.96;
    if (material == DH_MATERIAL_SAND) return 0.98;
    if (material == DH_MATERIAL_NETHER_STONE) return 0.88;
    if (material == DH_MATERIAL_LAVA) return 0.68;
    if (material == DH_MATERIAL_ILLUMINATED) return clamp(fallbackRoughness, 0.18, 0.90);
    return clamp(fallbackRoughness, 0.25, 1.0);
}

float dhMaterialMetalness(uint material, float fallbackMetalness) {
    if (material == DH_MATERIAL_METAL) return 1.0;
    if (material == DH_MATERIAL_ILLUMINATED) return clamp(fallbackMetalness, 0.0, 1.0);
    return 0.0;
}

float dhMaterialSss(uint material) {
    if (material == DH_MATERIAL_LEAVES) return 0.18;
    if (material == DH_MATERIAL_GRASS) return 0.055;
    if (material == DH_MATERIAL_SNOW) return 0.08;
    return 0.0;
}

// What a ray of the sun map has stopped at, which wants to know no more: whether light goes on through it. Terrain says
// so by its geometry bucket, as it does to a shadow ray. (Distant glass is among the solid blocks.)
public uint unshadedTerrain(RayCandidate hit) {
    return (hit.geometry & 3u) >= BUCKET_TRANSLUCENT ? MATERIAL_DIELECTRIC : MATERIAL_OPAQUE;
}

// How much light a distant lamp gives a diffuse bounce at most. The lamps nearby are aimed at; these are only ever met
// by chance, and at full strength each such chance is a bright speck.
static const float DISTANT_BOUNCE_EMISSION = 1.5;
// The gaps in distant leaves show the leaves behind them, in their shade: this much of the average colour.
static const float DISTANT_LEAF_GAP = 0.45;

// Where on its block a ray met a face: u and v of the texture as a block without a rotation of its own shows it, and
// the directions they run in.
struct FaceFrame {
    float2 uv;
    float3 u;
    float3 v;
};

FaceFrame distantFaceFrame(float3 n, float3 pos) {
    FaceFrame f;
    float3 an = abs(n);
    if (an.y > max(an.x, an.z)) {
        f.u = float3(1.0, 0.0, 0.0);
        f.v = float3(0.0, 0.0, n.y > 0.0 ? 1.0 : -1.0);
    } else {
        f.u = an.x > an.z ? float3(0.0, 0.0, n.x > 0.0 ? -1.0 : 1.0) : float3(n.z > 0.0 ? 1.0 : -1.0, 0.0, 0.0);
        f.v = float3(0.0, -1.0, 0.0);
    }
    f.uv = frac(float2(dot(pos, f.u), dot(pos, f.v)));
    return f;
}

// Distant terrain of which only the colour and the mini-material class are known.
void shadeDistantTerrain(WorldPushConstants pc, RayCandidate hit, TerrainPrim dpr, inout Payload payload) {
    float3 sourceNormal = normalize(dpr.normal.xyz);
    float3 dn = sourceNormal;
    if (dot(dn, -hit.dir) < 0.0) dn = -dn;
    uint dhSurface = uint(dpr.tint.w + 0.5);
    uint dhMaterial = dpr.flags;
    bool dhWater = dhSurface == DH_SURFACE_WATER;
    bool dhGlass = dhSurface == DH_SURFACE_GLASS;
    bool dhEmissive = dhSurface == DH_SURFACE_EMISSIVE;
    bool dhEmissiveGlass = dhSurface == DH_SURFACE_EMISSIVE_GLASS;
    float dhEmission = (dhEmissive || dhEmissiveGlass) ? clamp(asfloat(dpr.aux0), 0.0, 4.0) : 0.0;
    MaterialHeader dhHeader = ConstPtr<MaterialHeader>(pc.materialTableAddr)[safeMaterialId(dpr.materialId, pc.restirModePacked)];

    if (dhGlass || dhEmissiveGlass) {
        float opticalAlpha = clamp(asfloat(dhEmissiveGlass ? dpr.aux1 : dpr.aux0), 0.04, 0.80);
        float3 glassTint = glassTransmissionFilter(dpr.tint.rgb, opticalAlpha);
        float ior = max(dhHeader.params.z, 1.45);
        float f0Base = (ior - 1.0) / (ior + 1.0);
        float f0Scalar = f0Base * f0Base;
        payload.albedo = half3(glassTint);
        payload.normal = half3(dn);
        payload.hitT = hit.t;
        payload.motionPrev = half3(0.0h, 0.0h, 0.0h);
        payload.f0 = half3(float3(f0Scalar, f0Scalar, f0Scalar));
        payloadSetPacked(payload, MATERIAL_DIELECTRIC,
                clamp(dhHeader.params.x, 0.025, 0.16), 0.0, dhEmission, 0.0,
                ior, max(dhHeader.params.w, 0.97),
                dhEmissiveGlass ? EMISSION_SOURCE_UNIFORM : EMISSION_SOURCE_NONE);
        payloadSetDielectric(payload, MATERIAL_DIELECTRIC,
                dot(hit.dir, sourceNormal) < 0.0);
        return;
    }

    if (dhWater) {
        // A coarse LOD voxel is a sparse surface approximation, not a watertight column: pushing a
        // real water medium here would accumulate Beer-Lambert absorption through generated
        // bottom/side faces and turn distant lakes into black sheets (the fork's voxy-compat bug).
        // Our unified dielectric raygen derives the medium from the payload, so the safe adaptation
        // is a glossy opaque water-tinted surface: correct colour and a plausible sun highlight at
        // horizon distances, with zero medium-stack interaction.
        //
        // What makes it read as water rather than as a painted block is the split between the two
        // lobes. Open water returns very little light diffusely (a few percent, coloured by what is
        // dissolved in it); nearly everything the eye sees at a distance is the mirror reflection of
        // the sky, which grows towards the horizon with Fresnel. Using the biome tint as a full
        // diffuse albedo instead lit the surface like blue concrete. So: a dim, tint-coloured body
        // term, the dielectric F0 of water, and a roughness low enough for a clean sky reflection
        // but not zero, which keeps the sun's glitter path from aliasing on coarse LOD faces.
        payload.albedo = half3(dpr.tint.rgb * DH_WATER_BODY_ALBEDO);
        payload.normal = half3(dn);
        payload.hitT = hit.t;
        payload.motionPrev = half3(0.0h, 0.0h, 0.0h);
        payload.f0 = half3(0.02h, 0.02h, 0.02h);
        payloadSetPacked(payload, MATERIAL_OPAQUE, DH_WATER_ROUGHNESS, 0.0, 0.0, 0.0,
                1.333, 0.0, EMISSION_SOURCE_NONE);
        return;
    }

    payload.albedo = half3(dpr.tint.rgb);
    payload.normal = half3(dn);
    payload.hitT = hit.t;
    payload.motionPrev = half3(0.0h, 0.0h, 0.0h);
    float dhRoughness = dhMaterialRoughness(dhMaterial, dhHeader.params.x);
    float dhMetalness = dhMaterialMetalness(dhMaterial, dhHeader.params.y);
    float dhSss = dhMaterialSss(dhMaterial);
    payload.f0 = half3(lerp(float3(0.04, 0.04, 0.04), dpr.tint.rgb, dhMetalness));
    payloadSetPacked(payload, MATERIAL_OPAQUE, dhRoughness, dhMetalness, dhEmission, dhSss,
            max(dhHeader.params.z, 1.0), 0.0,
            dhEmissive ? EMISSION_SOURCE_UNIFORM : EMISSION_SOURCE_NONE);
    return;
}

// Terrain: of a loaded section, or that of Distant Horizons and Voxy. tp0 to tp2 are the corners of the triangle. False,
// with nothing written, is only for a raygen shader's own rays: this surface is left to the closest-hit shader.
public bool shadeTerrain(WorldPushConstants pc, RayCandidate hit, float3 tp0, float3 tp1, float3 tp2,
        inout Payload payload) {
    uint rayCone = payload.rayCone;
    // Camera and mirror-chain rays carry PAYLOAD_SHOW_CELESTIAL; diffuse continuation rays do not. Read
    // before anything below rewrites payload.flags with the hit's material bits.
    bool cameraOrMirrorRay = (payload.flags & PAYLOAD_SHOW_CELESTIAL) != 0u;

    bool distant = (hit.instance & DH_INSTANCE_KIND) == DH_INSTANCE_KIND;
    uint4 hitLimits = ConstPtr<WorldPush>(pc.worldPushAddr)[0].hitTableLimits;
    uint index = distant ? hit.instance & IDX_MASK : hit.instance;
    if (!hitIndexInRange(pc.worldPushAddr, distant ? HIT_FAULT_LOD_INSTANCE : HIT_FAULT_TERRAIN_INSTANCE, index,
                         distant ? hitLimits.y : hitLimits.x, hit.tag)) {
        return true; // payload untouched: raygen reads the miss sentinel
    }
    uint64_t table = distant ? pc.dhTableAddr : pc.tableAddr;
    Section sec = ConstPtr<Section>(table)[index];
    // Any-hit/SBT opt: the section BLAS has one fixed geometry per material bucket (solid / cutout /
    // translucent / water). The primitive index restarts at 0 per geometry, so re-add this geometry's
    // triangle base to land in the section's packed prim/uv arrays (concatenated in BUCKET order).
    // Water prims keep tint.w == 1, converted to the packed material enum below.
    uint pid = hit.primitive + sectionTriBase(table, index, hit.geometry);
    if (!hitIndexInRange(pc.worldPushAddr, distant ? HIT_FAULT_LOD_PRIM : HIT_FAULT_TERRAIN_PRIM, pid,
                         sec.primCount, hit.tag)) {
        return true;
    }
    TerrainPrim pr = ConstPtr<TerrainPrim>(sec.primAddr)[pid];
    if (distant && uint(pr.tint.w + 0.5) != DH_SURFACE_LOOK) {
        shadeDistantTerrain(pc, hit, pr, payload);
        return true;
    }
    MaterialHeader materialHeader = ConstPtr<MaterialHeader>(pc.materialTableAddr)[safeMaterialId(pr.materialId, pc.restirModePacked)];
    float3 n = normalize(pr.normal.xyz);
    float3 tint = pr.tint.rgb;
    float3 across = cross(tp1 - tp0, tp2 - tp0);
    if (!distant && abs(dot(across, n)) < 0.9 * length(across) && (pr.flags & TERRAIN_PRIM_BENT) == 0u) {
        recordDamagedTriangle(pc.worldPushAddr, pid, sec.primAddr, tp0, tp1, tp2, n, hit.tag);
    }

    // Camera inside a solid block: a camera ray that reached the back of a terrain face reports only
    // where, so trace.slang can carry on beyond it the way vanilla's back-face culling would. Block faces
    // are wound outward (the mesher's coplanar resolve depends on that too), and so are fluid faces:
    // RtFluidMesher drops vanilla's reversed copies. Skipping a fluid's back face also keeps a ray that
    // came out of stone into a lake from reading the lake's surface as an exit it never entered.
    // See PAYLOAD_SKIP_TERRAIN_BACK_FACES.
    if ((payload.flags & PAYLOAD_SKIP_TERRAIN_BACK_FACES) != 0u && dot(hit.dir, n) > 0.0
            && (pr.flags & TERRAIN_PRIM_TWO_SIDED) == 0u) {
        payload.hitT = hit.t;
        payload.flags |= PAYLOAD_TERRAIN_BACK_FACE;
        return true;
    }

    // Water prims are single-sided, wound outward from the fluid volume (RtFluidMesher), so the
    // UNFLIPPED geometric normal is a reliable "which side of the dielectric" signal: a ray travelling
    // against it is entering the volume, one travelling with it is exiting. Captured before the
    // toward-viewer flip below and carried in the payload so raygen derives the medium from hit
    // orientation instead of toggling parity per crossing (a single missing/extra face no longer
    // desyncs the rest of the path).
    bool entering = dot(hit.dir, n) < 0.0;

    // Water is a clear dielectric: biome tint + geometric normal, never the still/flow atlas sprite.
    // That 16×16 repeating square is the azulejo Animated Water replaces with a height field in raygen.
    if (materialHeader.model == MATERIAL_WATER) {
        if (dot(n, -hit.dir) < 0.0) n = -n;
        payload.albedo = half3(tint);
        payload.normal = half3(n);
        payload.hitT = hit.t;
        payload.motionPrev = half3(0.0h, 0.0h, 0.0h);
        payload.f0 = half3(0.02h, 0.02h, 0.02h);
        payloadSetPacked(payload, MATERIAL_WATER, materialHeader.params.x, 0.0, 0.0, 0.0,
                materialHeader.params.z, materialHeader.params.w, EMISSION_SOURCE_NONE);
        payloadSetDielectric(payload, MATERIAL_WATER, entering);
        // Only water whose column is open to the sky gets rain-impact rings (see the mesher's bit).
        if ((pr.flags & TERRAIN_PRIM_RAIN_EXPOSED) != 0u) {
            payload.flags |= PAYLOAD_WATER_RAIN_EXPOSED;
        }
        return true;
    }

    // Lever B: per-triangle corner UVs in primitive order. uvs[3*pid + k] is a contiguous,
    // directly-addressed load (no index buffer, no scattered vertex-UV gather), so it issues as soon as
    // pid is known and its latency overlaps the prim fetch instead of serialising behind an index load.
    // The index buffer still exists for the BLAS build; the shading path just no longer reads it.
    ConstPtr<float2> uvs = ConstPtr<float2>(sec.uvAddr);
    float2 uv0 = uvs[3u * pid + 0u];
    float2 uv1 = uvs[3u * pid + 1u];
    float2 uv2 = uvs[3u * pid + 2u];
    float3 bary = hit.corners();
    float2 uv = bary.x * uv0 + bary.y * uv1 + bary.z * uv2;
    float2 spriteCorner = uv0; // where the terrain is distant: see DH_SURFACE_LOOK
    float2 spriteExtent = uv1;
    if (distant) {
        // The quad may be many blocks wide. What follows gets the triangle of the one block the ray met.
        FaceFrame frame = distantFaceFrame(n, hit.origin + hit.dir * hit.t);
        uv = spriteCorner + frame.uv * spriteExtent;
        uv0 = spriteCorner;
        uv1 = spriteCorner + float2(spriteExtent.x, 0.0);
        uv2 = spriteCorner + float2(0.0, spriteExtent.y);
        tp0 = float3(0.0, 0.0, 0.0);
        tp1 = frame.u;
        tp2 = frame.v;
    }
    float blockScale = rayConeTexelScale(rayCone, hit.t, texSizePx(blockAlbedoAtlas), tp0, tp1, tp2, uv0, uv1, uv2);
    float blockLod = textureLod(blockScale);
    if (distant) {
        // Far away a texel of a smaller mip level is as large as the sprite, and no mix with the neighbours in the atlas.
        float2 border = min(0.5 * exp2(ceil(blockLod)) / max(spriteExtent * texSizePx(blockAlbedoAtlas), 1.0), 0.5);
        uv = clamp(uv, spriteCorner + border * spriteExtent, spriteCorner + (1.0 - border) * spriteExtent);
    }

    // Orient the GEOMETRIC normal toward the viewer FIRST (double-sided geometry), so the normal-map TBN
    // is built in the correct hemisphere. Doing this before the map — rather than flipping the perturbed
    // normal afterward — is what avoids the grazing-angle black spots: a post-flip could invert a tipped
    // mapped normal through the surface and light the back face.
    float3 vdir = -hit.dir; // toward the viewer
    if (dot(n, vdir) < 0.0) {
        n = -n;
    }

    // Parallax Occlusion Mapping: restrict relief to the opaque geometry bucket so leaves, plants,
    // grass overlays and translucent blocks cannot shade a different texel than the one that
    // established their any-hit coverage. The same goes for what was cut out of a picture with holes (RtRailShape),
    // which has nothing beside it. The height walk goes on past the border of the face.
    ParallaxHit terrainParallax = parallaxFlat(uv, n);
    // Relief is a view-dependent texel shift: it is visible where the camera or a mirror looks at the
    // surface, and nowhere in the cosine-weighted, denoised average a diffuse bounce feeds into. Marching
    // the height field there was a large share of the indirect pass for no visible difference.
    if (cameraOrMirrorRay && hit.geometry == BUCKET_SOLID && materialHeader.model == MATERIAL_OPAQUE
            && (pr.flags & TERRAIN_PRIM_CUTOUT) == 0u) {
        terrainParallax = parallaxTrace(pc, hit, materialHeader, uv, blockScale, n, tp0, tp1, tp2,
                uv0, uv1, uv2, vdir, true, pr.flags);
        uv = terrainParallax.uv;
    }

    // Stained glass / ice: a thin colored filter resolved in raygen
    // (material 3). albedo carries the transmission tint: what vanilla makes of a white wall behind the texel. It
    // blends the texel over the picture as the screen gets it, in sRGB. The same done with light left stained glass
    // almost without its colour.
    if (materialHeader.model == MATERIAL_DIELECTRIC) {
        float4 gtex = blockAlbedoAtlas.SampleLevel(uv, blockLod);
        float3 glassAlbedo = srgbToLinear(lerp(float3(1.0, 1.0, 1.0), gtex.rgb, gtex.a))
                * lerp(float3(1.0, 1.0, 1.0), tint, gtex.a);
        Surface glassSurface = evaluateMaterial(pc, materialHeader, uv, blockLod, glassAlbedo, n,
                tp0, tp1, tp2, uv0, uv1, uv2, vdir,
                materialHeader.params.x, materialHeader.params.y, 0.0, false, float3(0.0, 0.0, 0.0));
        n = glassSurface.normal;
        // Translucent blocks (glass, ice, …) are breakable too — apply the same overlay here, reusing
        // gtex (already sampled above) rather than re-fetching blockAlbedoAtlas.
        float3 filter = applyBreaking(pc, hit, glassAlbedo * glassSurface.ao, rayCone, n);
        // The tint stands for a block of glass (see volumeExtinction). A pane has the same in an eighth of the way.
        payload.albedo = half3((pr.flags & TERRAIN_PRIM_PANE) != 0u ? pow(filter, 8.0) : filter);
        payload.normal = half3(n);
        payload.hitT = hit.t;
        payload.motionPrev = half3(0.0h, 0.0h, 0.0h);
        payload.f0 = half3(glassSurface.f0);
        payloadSetPacked(payload, MATERIAL_DIELECTRIC, glassSurface.roughness,
                glassSurface.metalness, 0.0, 0.0, materialHeader.params.z,
                materialHeader.params.w, EMISSION_SOURCE_NONE);
        payloadSetDielectric(payload, MATERIAL_DIELECTRIC, entering);
        return true;
    }

    // ---- Portals. RtTerrainMesher routes the nether/end portal sprites into the SOLID bucket and
    // tags their prims (TERRAIN_PRIM_PORTAL_*), so they never take the glass-dielectric path above:
    // the Nether portal is a self-lit animated swirl, the End portal shows the overworld's real
    // starfield over a pure-black void, view-parallax like vanilla's end-portal shader.
    uint terrainFlags = pr.flags;
    if ((terrainFlags & TERRAIN_PRIM_PORTAL_NETHER) != 0u) {
        WorldPush worldPush = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
        float portalTime = worldPush.waterParams.w; // per-frame animation clock (seconds, wrapped)
        // Scroll inside the sprite's own rect (local 0..1, wrapped) so the drift can never bleed a
        // neighbouring atlas sprite in; the vanilla 32-frame atlas animation plays on top of it, so
        // the swirl is alive either way. LOD 0 keeps the swirl texels crisp at any distance.
        float2 localUv = (uv - materialHeader.albedoUv.xy) * materialHeader.albedoUv.zw;
        float2 scrolled = frac(localUv + float2(portalTime * NETHER_PORTAL_SCROLL_U,
                portalTime * NETHER_PORTAL_SCROLL_V));
        float2 swirlUv = materialHeader.albedoUv.xy + scrolled / materialHeader.albedoUv.zw;
        float4 swirlTexel = blockAlbedoAtlas.SampleLevel(swirlUv, 0.0);
        // Tint is the quad's authored colour (white for vanilla), never the glass lerp toward white.
        // The texture's own alpha darkens the gaps between the swirl arms instead of transmitting —
        // the portal is a surface, not a dielectric.
        float3 swirl = srgbToLinear(swirlTexel.rgb) * tint * (0.35 + 0.65 * swirlTexel.a);
        float swirlLum = luminance(swirl);
        payload.albedo = half3(swirl);
        payload.normal = half3(n);
        payload.hitT = hit.t;
        payload.motionPrev = half3(0.0h, 0.0h, 0.0h);
        payload.f0 = half3(0.04h, 0.04h, 0.04h);
        payloadSetPacked(payload, MATERIAL_OPAQUE, 0.6, 0.0,
                swirlLum * NETHER_PORTAL_EMISSION, 0.0, 1.0, 0.0, EMISSION_SOURCE_UNIFORM);
        payloadSetDielectric(payload, MATERIAL_OPAQUE, entering);
        if ((terrainFlags & TERRAIN_PRIM_IN_LIGHT_BUFFER) != 0u) {
            payload.flags |= PAYLOAD_EMITTER_IN_LIST;
        }
        return true;
    }
    if ((terrainFlags & TERRAIN_PRIM_PORTAL_END) != 0u) {
        WorldPush worldPush = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
        float portalTime = worldPush.waterParams.w;
        // The portal's starfield wheels with the world's celestial axis (same rotation world.rmiss
        // applies to the sky), so it stays locked to the real night sky's stars.
        float3 nightSky = endPortalNightSky(hit.dir, portalTime, worldPush.celestial);
        payload.albedo = half3(nightSky * END_PORTAL_BRIGHTNESS);
        payload.normal = half3(n);
        payload.hitT = hit.t;
        payload.motionPrev = half3(0.0h, 0.0h, 0.0h);
        // No specular response: the portal is a pure self-lit surface, so it can never reflect a
        // light source (a torch's glint used to show up on it).
        payload.f0 = half3(0.0h, 0.0h, 0.0h);
        payloadSetPacked(payload, MATERIAL_OPAQUE, 0.9, 0.0,
                luminance(nightSky) * END_PORTAL_EMISSION, 0.0, 1.0, 0.0, EMISSION_SOURCE_UNIFORM);
        payloadSetDielectric(payload, MATERIAL_OPAQUE, entering);
        // Fully unlit: raygen adds only the portal's own emission and ends the path, so no scene
        // light (torch, sun, GI) can illuminate or reflect off the starfield.
        payload.flags |= PAYLOAD_UNLIT;
        if ((terrainFlags & TERRAIN_PRIM_IN_LIGHT_BUFFER) != 0u) {
            payload.flags |= PAYLOAD_EMITTER_IN_LIST;
        }
        return true;
    }

    float4 blockTexel = blockAlbedoAtlas.SampleLevel(uv, blockLod);
    float3 blockRgb = srgbToLinear(blockTexel.rgb);
    if (distant && (terrainFlags & TERRAIN_PRIM_CUTOUT) != 0u) {
        blockRgb = lerp(materialHeader.average.rgb * DISTANT_LEAF_GAP, blockRgb, saturate(blockTexel.a));
    }
    payload.albedo = half3(blockRgb * tint);
    payload.hitT = hit.t;
    payload.motionPrev = half3(0.0h, 0.0h, 0.0h); // static terrain: camera-only motion vector

    // normal.w packs the 0..1 block-light level plus a +2 offset flag for non-SOLID (cutout /
    // translucent) render layers, set at extraction so the hit can opt SOLID terrain out of SSS below.
    float ew = pr.normal.w;
    bool nonSolid = ew >= 1.5;
    float emission = nonSolid ? ew - 2.0 : ew; // heuristic emission source (block light level)
    // Keep the wetness mask tied to the geometric face, not the LabPBR normal map: a flat top face
    // should get wet even when its texture has a strongly perturbed normal. The per-primitive distance
    // in aux0 measures how far this block is from the nearest column where rain reaches the same
    // height; a live radius turns that distance into a smooth sheltered-to-exposed transition. SOLID
    // terrain and alpha-tested foliage can be wet, while thin/translucent glass and ice stay out.
    WorldPush framePush = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    float wetFaceUp = smoothstep(0.45, 0.85, n.y);
    float wetness = 0.0;
    float rainAmount = saturate(framePush.weather.x);
    float2 groundRippleGrad = float2(0.0, 0.0);
    bool rainExposed = (terrainFlags & TERRAIN_PRIM_RAIN_EXPOSED) != 0u;
    bool rainBiome = (terrainFlags & TERRAIN_PRIM_RAIN_BIOME) != 0u;
    bool cutoutSurface = (terrainFlags & TERRAIN_PRIM_CUTOUT) != 0u;
    bool translucentSurface = (terrainFlags & TERRAIN_PRIM_TRANSLUCENT) != 0u;
    bool rainWettable = (!nonSolid || cutoutSurface) && !translucentSurface;
    float transitionDistance = clamp(framePush.surfaceWetness.w, 0.0, 12.0);
    float shelterDistance = max(asfloat(pr.aux0), 0.0);
    float rainReach = transitionDistance > 0.001
            ? 1.0 - smoothstep(0.0, transitionDistance, shelterDistance)
            : (rainExposed ? 1.0 : 0.0);
    // ...and then the biome gate, which must NOT fade. Shelter is a roof: the wet edge softens over
    // the transition radius because the cover above is only partial. A biome border is not partial
    // cover — the first snowy column is already fully snow, so masking it with a distance field would
    // paint rings several blocks into the snow next to a rainy valley, and would let the camera's own
    // biome decide what happens half a world away. The mesher bakes this bit per column, so every
    // visible chunk answers for itself, all at once.
    if (!rainBiome) {
        rainReach = 0.0;
    }
    if (rainWettable && wetFaceUp > 0.0 && rainReach > 0.0) {
        wetness = saturate(framePush.surfaceWetness.x) * wetFaceUp * rainReach;
        // Ground ripple amplitude inherits the same smooth shelter mask through `wetness` below. It
        // evaluates just inside the shelter boundary too, so there is no second hard ripple cutoff.
        if (!nonSolid && rainAmount > 0.01 && framePush.surfaceWetness.z > 0.001) {
            float3 surfacePos = hit.origin + hit.dir * hit.t;
            // Add the rebased terrain origin modulo the same period used by water waves so the impact
            // pattern remains pinned when the terrain origin is re-based as the player moves.
            float2 worldXZ = surfacePos.xz + framePush.waterAnchor.xy;
            groundRippleGrad = groundRainRippleGrad(worldXZ, framePush.waterParams.w, rainAmount,
                    rayConeHitWidth(rayCone, hit.t)) * clamp(framePush.surfaceWetness.z, 0.0, 2.0);
        }
    }
    Surface surface = evaluateMaterial(pc, materialHeader, uv, blockLod, float3(payload.albedo), n,
            tp0, tp1, tp2, uv0, uv1, uv2, vdir,
            materialHeader.params.x, materialHeader.params.y, emission, nonSolid, blockRgb);
    if (distant && !cameraOrMirrorRay) {
        surface.emission = min(surface.emission, DISTANT_BOUNCE_EMISSION);
    }
    // Rain creates a continuous water film. The much lower GGX alpha gives wet terrain sharp, clearly
    // visible sky/sun reflections; blending the mapped normal back toward the geometric face keeps dry
    // texture relief from making the wet highlight look chalky. This is a stylized single-layer
    // approximation (not a separate water volume), limited to upward-facing solid faces.
    if (wetness > 0.0) {
        float gloss = saturate(framePush.surfaceWetness.y);
        float roughnessScale = lerp(0.30, 0.035, gloss);
        float wetRoughness = clamp(surface.roughness * roughnessScale,
                lerp(0.045, 0.006, gloss), lerp(0.10, 0.012, gloss));
        // What one sees of a wet metal is the metal: it reflects far more than the water on it. With the
        // film's own few percent instead, and no colour of its own below them, wet gold was black.
        float film = wetness * (1.0 - surface.metalness);
        surface.roughness = lerp(surface.roughness, wetRoughness, film);
        surface.normal = normalize(lerp(surface.normal, n, wetness * lerp(0.25, 0.90, gloss))
                + float3(-groundRippleGrad.x, 0.0, -groundRippleGrad.y) * (wetness * 4.0));
        // The base material still contributes its colour, but a rain-darkened surface makes the gloss
        // easier to read. A slightly stronger dielectric response helps the thin-film sheen remain
        // visible across earthy Minecraft materials.
        surface.f0 = lerp(surface.f0, max(surface.f0, float3(0.055, 0.055, 0.055)), film);
        payload.albedo *= half(lerp(1.0, 0.76, wetness));
    }
    n = surface.normal;
    payload.albedo *= half(surface.ao);
    payload.albedo = half3(applyBreaking(pc, hit, float3(payload.albedo), rayCone, n));
    // Column side walls replace the mapped normal only after the decal, so the crack projection keeps
    // choosing its axis from the face the block is actually broken on.
    if (terrainParallax.wall) {
        n = terrainParallax.normal;
    }
    payload.normal = half3(n);
    payload.f0 = half3(surface.f0);
    payloadSetPacked(payload, MATERIAL_OPAQUE, surface.roughness, surface.metalness,
            surface.emission, surface.sss, materialHeader.params.z, materialHeader.params.w,
            materialEmissionSource(materialHeader, surface.emission));
    payloadSetDielectric(payload, MATERIAL_OPAQUE, entering);
    // RIS emitter-NEE membership: raygen gates this emitter's direct-hit emission term (RIS covers it).
    if ((pr.flags & TERRAIN_PRIM_IN_LIGHT_BUFFER) != 0u) {
        payload.flags |= PAYLOAD_EMITTER_IN_LIST;
    }
    // Lit by the torch's head right beside it, the glow around it threw bright red specks on the walls.
    if ((pr.flags & TERRAIN_PRIM_ONE_SIDED) != 0u) {
        payload.flags |= PAYLOAD_UNLIT;
    }
    return true;
}
