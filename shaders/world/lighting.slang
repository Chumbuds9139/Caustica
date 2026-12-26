// Direct lighting: the emitter light grid, RIS reservoirs, and reservoir shading.
// INDIRECT PASS ONLY — the primary pass shades nothing. Depends on trace and math.

// contribution weight, M the effective sample count. wSum/phat are streaming scratch (not persisted).

import world_common;
import world_core;
import math;
import trace;
import lampsight;

// A lamp picked for a surface, with only what cannot be read again. While several are looked at, everything held is a register
// more in each of the shader's threads, and the more registers, the fewer threads run at a time (see KnownLamps).
public struct LampPick {
    public float3 pos;  // light sample point (rebased world space)
    public uint lamp;   // its place in the light list, LAMP_NONE if none was picked
    public float phat;  // the light it would bring if nothing were in the way
    public float sight; // how likely it is seen from here (lampSight): it is picked by phat * sight
    public float W;     // as in Reservoir
};

public struct Reservoir {
    public float3 pos;  // light sample point (rebased world space)
    public float3 lnrm; // emitter outward normal
    public float3 le;   // emitter radiance after the current runtime scale
    public float area;  // emitter rectangle area (the area-light pdf factor)
    public float M;
    public float W;
    public float phat;
    public uint lamp;   // its place in the light list, LAMP_NONE for one from an earlier frame
    public uint packedLe; // unscaled R11G11B10 source radiance; survives a live intensity change
    public uint age;
    public uint restir; // 1 only after the hard ReSTIR safety clamps have been applied
};

public static const uint RESTIR_SPATIAL_SAMPLES = 4u;
// Hard stability bounds. M=16 is split into four fresh candidates that count double, four temporal effective samples,
// and four from the spatial neighbours — those last two pools are player-tunable (see the
// restirTuning accessors below), capped at 16 temporal / 8 spatial, so the defaults follow this
// split and history still never grows past RESTIR_MAX_M.
public static const uint RESTIR_FRESH_CANDIDATES = 4u;
public static const float RESTIR_MAX_M = 16.0;
// A fresh candidate counts for two old ones. Old ones are what the neighbours and the last frames have shown already: they
// take away grain, which a denoiser does better, and make the light of whole patches drift, which it cannot tell from light.
public static const float RESTIR_FRESH_M = 2.0;
public static const float RESTIR_TEMPORAL_M_CAP = 4.0;
public static const float RESTIR_SPATIAL_M_CAP = 2.0;
// W is one over the chance of having picked this light, so it grows with the number of lights around: a lava
// lake or a lit cave reaches hundreds. This only keeps the number finite. What stops fireflies is the
// brightness limit below, applied to the light a sample brings and not to how rarely it is picked.
public static const float RESTIR_MAX_W = 1.0e6;
public static const float RESTIR_MIN_PHAT = 1.0e-6; // far below what the exposure can lift out of black
// GGX alpha from which RIS carries a surface's specular reflection of block emitters. Exactly one of two
// estimators may do it: RIS here, or the BSDF-sampled ray that hits the emitter and gathers its emission.
// Adding both doubled every lamp highlight on rough metal. A wide lobe rarely sends its one ray to a small
// lamp, so RIS is less noisy there; a tight one makes RIS samples spike while the ray finds the lamp. Offline
// renders put the crossover near 0.05 for one lamp and near 0.1 for a wall of them; METAL (0.09) takes RIS.
public static const float EMITTER_NEE_MIN_ALPHA = 0.08;
// Brightest reflected light one sample may bring, at an emitter scale of 1.
public static const float RESTIR_MAX_SAMPLE_LUMINANCE = 16.0;
// How far lamps seem to stand off a surface in scattered light, in blocks: see lampStandingOff. In a room with
// four torches and in a tunnel one block wide, this took nine in ten of the pixels that stood out more than thirty
// times from their surroundings, at two to four percent less light.
public static const float LAMP_SPREAD_PER_BLOCK = 0.3;
public static const float LAMP_SPREAD_MIN = 0.5;
public static const float LAMP_SPREAD_MAX = 1.0;
public static const float RESTIR_JACOBIAN_MIN = 0.2;
public static const float RESTIR_JACOBIAN_MAX = 5.0;
// Default reservoir history age; the LIVE limit is the player's restir-max-age slider below, and
// 240 is the real ceiling for both (the packed age field is 8-bit).
public static const uint RESTIR_MAX_AGE = 30u;
// Live anti-flicker tuning from the Lighting settings sub-screen (lights.restir-temporal-history /
// -spatial-neighbours / -max-age), pushed per frame in WorldPush.restirTuning and re-clamped here to
// the same ranges the config enforces, so a bad push can't inflate the reservoir budget beyond
// RESTIR_MAX_M, sample more neighbours than the spatial budget allows, or overflow the packed
// 8-bit age field.
public float restirTemporalMCap() { return clamp(float(worldPush.restirTuning.x), 1.0, RESTIR_MAX_M); }
public uint restirSpatialSampleCount() { return min(worldPush.restirTuning.y, 2u * RESTIR_SPATIAL_SAMPLES); }
public uint restirMaxAge() { return clamp(worldPush.restirTuning.z, 1u, 240u); }

public Reservoir resEmpty() {
    Reservoir r;
    r.pos = float3(0.0, 0.0, 0.0);
    r.lnrm = float3(0.0, 0.0, 0.0);
    r.le = float3(0.0, 0.0, 0.0);
    r.area = 0.0;
    r.M = 0.0;
    r.W = 0.0;
    r.phat = 0.0;
    r.lamp = LAMP_NONE;
    r.packedLe = 0u;
    r.age = 0u;
    r.restir = 0u;
    return r;
}

// Unshadowed contribution of a fixed light sample point at surface (hitPos,n,v); out p-hat = its
// luminance (the resampling target). Evaluated from the UNBIASED hitPos — SURF_BIAS is applied only to
// the shadow-ray origin in traceLamp, on whichever side the survivor sample lands. Three receiver
// modes share one target function because they are mutually exclusive per candidate:
//   - front hemisphere (ndl>0): the same Lambert(+GGX) BRDF split the sun NEE uses;
//   - twoSided (particles): billboards have no back face, ndl=abs(ndl) folds both sides into the front;
//   - back hemisphere with sss>0 (LabPBR leaves/grass): HG transmission phase — cosT = dot(wi,rd) peaks
//     when the ray points from the light through the slab toward the camera (same as the sun SSS term).
// Split variant of the estimator above: bit-identical math and phat, but the diffuse (Lambert, SSS
// transmission) and specular (GGX) BRDF terms come out separately. NRD's REBLUR_DIFFUSE_SPECULAR
// needs per-lobe radiance; the ordinary path keeps using evalSampleContrib, which forwards here.
public float3 evalSampleContribSplit(float3 sp, float3 lnrm, float3 le, float area, float3 hitPos, float3 n,
                         float3 v, float3 rd, float3 diffAlb, float3 F0, float rough,
                         bool twoSided, float sss, out float phat, out float3 outDiff, out float3 outSpec) {
    phat = 0.0;
    outDiff = float3(0.0, 0.0, 0.0);
    outSpec = float3(0.0, 0.0, 0.0);
    float3 toL = sp - hitPos;
    float dist2 = dot(toL, toL);
    if (dist2 < 1.0e-6) {
        return float3(0.0, 0.0, 0.0);
    }
    float dist = sqrt(dist2);
    float3 wi = toL / dist;
    float cosL = max(0.0, dot(lnrm, -wi));
    if (cosL <= 0.0) {
        return float3(0.0, 0.0, 0.0); // receiver behind the emitter face
    }
    float ndl = dot(n, wi);
    if (twoSided) {
        ndl = abs(ndl);
    }
    float3 contrib = float3(0.0, 0.0, 0.0);
    if (ndl > 0.0) {
        float G = ndl * cosL / dist2; // area-light geometry term (x area)
        float3 brdfDiff = diffAlb * INV_PI;
        float3 brdfSpec = float3(0.0, 0.0, 0.0);
        // twoSided callers are particle billboards, which pass rough=1/F0=0 and want diffuse-only
        // shading: fresnelSchlick still returns up to full white at grazing angles even with F0=0 (that
        // IS the Fresnel effect), so skipping the term here — not just zeroing F0 — is what keeps
        // billboards from picking up a rim highlight they were never meant to have.
        // A lobe tighter than EMITTER_NEE_MIN_ALPHA leaves its emitter reflections to the traced
        // specular ray, which adds the emitter's own emission when it lands on one (world.rgen).
        if (!twoSided && rough >= EMITTER_NEE_MIN_ALPHA) {
            float3 h = normalize(wi + v);
            float ndh = max(0.0, dot(n, h));
            float ndv = max(1.0e-4, dot(n, v));
            float vdh = max(0.0, dot(v, h));
            float D = ggxD(ndh, rough);
            float Gs = ggxG1(ndv, rough) * ggxG1(ndl, rough);
            float3 Fs = fresnelSchlick(vdh, F0);
            brdfSpec = (D * Gs) * Fs / (4.0 * ndv * ndl);
        }
        outDiff = brdfDiff * le * (G * area);
        outSpec = brdfSpec * le * (G * area);
        contrib = outDiff + outSpec;
    } else if (sss > 0.0) {
        float backNdl = -ndl;
        float G = backNdl * cosL / dist2;
        float cosT = dot(wi, rd);
        outDiff = diffAlb * sss * SSS_STRENGTH * hg(cosT, SSS_G) * le * (G * area);
        contrib = outDiff;
    }
    float rawPhat = luminance(contrib);
    if (rawPhat <= 0.0) {
        outDiff = float3(0.0, 0.0, 0.0);
        outSpec = float3(0.0, 0.0, 0.0);
        return float3(0.0, 0.0, 0.0);
    }
    // The importance is the light itself. A floor used to stand here; it made every light of a dim place
    // equally important, so the picks there were near random and the grain a third stronger.
    phat = max(rawPhat, RESTIR_MIN_PHAT);
    return contrib;
}

public float3 evalSampleContrib(float3 sp, float3 lnrm, float3 le, float area, float3 hitPos, float3 n,
                         float3 v, float3 rd, float3 diffAlb, float3 F0, float rough,
                         bool twoSided, float sss, out float phat) {
    float3 unusedDiff;
    float3 unusedSpec;
    return evalSampleContribSplit(sp, lnrm, le, area, hitPos, n, v, rd, diffAlb, F0, rough,
            twoSided, sss, phat, unusedDiff, unusedSpec);
}


// Select one light from the emitted-power distribution in O(1).
public void selectGlobalLight(inout uint proposalSeed, out uint lightIndex) {
    float aliasSample = rndf(proposalSeed) * float(worldPush.lightCount);
    // lastLight also bounds the result: every index this returns is dereferenced as a device address, so
    // an index outside the light table is not a wrong pixel but a GPU page fault (a lost device).
    uint lastLight = max(worldPush.lightCount, 1u) - 1u;
    uint column = min(uint(aliasSample), lastLight);
    if (pc.lightAliasAddr != 0) {
        LightAlias a = ConstPtr<LightAlias>(pc.lightAliasAddr)[column];
        bool self = aliasSample - float(column) < a.accept;
        lightIndex = min(self ? column : a.aliasIndex, lastLight);
    } else {
        lightIndex = column;
    }
}

// The place of a point's section in the grid's array, or -1 outside the grid or without one.
int lightGridIndex(float3 p, out uint cellCoord) {
    cellCoord = 0u;
    if (pc.lightGridCellAddr == 0 || pc.lightGridSpanAddr == 0) return -1;
    int3 coord = int3(floor((p - worldPush.lightGridOrigin.xyz) / worldPush.lightGridOrigin.w));
    if (coord.x < 0 || coord.y < 0 || coord.z < 0
            || coord.x >= worldPush.lightGridDims.x
            || coord.y >= worldPush.lightGridDims.y
            || coord.z >= worldPush.lightGridDims.z) return -1;
    cellCoord = uint(coord.x) | uint(coord.y) << 10u | uint(coord.z) << 20u; // as in Light.section
    return (coord.z * worldPush.lightGridDims.y + coord.y) * worldPush.lightGridDims.x + coord.x;
}

public bool findLightGridCell(float3 p, out LightGridCell cell, out uint cellCoord) {
    cell.spanOffset = 0u;
    cell.spanCount = 0u;
    cell.invWeightSum = 0.0;
    int index = lightGridIndex(p, cellCoord);
    if (index < 0) return false;
    cell = ConstPtr<LightGridCell>(pc.lightGridCellAddr)[index];
    cell.spanCount &= ~LIGHT_GRID_CELL_CHANGED;
    return cell.spanCount > 0u;
}

// Whether every lamp within two sections of a place is as it was in the light list before this one. False
// where the grid cannot tell, which is outside it.
bool lampsUnchangedNear(float3 p) {
    uint unused;
    int index = lightGridIndex(p, unused);
    return index >= 0 && (ConstPtr<LightGridCell>(pc.lightGridCellAddr)[index].spanCount
            & LIGHT_GRID_CELL_CHANGED) == 0u;
}

public void selectSectionLight(uint firstLight, uint lightCount, inout uint proposalSeed,
                        out uint lightIndex) {
    float aliasSample = rndf(proposalSeed) * float(lightCount);
    uint lastLight = max(worldPush.lightCount, 1u) - 1u;
    uint column = min(uint(aliasSample), max(lightCount, 1u) - 1u);
    // The local alias table has exactly one entry per light, so the global bound holds for it too.
    LightAlias alias = ConstPtr<LightAlias>(pc.lightLocalAliasAddr)[min(firstLight + column, lastLight)];
    bool self = aliasSample - float(column) < alias.accept;
    uint localIndex = self ? column : alias.aliasIndex;
    lightIndex = min(firstLight + localIndex, lastLight);
}

public float unpackUnsignedFloat(uint bits, uint mantissaBits) {
    uint mantissaMask = (1u << mantissaBits) - 1u;
    uint mantissa = bits & mantissaMask;
    uint exponent = (bits >> mantissaBits) & 31u;
    if (exponent == 0u) {
        return float(mantissa) * exp2(float(1 - 15 - int(mantissaBits)));
    }
    return (1.0 + float(mantissa) / float(1u << mantissaBits))
            * exp2(float(int(exponent) - 15));
}

public float3 lightRadiancePacked(uint packed) {
    return float3(unpackUnsignedFloat(packed & 0x7ffu, 6u),
            unpackUnsignedFloat((packed >> 11u) & 0x7ffu, 6u),
            unpackUnsignedFloat((packed >> 22u) & 0x3ffu, 5u));
}

public float3 lightRadiance(Light light) {
    return lightRadiancePacked(light.le);
}

public int3 unpackSectionCoord(uint packed) {
    return int3(int(packed & 0x3ffu), int((packed >> 10u) & 0x3ffu),
            int((packed >> 20u) & 0x3ffu));
}

public int3 lightSectionCoord(Light light) {
    return unpackSectionCoord(light.section);
}

// The half axes share three lanes two-at-a-time; see the Light record in world_common.
public float3 lightHalfU(Light light) {
    return float3(unpackHalf2(light.halfUxy), unpackHalf2(light.halfUzVx).x);
}

public float3 lightHalfV(Light light) {
    return float3(unpackHalf2(light.halfUzVx).y, unpackHalf2(light.halfVyz));
}

// U x V drives both the emitter normal and the rectangle area, so it is computed once and shared.
public float3 lightCrossUV(Light light) {
    return cross(lightHalfU(light), lightHalfV(light));
}

// The rect spans 2U x 2V, so its area is 4|U x V| — exactly the rectArea the collector used to store.
public float lightArea(Light light) {
    return 4.0 * length(lightCrossUV(light));
}

public float3 lightGeometricNormal(Light light) {
    float3 normal = normalize(lightCrossUV(light));
    return (light.section & 0x40000000u) != 0u ? -normal : normal;
}

public float proposalPdf(Light light, float3 le, LightGridCell cell, uint cellCoord,
                  float localProbability) {
    float power = max(0.0, lightArea(light) * luminance(le));
    float globalPdf = pc.lightAliasAddr != 0
            ? power * worldPush.lightRebase.w : 1.0 / float(worldPush.lightCount);
    float localPdf = 0.0;
    if (localProbability > 0.0 && power > 0.0) {
        int3 delta = lightSectionCoord(light) - unpackSectionCoord(cellCoord);
        if (all(abs(delta) <= int3(2, 2, 2))) {
            float3 deltaF = float3(delta);
            localPdf = power * cell.invWeightSum / max(1.0, dot(deltaF, deltaF));
        }
    }
    return localProbability * localPdf + (1.0 - localProbability) * globalPdf;
}

public void selectLightGridSpanLight(LightGridCell cell, inout uint proposalSeed,
                              out uint lightIndex) {
    ConstPtr<LightGridSpan> spans = ConstPtr<LightGridSpan>(pc.lightGridSpanAddr);
    float aliasSample = rndf(proposalSeed) * float(cell.spanCount);
    uint column = min(uint(aliasSample), cell.spanCount - 1u);
    LightGridSpan span = spans[cell.spanOffset + column];
    bool self = aliasSample - float(column) < span.accept;
    uint firstLight = self ? span.firstLight : span.aliasFirstLight;
    uint lightCount = self ? (span.packedLightCounts & 0xffffu)
            : (span.packedLightCounts >> 16u);
    selectSectionLight(firstLight, lightCount, proposalSeed, lightIndex);
}

// Sample the exact mixture q = alpha*qCell + (1-alpha)*qGlobal. qCell first selects a nearby section
// by emitted power and section distance, then its section-local power alias. Every light in
// the neighborhood is represented without a fixed cap; qGlobal gives distant lights full support.
// Alias spans make weighted local selection O(1). The mixture PDF is reconstructed after the single
// Light48 load: section power cancels with the section-local light PDF.
public void selectLightGridLight(LightGridCell cell, bool useLocal, inout uint proposalSeed,
                          out uint lightIndex) {
    if (useLocal) {
        selectLightGridSpanLight(cell, proposalSeed, lightIndex);
    } else {
        selectGlobalLight(proposalSeed, lightIndex);
    }
}

// ---- RIS cost profile. Temporary probes pinned the candidate walk out of the shader to bound what
// memory-side RIS work could ever be worth. Against an
// 18.0ms frame at M=8, removing every dependent load (span -> alias -> record) and all lane divergence
// saved 5.9ms — a third of the frame. Split by vertex that was ~4.3ms at secondary vertices against
// ~1.1ms at the primary hit, and forcing coherent selection recovered at most 1.3ms of it. So the cost
// was chasing depth, not divergence, and it lived at secondary vertices. A presampled candidate pool
// would attack the same 5.9ms structurally, but see the note on
// proposalSeed in tracePath for why it should share the pool rather than the seed.

// Where a surface that only a scattered ray has reached takes a lamp to be: a little further off than it is.
//
// A torch on a wall throws a good part of its light on the small spot right behind it. The camera sees that spot as it
// is. Of the rays that scatter from the rest of the room one in some hundred finds it, and brings back dozens of times
// the light of its neighbours: DLSS drew each as a white dot that hung on the wall while one walked past.
//
// Moving the lamp away from the surface, along its normal, spreads the same light over a wider spot: a lamp at height
// h lights a plane with a total that does not depend on h. So the room stays as bright as it was. `spread` is the
// height a lamp that touches the surface seems to have, 0 leaves everything where it is; the shadow ray goes to the
// real lamp either way.
public float3 lampStandingOff(float3 lamp, float3 hitPos, float3 n, float spread) {
    if (spread <= 0.0) {
        return lamp;
    }
    float height = dot(n, lamp - hitPos);
    float further = sqrt(height * height + spread * spread);
    return lamp + n * ((height >= 0.0 ? further : -further) - height);
}

// That height for a surface a scattered ray of this length has reached: from afar a wider spot looks the same.
public float lampSpread(float rayLength) {
    return clamp(LAMP_SPREAD_PER_BLOCK * rayLength, LAMP_SPREAD_MIN, LAMP_SPREAD_MAX);
}

// Lamps nearer than this many times their half diagonal are aimed at by nearLampSpot.
static const float NEAR_LAMP_REACH = 1.5;
// Seen at a smaller solid angle than this, a lamp is edge-on, and the difference of angles below is mostly rounding.
static const float NEAR_LAMP_MIN_ANGLE = 0.02;

// A point on a lamp so close by that it fills a good part of the view, chosen evenly over what the surface sees of it
// and not over the lamp: right beside lava or on the floor next to a glowstone, the few points close to the surface
// give hundreds of times the light of the others, and were bright specks along the edge whenever one was picked.
// `spot` comes in as a random place on the lamp, -1 to 1 along its half axes, and leaves as the one to aim at. `density`
// is how many times likelier it was than with an even choice over the lamp. False for a lamp that is not near or not a
// rectangle, whose spot stays as it is. After Urena, Fajardo and King, "An Area-Preserving Parametrization for Spherical
// Rectangles" (2013).
bool nearLampSpot(float3 toCentre, float3 halfU, float3 halfV, inout float2 spot, out float density) {
    density = 1.0;
    float uu = dot(halfU, halfU);
    float vv = dot(halfV, halfV);
    float skew = dot(halfU, halfV);
    if (dot(toCentre, toCentre) > NEAR_LAMP_REACH * NEAR_LAMP_REACH * (uu + vv) || skew * skew > 1.0e-4 * uu * vv) {
        return false;
    }
    float lengthU = sqrt(uu);
    float lengthV = sqrt(vv);
    float3 x = halfU / lengthU;
    float3 y = halfV / lengthV;
    float height = -abs(dot(toCentre, cross(x, y)));
    // The edges as seen from the surface, and the cosines of the angles their planes make with the lamp's.
    float x0 = dot(toCentre, x) - lengthU;
    float x1 = x0 + 2.0 * lengthU;
    float y0 = dot(toCentre, y) - lengthV;
    float y1 = y0 + 2.0 * lengthV;
    float height2 = max(height * height, 1.0e-12);
    float left = x0 * rsqrt(height2 + x0 * x0);
    float right = x1 * rsqrt(height2 + x1 * x1);
    float near = y0 * rsqrt(height2 + y0 * y0);
    float far = y1 * rsqrt(height2 + y1 * y1);
    float before = 2.0 * PI - acos(clamp(far * left, -1.0, 1.0)) - acos(clamp(-left * near, -1.0, 1.0));
    float solidAngle = acos(clamp(near * right, -1.0, 1.0)) + acos(clamp(-right * far, -1.0, 1.0)) - before;
    if (!(solidAngle > NEAR_LAMP_MIN_ANGLE)) {
        return false;
    }
    // First the column of the lamp, then the point in it.
    float angle = (0.5 * spot.x + 0.5) * solidAngle + before;
    float f = (-cos(angle) * near - far) / sin(angle);
    float cosine = clamp((f > 0.0 ? 1.0 : -1.0) * rsqrt(f * f + near * near), -0.9999999, 0.9999999);
    float px = clamp(-cosine * height * rsqrt(1.0 - cosine * cosine), x0, x1);
    float column2 = px * px + height2;
    float slope = lerp(y0 * rsqrt(column2 + y0 * y0), y1 * rsqrt(column2 + y1 * y1), 0.5 * spot.y + 0.5);
    float py = clamp(slope * sqrt(column2) * rsqrt(max(1.0 - slope * slope, 1.0e-9)), y0, y1);
    float distance2 = column2 + py * py;
    float likelier = 4.0 * lengthU * lengthV * -height / (solidAngle * distance2 * sqrt(distance2));
    if (!(likelier > 0.0)) {
        return false;
    }
    density = likelier;
    spot = float2((px - x0) / lengthU, (py - y0) / lengthV) - 1.0;
    return true;
}

// Initial RIS over M power-weighted candidates -> one resampled sample, no shadow ray yet. The chosen
// sample's W = wSum / (M * p-hat); M counts every candidate, including zero-weight ones. For `spread` see
// lampStandingOff.
public LampPick risInitial(float3 hitPos, float3 n, float3 v, float3 rd, float3 diffAlb, float3 F0,
                     float rough, bool twoSided, float sss, float spread, uint requestedCandidateCount,
                     inout uint seed, inout uint proposalSeed) {
    LampPick r;
    r.pos = float3(0.0, 0.0, 0.0);
    r.lamp = LAMP_NONE;
    r.phat = 0.0;
    r.sight = 1.0;
    float wSum = 0.0;
    uint surface = lampSightFrom(hitPos, n);
    LightGridCell gridCell;
    uint gridCellCoord;
    float3 gridLookup = hitPos;
    if (pc.lightGridCellAddr != 0) {
        // Stochastically blend across hard section boundaries. Every cell proposal retains full global
        // support, so conditioning on this independently jittered lookup remains unbiased.
        gridLookup += (float3(rndf(proposalSeed), rndf(proposalSeed), rndf(proposalSeed)) - 0.5)
                * worldPush.lightGridOrigin.w;
    }
    bool hasGridCell = findLightGridCell(gridLookup, gridCell, gridCellCoord);
    uint candidateCount = min(max(requestedCandidateCount, 1u), worldPush.risCandidates);
    // Deterministically stratify the proposal mixture. At the default M=4 this schedules exactly two known, one local
    // and one global candidate (three local and one global where no lamp is known), with every lane taking the
    // same branch for a given candidate. Counts that are not divisible by four use the nearest practical split with at
    // least one global candidate; M=1 is global-only so the estimator retains full support.
    // Half of the candidates are lamps whose light has got here before. The odds of each count all the ways it could
    // have come up.
    KnownLamps known = knownLamps(surface);
    uint knownCandidateCount = known.count > 0u ? candidateCount / 2u : 0u;
    float knownProbability = float(knownCandidateCount) / float(candidateCount);
    uint otherCandidateCount = candidateCount - knownCandidateCount;
    uint globalCandidateCount = hasGridCell
            ? max(1u, (otherCandidateCount + 2u) / 4u) : otherCandidateCount;
    uint localCandidateCount = otherCandidateCount - globalCandidateCount;
    float localProbability = float(localCandidateCount) / float(otherCandidateCount);
    for (uint c = 0u; c < candidateCount; c++) {
        uint li;
        float knownChance;
        if (c < otherCandidateCount) {
            uint globalsBefore = (c * globalCandidateCount) / otherCandidateCount;
            uint globalsAfter = ((c + 1u) * globalCandidateCount) / otherCandidateCount;
            bool useLocal = hasGridCell && globalsAfter == globalsBefore;
            selectLightGridLight(gridCell, useLocal, proposalSeed, li);
            knownChance = knownCandidateCount > 0u ? known.chance(li) : 0.0;
        } else {
            li = known.pick(rndf(proposalSeed), knownChance);
        }
        Light lg = ConstPtr<Light>(pc.lightBufAddr)[li];
        // Soft shadows: uniform point on the emitter rectangle (pdf 1/area), or on what is seen of one close by. A
        // lamp that stands off is not that close any more.
        float2 onLamp = 2.0 * float2(rndf(seed), rndf(seed)) - 1.0;
        float3 centre = lg.pos + worldPush.lightRebase.xyz;
        float density = 1.0;
        if (spread <= 0.0) {
            nearLampSpot(centre - hitPos, lightHalfU(lg), lightHalfV(lg), onLamp, density);
        }
        float3 sp = centre + onLamp.x * lightHalfU(lg) + onLamp.y * lightHalfV(lg);
        // Settled before the light is worked out, so that less has to be kept meanwhile.
        float3 rawLe = lightRadiance(lg);
        float sourcePdf = lerp(proposalPdf(lg, rawLe, gridCell, gridCellCoord, localProbability), knownChance,
                knownProbability);
        float3 lightNormal = lightGeometricNormal(lg);
        float phat;
        evalSampleContrib(lampStandingOff(sp, hitPos, n, spread), lightNormal,
                rawLe * (max(worldPush.lightScales.x, 0.0) * lightArea(lg)), 1.0, hitPos, n, v, rd,
                diffAlb, F0, rough, twoSided, sss, phat);
        if (phat <= 0.0) {
            continue;
        }
        // A known lamp was seen from here, so the table need not be asked. Each candidate may be weighed its own way, as
        // long as its light is divided by the same.
        float sight = c < otherCandidateCount ? lampSight(lampSightPair(surface, sp, lightNormal)) : 1.0;
        float w = phat * sight / max(sourcePdf * density, 1.0e-20);
        wSum += w;
        if (rndf(seed) * wSum < w) { // weighted reservoir update
            r.pos = sp;
            r.phat = phat;
            r.sight = sight;
            r.lamp = li;
        }
    }
    r.W = r.phat > 0.0 ? (wSum / (float(candidateCount) * r.phat * r.sight)) : 0.0;
    return r;
}

// All there is to a lamp that was picked.
public Reservoir lampReservoir(LampPick pick) {
    Reservoir r = resEmpty();
    if (pick.lamp != LAMP_NONE) {
        Light light = ConstPtr<Light>(pc.lightBufAddr)[pick.lamp];
        r.pos = pick.pos;
        r.lnrm = lightGeometricNormal(light);
        r.le = lightRadiance(light) * max(worldPush.lightScales.x, 0.0);
        r.area = lightArea(light);
        r.packedLe = light.le;
        r.lamp = pick.lamp;
        r.phat = pick.phat;
        r.W = pick.W;
    }
    return r;
}

// ---- ReSTIR DI/GI history ---------------------------------------------------------------
//
// The first emitter-lighting vertex of the primary continuation is stable enough to reproject. It is
// direct illumination at an ordinary camera hit and transported indirect illumination when the primary
// pass handed us a reflection/refraction continuation. Deeper random-walk vertices keep independent RIS:
// their screen-space identity is not stable, and pretending otherwise causes much worse ghosting than the
// variance it removes. Four validated neighbours from the PREVIOUS buffer provide spatial reuse without
// a same-dispatch read/write race; the reprojected centre provides temporal reuse.

public float2 restirOctEncode(float3 direction) {
    float3 n = direction / max(abs(direction.x) + abs(direction.y) + abs(direction.z), 1.0e-20);
    float2 signNotZero = float2(n.x >= 0.0 ? 1.0 : -1.0, n.y >= 0.0 ? 1.0 : -1.0);
    float2 oct = n.z >= 0.0 ? n.xy : (1.0 - abs(n.yx)) * signNotZero;
    return oct * 0.5 + 0.5;
}

public float3 restirOctDecode(float2 encoded) {
    float2 oct = encoded * 2.0 - 1.0;
    float3 n = float3(oct, 1.0 - abs(oct.x) - abs(oct.y));
    if (n.z < 0.0) {
        float2 signNotZero = float2(n.x >= 0.0 ? 1.0 : -1.0, n.y >= 0.0 ? 1.0 : -1.0);
        n.xy = (1.0 - abs(n.yx)) * signNotZero;
    }
    return normalize(n);
}

public uint restirPackNormal(float3 n) {
    uint2 q = uint2(round(clamp(restirOctEncode(normalize(n)), 0.0, 1.0) * 65535.0));
    return q.x | (q.y << 16u);
}

public float3 restirUnpackNormal(uint p) {
    return restirOctDecode(float2(p & 0xffffu, p >> 16u) / 65535.0);
}

// One record per dispatched pixel. Every write goes through a raw device pointer, so the index is
// checked against the dispatch size here instead of trusting state carried through the path loop.
bool restirRecordInRange(uint pixelIndex) {
    uint2 dimensions = DispatchRaysDimensions().xy;
    return pixelIndex < dimensions.x * dimensions.y;
}

public void restirInvalidate(uint pixelIndex) {
    if (pc.restirCurrentAddr == 0) return;
    if (!restirRecordInRange(pixelIndex)) return;
    PackedRestirReservoir record = {};
    record.meta = 0u;
    DevicePtr<PackedRestirReservoir>(pc.restirCurrentAddr)[pixelIndex] = record;
}

// The limit follows the block-light slider: a fixed one took away what the slider added.
public float restirMaxSampleLuminance() {
    return RESTIR_MAX_SAMPLE_LUMINANCE * max(worldPush.lightScales.x, 1.0);
}

// Whether a reservoir from an earlier light list can still be used. A new list comes with every lamp that
// is placed or switched and, on the move, with nearly every chunk that loads: lava alone puts lamps in most
// of them. All that matters here is whether something changed near the surface, which then has to start
// over to show it at once, or near the lamp the reservoir picked, which may be gone. Everything else
// goes on as before; starting the whole picture over for each new list made lamp light grainy while walking.
bool restirLampsStillThere(uint generation, float3 surface, float3 lampPoint) {
    if (generation == (pc.lightGeneration & 0x7fu)) return true;
    return (pc.lightGeneration & LIGHT_HISTORY_CARRIES) != 0u
            && generation == ((pc.lightGeneration >> 8u) & 0x7fu)
            && lampsUnchangedNear(surface) && lampsUnchangedNear(lampPoint);
}

// Whether the reservoir a pixel stored a frame ago belongs to the surface at hand, and its lamp is still there.
bool restirFits(PackedRestirReservoir record, float3 expectedPreviousSurface, float3 currentNormal, bool twoSided,
                float maxPositionDelta, float minNormalDot) {
    uint age = (record.meta >> 16u) & 0xffu;
    bool storedTwoSided = (record.meta & 0x80000000u) != 0u;
    if ((record.meta & 0xffffu) == 0u || age > restirMaxAge() || storedTwoSided != twoSided
            || !(record.W > 0.0) || !(record.area > 0.0)) {
        return false; // the !(x>0) form rejects NaN as well as zero/negative values
    }
    // Also rejects non-finite reconstructed geometry.
    return length(restirPlace(record.surfaceCameraRelative) - expectedPreviousSurface) <= maxPositionDelta
            && dot(restirUnpackNormal(record.surfaceNormal), currentNormal) >= minNormalDot
            && restirLampsStillThere((record.meta >> 24u) & 0x7fu, expectedPreviousSurface,
                    restirPlace(record.sampleCameraRelative));
}

// Records are relative to the camera that produced them. camDelta is current-minus-previous, so
// this reconstructs old positions in the current terrain-rebased coordinate system.
float3 restirPlace(float3 cameraRelative) {
    return cameraRelative + worldPush.camOffset - worldPush.camDelta;
}

// Area-measure connection geometry. The ratio G(current)/G(source) is the transfer Jacobian for the
// same emitter point seen from two receivers. We do not multiply by it (the target is re-evaluated in
// the same light-area sample domain); it is a strict disocclusion/grazing-angle validity test.
public bool restirConnectionGeometry(float3 samplePos, float3 sampleNormal,
                              float3 receiverPos, float3 receiverNormal, out float geometry) {
    geometry = 0.0;
    float3 toLight = samplePos - receiverPos;
    float dist2 = dot(toLight, toLight);
    if (!(dist2 >= 1.0e-6 && dist2 <= 1.0e8)) return false;
    float3 wi = toLight * rsqrt(dist2);
    float lightCosine = max(0.0, dot(sampleNormal, -wi));
    // abs supports both the particle's two-sided target and the SSS back lobe. Hemisphere/material
    // eligibility is still decided by evalSampleContrib at the current receiver.
    float receiverCosine = abs(dot(receiverNormal, wi));
    geometry = lightCosine * receiverCosine / dist2;
    return geometry >= 1.0e-8 && geometry <= 1.0e6;
}

bool restirValidJacobian(float3 samplePos, float3 sampleNormal, float3 sourcePos, float3 sourceNormal,
                         float3 hitPos, float3 n) {
    // Set here although both are out parameters: `||` may leave the second one unwritten, and a value the
    // compiler cannot prove dead is carried around the whole bounce loop.
    float sourceGeometry = 0.0;
    float currentGeometry = 0.0;
    if (!restirConnectionGeometry(samplePos, sampleNormal, sourcePos, sourceNormal, sourceGeometry)
            || !restirConnectionGeometry(samplePos, sampleNormal, hitPos, n, currentGeometry)) {
        return false;
    }
    float jacobian = currentGeometry / sourceGeometry;
    // Both comparisons are false for NaN; infinity also falls outside the upper bound.
    return jacobian >= RESTIR_JACOBIAN_MIN && jacobian <= RESTIR_JACOBIAN_MAX;
}

public bool restirPreviousPixel(float3 hitPos, float3 motionPrev, uint2 dimensions,
                         out int2 previousPixel) {
    float3 currentCameraRelative = hitPos - worldPush.camOffset;
    float4 clip = mul(worldPush.prevViewProj,
            float4(currentCameraRelative + worldPush.camDelta - motionPrev, 1.0));
    if (clip.w <= 0.0) {
        previousPixel = int2(0, 0);
        return false;
    }
    float2 uv = clip.xy / clip.w * 0.5 + 0.5;
    previousPixel = int2(floor(uv * float2(dimensions)));
    return all(previousPixel >= int2(0, 0)) && all(previousPixel < int2(dimensions));
}

// Star-artifact fix: spatial ReSTIR offsets were 4 cardinal directions * discrete radius 1..8,
// producing petal/star patterns on ground from emissives (Copper Bulb, Redstone Lamp, Magma).
// New version samples a random disk with per-frame jitter, giving smooth circular spread.
public float2 restirDiskOffset(uint sampleIndex, uint hash) {
    // Combine sample index, hash and frameIndex for temporal jitter
    uint h = hash ^ (sampleIndex * 1973u + 9277u) ^ (worldPush.frameIndex * 26699u + 12345u);
    h = pcg(h);
    float a01 = float(h & 0xFFFFu) / 65535.0; // angle 0..1
    h = pcg(h);
    float r01 = float((h >> 8u) & 0xFFFFu) / 65535.0; // radius 0..1
    // sqrt for uniform disk area
    float radius = sqrt(r01) * 8.0; // max 8 px, circular
    // Per-frame angular jitter to break any residual alignment
    float angleJitter = float(worldPush.frameIndex & 255u) / 255.0 * 6.2831853;
    float angle = a01 * 6.2831853 + angleJitter;
    return float2(cos(angle), sin(angle)) * radius;
}

public int2 restirSpatialOffset(uint sampleIndex, uint hash) {
    float2 f = restirDiskOffset(sampleIndex, hash);
    // Add sub-pixel jittering per frame to smooth the sampling pattern
    // Fix CI E30047: pcg() takes inout, so expression must be l-value. Store in temp var.
    uint hjSeed = hash ^ worldPush.frameIndex * 7411u;
    uint hj = pcg(hjSeed);
    float jitterX = (rndf(hj) - 0.5) * 0.8;
    float jitterY = (rndf(hj) - 0.5) * 0.8;
    return int2(int(round(f.x + jitterX)), int(round(f.y + jitterY)));
}

// PackedRestirReservoir.meta: the candidates in the low bits, and whether the shadow ray found something in front of the
// lamp. This place does not take up such a lamp in the next frame, only to send one more ray into the same wall. RTXDI does
// it like that (RTXDI_StoreVisibilityInDIReservoir with discardIfInvisible).
static const uint RESTIR_META_M = 0x7fffu;
static const uint RESTIR_META_UNSEEN = 0x8000u;

// After restirStore, by the pixel that owns the record.
public void restirMarkUnseen(uint pixelIndex) {
    if (pc.restirCurrentAddr == 0 || !restirRecordInRange(pixelIndex)) return;
    DevicePtr<PackedRestirReservoir> records = DevicePtr<PackedRestirReservoir>(pc.restirCurrentAddr);
    records[pixelIndex].meta = records[pixelIndex].meta | RESTIR_META_UNSEEN;
}

public void restirStore(Reservoir r, uint pixelIndex, float3 surfacePos, float3 surfaceNormal,
                 bool twoSided) {
    if (pc.restirCurrentAddr == 0
            || !(r.W > 0.0 && r.W <= RESTIR_MAX_W
                && r.M > 0.0 && r.M <= RESTIR_MAX_M && r.phat >= RESTIR_MIN_PHAT)) return;
    PackedRestirReservoir record;
    record.sampleCameraRelative = r.pos - worldPush.camOffset;
    record.area = r.area;
    record.surfaceCameraRelative = surfacePos - worldPush.camOffset;
    record.W = r.W;
    record.sampleNormal = restirPackNormal(r.lnrm);
    record.packedLe = r.packedLe;
    record.surfaceNormal = restirPackNormal(surfaceNormal);
    uint storedM = min(uint(round(r.M)), uint(RESTIR_MAX_M));
    record.meta = storedM
            | (min(r.age, 0xffu) << 16u)
            | ((pc.lightGeneration & 0x7fu) << 24u)
            | (twoSided ? 0x80000000u : 0u);
    if (!restirRecordInRange(pixelIndex)) return;
    DevicePtr<PackedRestirReservoir>(pc.restirCurrentAddr)[pixelIndex] = record;
}

// Whose sample of the last frame a pixel takes up: that of a pixel up to three away, by a grid of 4 x 4 pixels that lies
// elsewhere in each frame and has its pixels swapped. Taking up its own, a pixel would show the same lamp for several
// frames on end, which a denoiser that expects fresh grain in every frame takes for light, and makes patches of (DLSS-RR
// Integration Guide 3.5, "permutation sampling").
int2 restirSwappedPixel(int2 pixel) {
    uint random = worldPush.frameIndex * 747796405u + 2891336453u;
    random = pcg(random);
    int2 offset = int2(random >> 16u & 3u, random >> 18u & 3u);
    return ((pixel + offset) ^ 3) - offset;
}

// `previousPixel` showed this surface a frame ago, if `hasPreviousPixel`.
//
// Combines the fresh pick with reservoirs that pixels stored a frame ago, each looked at from the CURRENT receiver: its lamp
// stands for M candidates, so its resampling weight is pHat_current * W * M. All three factors are bounded before they
// enter, and invalid Jacobians and near-zero targets are left out rather than allowed to manufacture a huge reciprocal weight
// in the end. Of the one chosen so far only the pixel is kept, and the reservoir there read again when all have been seen.
public Reservoir restirSpatiotemporal(LampPick fresh, uint freshCandidates, uint2 pixel, uint2 dimensions,
                       bool hasPreviousPixel, int2 previousPixel,
                       float3 hitPos, float3 motionPrev, float3 n, float3 v, float3 rd,
                       float3 diffAlb, float3 F0, float rough, bool twoSided, float sss,
                       inout uint seed) {
    // Normalize the fresh RIS set into a fixed budget before any history enters. The explicit W/luminance clamps remove
    // pathological tails.
    float M = RESTIR_FRESH_M * float(clamp(freshCandidates, 1u, RESTIR_FRESH_CANDIDATES));
    float wSum = 0.0;
    float phat = 0.0;
    float sight = 1.0;
    uint chosen = LAMP_NONE; // the pixel whose reservoir was chosen, or none for the fresh pick
    if (fresh.W > 0.0 && fresh.phat >= RESTIR_MIN_PHAT) {
        phat = fresh.phat;
        sight = fresh.sight;
        wSum = min(fresh.W, min(RESTIR_MAX_W, restirMaxSampleLuminance() / phat)) * M * phat * sight;
    }

    ConstPtr<PackedRestirReservoir> history = ConstPtr<PackedRestirReservoir>(pc.restirPreviousAddr);
    if (hasPreviousPixel) {
        uint surface = lampSightFrom(hitPos, n);
        float cameraDistance = length(hitPos - worldPush.camOffset);
        // Tighter normal acceptance plus the connection-Jacobian test prevents floor/wall edges and disocclusions from
        // exchanging energy.
        uint spatialHash = pixel.x * 1973u + pixel.y * 9277u
                + worldPush.frameIndex * 26699u;
        spatialHash = pcg(spatialHash);
        // First the sample of this very place: that of a pixel beside it, or its own if the other shows something else.
        // Then neighbours. All from last frame's immutable buffer.
        bool foundSame = false;
        for (uint i = 0u; i < 2u + restirSpatialSampleCount(); ++i) {
            bool same = i < 2u;
            if (i == 1u && foundSame) continue;
            int2 other = i == 0u ? restirSwappedPixel(previousPixel)
                    : same ? previousPixel : previousPixel + restirSpatialOffset(i - 2u, spatialHash);
            if (any(other < int2(0, 0)) || any(other >= int2(dimensions))) continue;
            uint otherIndex = uint(other.y) * dimensions.x + uint(other.x);
            PackedRestirReservoir record = history[otherIndex];
            if (!restirFits(record, hitPos - motionPrev, n, twoSided,
                    same ? max(0.20, cameraDistance * 0.01) : max(1.5, cameraDistance * 0.05), same ? 0.95 : 0.90)) {
                continue;
            }
            foundSame = foundSame || same;
            float acceptedM = min(min(float(record.meta & RESTIR_META_M), same ? restirTemporalMCap() : RESTIR_SPATIAL_M_CAP),
                    RESTIR_MAX_M - M);
            if (same && (record.meta & RESTIR_META_UNSEEN) != 0u) {
                // Its candidates count, or what is left would be too bright. They found no light. Not so for neighbours:
                // what is hidden from them may be seen from here, and the lit side of every shadow's edge would get dark.
                M += max(acceptedM, 0.0);
                continue;
            }
            float3 lampPos = restirPlace(record.sampleCameraRelative);
            float3 lampNormal = restirUnpackNormal(record.sampleNormal);
            if (!(acceptedM > 0.0) || !restirValidJacobian(lampPos, lampNormal, restirPlace(record.surfaceCameraRelative),
                    restirUnpackNormal(record.surfaceNormal), hitPos, n)) {
                continue;
            }
            float target;
            evalSampleContrib(lampPos, lampNormal,
                    lightRadiancePacked(record.packedLe) * (max(worldPush.lightScales.x, 0.0) * record.area), 1.0,
                    hitPos, n, v, rd, diffAlb, F0, rough, twoSided, sss, target);
            // The source's W belongs to the source's place; here it may at most reach the brightness limit.
            float seen = lampSight(lampSightPair(surface, lampPos, lampNormal));
            float w = min(target * min(record.W, RESTIR_MAX_W), restirMaxSampleLuminance()) * seen * acceptedM;
            if (!(w > 0.0)) continue;
            M += acceptedM;
            wSum += w;
            if (rndf(seed) * wSum < w) {
                chosen = otherIndex;
                phat = target;
                sight = seen;
            }
        }
    }

    Reservoir result;
    if (chosen == LAMP_NONE) {
        result = lampReservoir(fresh);
    } else {
        PackedRestirReservoir record = history[chosen];
        result.pos = restirPlace(record.sampleCameraRelative);
        result.lnrm = restirUnpackNormal(record.sampleNormal);
        result.le = lightRadiancePacked(record.packedLe) * max(worldPush.lightScales.x, 0.0);
        result.area = record.area;
        result.lamp = LAMP_NONE;
        result.packedLe = record.packedLe;
        result.age = min(((record.meta >> 16u) & 0xffu) + 1u, restirMaxAge());
    }
    result.restir = 1u;
    result.M = M;
    result.phat = phat;
    float rawW = phat >= RESTIR_MIN_PHAT ? wSum / (M * phat * sight) : 0.0;
    result.W = rawW > 0.0 ? min(rawW, min(RESTIR_MAX_W, restirMaxSampleLuminance() / phat)) : 0.0;
    restirStore(result, pixel.y * dimensions.x + pixel.x, hitPos, n, twoSided);
    return result;
}

// A finalized reservoir's lamp as seen from the receiver, ready for its shadow ray. Everything that can be
// settled before the ray is settled here, because whatever is needed after it has to be stored while it is
// under way (see PathFlags in segment.slang).
public struct LampShot {
    public float3 light;  // what the receiver returns, free of throughput, if nothing is in the way; 0 = no ray
    public float3 target; // the point on the lamp
    public uint pair;     // the surface and the lamp, for lampSightLearn
    public uint lamp;     // as in Reservoir
    public uint info;     // the specular share of `light` per channel, 10-bit UNORM each, and LAMP_SHOT_REUSED

    public float3 specularShare() {
        return float3(info & 0x3ffu, (info >> 10u) & 0x3ffu, (info >> 20u) & 0x3ffu) / 1023.0;
    }
};
// The reservoir went through ReSTIR reuse: its light is bounded after the shadow ray.
public static const uint LAMP_SHOT_REUSED = 0x80000000u;

// `splitLobes` also works out how much of the light is specular, for a surface whose light NRD filters per lobe.
public LampShot aimLamp(Reservoir s, float3 hitPos, float3 n, float3 v, float3 rd, float3 diffAlb,
                 float3 F0, float rough, bool twoSided, float sss, float spread, bool splitLobes) {
    LampShot shot;
    shot.light = float3(0.0, 0.0, 0.0);
    shot.target = s.pos;
    shot.pair = 0u;
    shot.lamp = LAMP_NONE;
    shot.info = 0u;
    if (s.W <= 0.0 || s.phat <= 0.0) {
        return shot;
    }
    float phat;
    float3 diffPart;
    float3 specPart;
    float3 contrib = evalSampleContribSplit(lampStandingOff(s.pos, hitPos, n, spread), s.lnrm, s.le, s.area,
            hitPos, n, v, rd,
            diffAlb, F0, rough, twoSided, sss, phat, diffPart, specPart);
    if (phat <= 0.0) {
        return shot;
    }
    shot.light = contrib * (s.restir != 0u ? min(s.W, RESTIR_MAX_W) : s.W);
    shot.pair = lampSightPair(lampSightFrom(hitPos, n), s.pos, s.lnrm);
    shot.lamp = s.lamp;
    if (splitLobes) {
        uint3 share = uint3(saturate(specPart / max(contrib, 1.0e-20)) * 1023.0 + 0.5);
        shot.info = share.x | (share.y << 10u) | (share.z << 20u);
    }
    if (s.restir != 0u) {
        shot.info |= LAMP_SHOT_REUSED;
    }
    return shot;
}

// Fire the shot's ONE shadow ray and return the light that arrives, still free of throughput. The one ray serves
// whichever term fired for the lamp (front BRDF, twoSided billboard, or SSS backscatter) — the origin is biased
// toward the lamp's side of the surface.
public float3 traceLamp(LampShot shot, float3 hitPos, float3 n) {
    if (max(shot.light.x, max(shot.light.y, shot.light.z)) <= 0.0) {
        return float3(0.0, 0.0, 0.0);
    }
    // Pick the shadow-ray origin on the sample's side of the surface FIRST, then measure the ray from
    // that origin — measuring dist from hitPos while tracing from the biased origin shifts the ray tip
    // up to SURF_BIAS*ndl toward the emitter plane, beating the 0.001*dist stop-short margin for lights
    // closer than ~SURF_BIAS/0.001 blocks -> shadow ray hits the emitter's own face -> per-texel black.
    float side = dot(n, shot.target - hitPos) >= 0.0 ? 1.0 : -1.0;
    float3 origin = hitPos + side * n * SURF_BIAS;
    float3 toL = shot.target - origin;
    float dist = length(toL);
    // Stop just short of the sample point so the ray doesn't self-occlude on the emitter's own face.
    float3 arrives = frequentVisibility(origin, toL / dist, dist * 0.999).transmittance;
    lampSightLearn(lampSightFrom(hitPos, n), shot.pair, shot.lamp, luminance(arrives),
            asuint(toL.x) + 3u * asuint(toL.y) + 5u * asuint(toL.z));
    float3 shaded = shot.light * arrives;
    if ((shot.info & LAMP_SHOT_REUSED) != 0u) {
        // Last-line firefly suppression after visibility and target re-evaluation. This catches the case
        // where a capped p-hat was selected but the full RGB contribution at the final receiver is much
        // larger. Hue is preserved by scaling all channels together.
        float shadedLuminance = luminance(shaded);
        if (!(shadedLuminance >= 0.0)) return float3(0.0, 0.0, 0.0);
        float maxLuminance = restirMaxSampleLuminance();
        if (shadedLuminance > maxLuminance) {
            shaded *= maxLuminance / shadedLuminance;
        }
    }
    return shaded;
}

// Analytic held-item light (WorldPush.handLight): xyz position in the rebased space, w packed
// intensity (radiance*area product of the equivalent emitter; 0 = no luminous held item this
// frame). Held-item geometry never enters the RIS emitter light buffer — that buffer collects
// terrain quads only — so without this term a torch in hand lights the scene through rare
// indirect bounce hits alone and reads as a faint glow at best. This gives it the same direct
// treatment the celestial light gets: one visibility ray per receiver, inverse-square falloff,
// Lambertian irradiance for the caller to multiply by brdf and throughput. Runtime scale is
// lightScales.y (the Video Settings held-item intensity slider).
public float3 handLightIrradiance(float3 origin, float3 hitPos, float3 n, bool twoSided) {
    float intensity = worldPush.handLight.w * max(worldPush.lightScales.y, 0.0);
    if (intensity <= 0.0) {
        return float3(0.0, 0.0, 0.0);
    }
    float3 toL = worldPush.handLight.xyz - hitPos;
    float d2 = dot(toL, toL);
    if (d2 < 1.0e-4) {
        return float3(0.0, 0.0, 0.0);
    }
    float dist = sqrt(d2);
    float3 ldir = toL / dist;
    float ndl = twoSided ? abs(dot(n, ldir)) : max(0.0, dot(n, ldir));
    if (ndl <= 0.0) {
        return float3(0.0, 0.0, 0.0);
    }
    // Stop well short of the light centre: geometry near the flame (another player's held item, the
    // local player's own body in third person) would otherwise occlude the very light it carries.
    // The floor keeps tmax strictly above RAY_TMIN so the degenerate close-range ray stays valid.
    float tmax = max(dist - 0.25, 2.0 * RAY_TMIN);
    // CULL_HAND_LIGHT: ordinary occluders except the first-person viewmodel — its captured arm/item
    // sits at the light position and otherwise floats a phantom shadow in the middle of the beam.
    VisibilityResult shadow = frequentVisibilityCulled(origin, ldir, tmax, CULL_HAND_LIGHT);
    float3 vis = shadow.transmittance;
    if (max(vis.r, max(vis.g, vis.b)) <= 0.0) {
        return float3(0.0, 0.0, 0.0);
    }
    // Per-item tint (torch warm, soul torch cyan, lava orange-red...); near-distance clamp keeps
    // the estimate finite when the receiver practically touches the flame.
    return vis * (worldPush.handLightColor.xyz * ndl * intensity / max(d2, 0.25));
}

// Night vision's fill light (WorldPush.nightVision). Vanilla lifts every lightmap value to at least
// NIGHT_VISION_COLOR * intensity, so nothing in view falls below a dim grey however dark it is. Ray tracing
// never samples the lightmap, so this adds a lift as irradiance on the surfaces the camera sees instead.
// The CPU sizes it against the display exposure (RtComposite.nightVisionPush): it shows at a fixed, dim
// brightness on screen, so at night it stays near moonlight and leaves moon shadows readable (night
// vision also raises the auto-exposure ceiling, which brings the real light up), next to torches it grows
// so dark corners stay visible, and in daylight it is capped well under the sun.
//
// A uniform lift flattens everything it dominates, so it keeps the two cues vanilla's floor keeps:
//  - Face shade. Vanilla multiplies the floor by its per-face shade, so weight by the normal the same way,
//    with vanilla's default face shades (CardinalLighting.DEFAULT): up 1.0, down 0.5, north/south 0.8,
//    east/west 0.6. The Nether's set (0.9 up and down) is not mirrored. The weights sum over the squared
//    normal components, so an axis-aligned face gets the vanilla value and a tilted one blends between them.
//  - Ambient occlusion. Vanilla's smooth lighting darkens corners, wall bases and overhangs under the floor
//    too. One cosine-distributed ray of NIGHT_VISION_AO_RADIUS blocks does the same here: the fill counts
//    only along directions open for that distance, so it averages to the cosine-weighted open fraction of
//    the hemisphere near the surface. Beyond that radius a cave or a room stays lit, as night vision should.
//    Like vanilla's, the darkening never reaches black: the open fraction only scales the fill between
//    NIGHT_VISION_AO_FLOOR and 1, so the walls of a one-wide tunnel (almost fully closed within the radius)
//    keep close to half of it instead of a noisy few percent. The player's own body, particles and the
//    viewmodel are left out of the ray (CULL_HAND_LIGHT), as vanilla's occlusion ignores them too.
// The caller adds it only where a camera or mirror ray arrives. Added again at diffuse-bounce vertices,
// it would light every crevice a second time by interreflection and wash out the occlusion it just applied.
public static const float NIGHT_VISION_AO_RADIUS = 2.0;
public static const float NIGHT_VISION_AO_FLOOR = 0.4;

public float3 nightVisionIrradiance(float3 origin, float3 n, inout uint seed) {
    if (worldPush.nightVision.w <= 0.0) {
        return float3(0.0, 0.0, 0.0);
    }
    float3 n2 = n * n;
    float shade = n2.x * 0.6 + n2.z * 0.8 + n2.y * (n.y > 0.0 ? 1.0 : 0.5);
    VisibilityResult open = frequentVisibilityCulled(origin, cosineDir(n, seed), NIGHT_VISION_AO_RADIUS,
            CULL_HAND_LIGHT);
    float3 occlusion = lerp(float3(NIGHT_VISION_AO_FLOOR, NIGHT_VISION_AO_FLOOR, NIGHT_VISION_AO_FLOOR),
                            float3(1.0, 1.0, 1.0), open.transmittance);
    return worldPush.nightVision.xyz * shade * occlusion;
}

// Brief local point light from a lightning strike. It is zero outside the short flash window, so the
// extra visibility query only runs for a few frames per storm. The smooth radius falloff prevents an
// inverse-square singularity while keeping terrain close to the strike dramatically illuminated.
public float3 lightningIrradiance(float3 origin, float3 hitPos, float3 n, bool twoSided) {
    float intensity = min(abs(worldPush.lightning.w), 5.0);
    if (intensity <= 1.0e-4) {
        return float3(0.0, 0.0, 0.0);
    }
    // From a point on the bolt well above the ground: at its foot, flat ground would get no light at all.
    float3 toLight = worldPush.lightning.xyz + float3(0.0, 10.0, 0.0) - hitPos;
    float distanceSquared = dot(toLight, toLight);
    if (distanceSquared < 1.0e-4) {
        return float3(0.0, 0.0, 0.0);
    }
    float distanceToLight = sqrt(distanceSquared);
    float radiusFade = saturate(1.0 - distanceToLight / 72.0);
    if (radiusFade <= 0.0) {
        return float3(0.0, 0.0, 0.0);
    }
    float3 ldir = toLight / distanceToLight;
    float ndlSigned = dot(n, ldir);
    float ndl = twoSided ? abs(ndlSigned) : max(0.0, ndlSigned);
    if (ndl <= 0.0) {
        return float3(0.0, 0.0, 0.0);
    }
    // Callers already provide a bias-safe ray origin for this surface/particle hit.
    VisibilityResult shadow = visibility(origin, ldir, max(distanceToLight - 0.25, 2.0 * RAY_TMIN));
    float3 vis = shadow.transmittance;
    if (max(vis.r, max(vis.g, vis.b)) <= 0.0) {
        return float3(0.0, 0.0, 0.0);
    }
    float attenuation = (2500.0 * intensity * radiusFade * radiusFade) / max(distanceSquared, 16.0);
    return vis * float3(1.0, 0.96, 0.88) * (ndl * attenuation);
}

// TLAS instance-mask bits (set on the Java side, ANDed against these per-ray cull masks):
//   bit 0 (0x01) — secondary rays: shadows, GI bounces, reflections.
//   bit 1 (0x02) — the primary camera ray.
// Terrain / entities / block entities keep 0xFF (both bits). Particles use 0x02: primary-visible.
// The held-item light traces with CULL_HAND_LIGHT (bits 2..7): everything above except the
// first-person viewmodel (0x01), which must not shadow its own beam.
