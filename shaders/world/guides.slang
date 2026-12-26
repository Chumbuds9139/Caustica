// DLSS-RR guide state and everything that resolves it: the gv_* captures, the foreground specular
// surface and its reflection motion vector, and the image writes.
// PRIMARY PASS ONLY. Depends on trace, water and segment.

// Primary-visibility guide attributes. Pass A traces exactly one sample per pixel; a split reflection
// leaf supplies the spec endpoint and its transmission leaf may replace the ordinary tuple.

import world_common;
import world_core;
import math;
import medium;
import water;
import trace;
import segment;

public static float3 gv_normal = float3(0.0, 0.0, 0.0);
public static float3 gv_albedo = float3(0.0, 0.0, 0.0);
public static float gv_rough = 0.0;
public static float3 gv_hitCamRel = float3(0.0, 0.0, 0.0);       // primary-surface hit position relative to the current camera
public static bool gv_motionUseRefracted = false; // true when the MV tracks the refracted hit (its own reprojection delta)
// World-space displacement of the motion-guide surface since the previous frame (0 for static
// terrain/sky, an entity's per-vertex/object motion for a dynamic hit).
public static float3 gv_motionObjDisp = float3(0.0, 0.0, 0.0);
// Transmission replaces the ordinary guide tuple with the visible destination, so RR's specular inputs
// (specular albedo + reflection MV) need the foreground glass/water interface kept separately. This is
// the surface the reflection physically lives on; for an opaque primary hit it is that hit itself.
public struct SpecSurface {
    public float3 camRel;         // interface position relative to the current camera
    public float3 normal;         // FP32: reflection reprojection amplifies normal quantization at distance
    public float3 previousNormal; // the same normal one frame ago; equal to `normal` unless the surface animates
    public float3 mirrorStart;    // where the reflected ray leaves it, relative to the current camera
    public float3 motionPrev;     // current-minus-previous displacement of the reflecting surface
    public float roughness;
    public float3 albedo;         // specular albedo fed to DLSS-RR for demodulation (0 = pure diffuse)
};
public static SpecSurface gv_spec = {};
// The part of a split pixel that comes from there (pathRecord) and 1, or 0 if no path does.
public static uint gv_mirrorPart = 0u;

// Water gives everything itself: the height-field shading point, the waved normal now and last frame, and a start
// for the reflected ray beyond its mesh, which the waves lift it off.
public SpecSurface makeSpecSurface(float3 camRel, float3 normal, float3 previousNormal,
                            float3 mirrorStart, float3 motionPrev, float roughness, float3 albedo) {
    SpecSurface s;
    s.camRel = camRel;
    s.normal = normal;
    s.previousNormal = previousNormal;
    s.mirrorStart = mirrorStart;
    s.motionPrev = motionPrev;
    s.roughness = roughness;
    s.albedo = albedo;
    return s;
}

public SpecSurface makeSpecSurface(float3 camRel, float3 normal, float3 motionPrev,
                            float roughness, float3 albedo) {
    return makeSpecSurface(camRel, normal, normal,
            offsetSurfaceOrigin(camRel, normal, reflect(camRel, normal), SURF_BIAS),
            motionPrev, roughness, albedo);
}

public SpecSurface makeSpecSurface(float3 camRel, float3 normal, float roughness, float3 albedo) {
    return makeSpecSurface(camRel, normal, float3(0.0, 0.0, 0.0), roughness, albedo);
}

// The colour the light has from the surface the guide ray in `direction` just met, be it metal or not. A surface seen
// in or through another has only this one guide: the specular one belongs to that other surface.
float3 payloadReflectance(float3 direction) {
    if (payloadMaterial() == MATERIAL_PARTICLE) {
        return payload.albedo;
    }
    float metal = clamp(payloadMetalness(), 0.0, 1.0);
    float rough = metallicShininessRoughness(clamp(payloadRoughness(), 0.0, 1.0), metal);
    return payload.albedo * (1.0 - metal)
            + metal * rrSpecularAlbedo(payload.f0, rough, dot(payload.normal, direction));
}

// The motion of what lay behind the previous camera, which a quick turn makes of a good part of the picture. It has no
// place there, but it does have a side it came in from: `clip` is its undivided position. No motion at all would claim
// that it was in the same pixel, and the denoisers then keep the light of whatever was: the ground ahead took on the
// shadow of a cloud over the ground behind, up to a straight line.
float2 motionFromBehind(float2 clip, float2 size) {
    float side = length(clip);
    // Long enough to leave the picture in any direction, from any pixel.
    return (side > 1.0e-6 ? clip / side : float2(1.0, 0.0)) * 2.0 * max(size.x, size.y);
}

// angle can land behind the eye even though the reflector itself is comfortably in view. The undivided position then.
public float2 projectPrevNdc(float3 worldPos, out bool valid) {
    float4 clip = mul(worldPush.prevViewProj, float4(worldPos - worldPush.camOffset + worldPush.camDelta, 1.0));
    valid = clip.w > 0.0;
    return valid ? clip.xy / clip.w : clip.xy;
}

// Previous-frame screen position of a planar reflection. The reflected image of a world point P seen
// in a planar reflector is the MIRROR image V = mirror(P) across the surface plane: the eye sees V
// along a straight line, so the reflection appears at proj(V). Project the mirror image directly.
// Gotcha: intersecting a reflection ray with the surface plane divides by dot(mirrorDir, n), which
// explodes at grazing angles and produces non-zero MV in a static scene. Mirroring is division-free, so
// static MV is bit-exact zero at any incidence. The reflector is assumed static (terrain / water);
// reflectedMotionPrev carries the reflected content's own displacement.
public float2 previousReflectionNdc(float3 surfacePos, float3 surfaceNormal, float3 surfaceMotionPrev,
                             float3 reflectedWorldPos, float3 reflectedMotionPrev, out bool valid) {
    float3 n = normalize(surfaceNormal); // mirror(P) is orientation-independent, so no viewer flip needed
    float3 previousSurfacePos = surfacePos - surfaceMotionPrev;
    float3 prevHit = reflectedWorldPos - reflectedMotionPrev;
    float3 mirroredHit = prevHit - 2.0 * n * dot(prevHit - previousSurfacePos, n);
    return projectPrevNdc(mirroredHit, valid);
}

// Reflection guides remain owned by the physical foreground interface even when transmission later
// replaces the ordinary guide tuple. The same non-SER probe resolves both motion and, for exact
// mirrors, the colour of what is seen in them. Destinations without a colour of their own keep the
// foreground material reflectance: sky, emissive surfaces and water would otherwise give
// RR a zero or recursively defined demodulation signal.
//
// In a split pixel this is the way of the mirrored part (see lookBeyond), which is queued already.
public float2 resolveSpecularGuides(SpecSurface surface, float3 primaryDir,
                             float2 currentNdc, float2 size, float primaryConeSpread,
                             out float3 specAlbedo) {
    specAlbedo = surface.albedo;
    if (length(surface.normal) < 0.5
            || max(surface.albedo.r, max(surface.albedo.g, surface.albedo.b)) <= 0.001
            || surface.roughness > SPEC_MOTION_ALPHA_MAX) {
        return float2(0.0, 0.0);
    }

    float3 surfacePos = surface.camRel + worldPush.camOffset;
    float3 n = normalize(surface.normal);
    float3 specDir = reflect(primaryDir, n);

    float3 reflectedHit;
    float3 reflectedMotionPrev;
    if (gv_mirrorPart != 0u) {
        uint part = gv_mirrorPart - 1u;
        uint record = pathRecord(part);
        PathSegment path = loadPathSegment(record);
        Beyond seen = lookBeyond(path, record, part == 0u && pixelIsSplit(), CULL_SECONDARY, float3(1.0, 1.0, 1.0));
        // In the line of sight, or the mirror image of a still scene would seem to move: the start is a little off the
        // surface, and panes shift what is seen through them.
        reflectedHit = surfacePos + specDir * (seen.found
                ? dot(seen.camRel + worldPush.camOffset - path.ro, specDir) : 1.0e6);
        reflectedMotionPrev = seen.motionPrev;
        if (surface.roughness <= MIRROR_ALPHA_MAX && seen.opaque
                && max(seen.colour.r, max(seen.colour.g, seen.colour.b)) > 0.001) {
            specAlbedo = surface.albedo * seen.colour;
        }
    } else {
        // Pass A stops radiance traversal at the first surface, so reflection motion keeps one dedicated,
        // deterministic guide probe.
        traceGuide(CULL_SECONDARY, surface.mirrorStart + worldPush.camOffset, RAY_TMIN, specDir, 10000.0,
                max(length(surface.camRel) * primaryConeSpread, RAY_CONE_MIN_WIDTH),
                max(primaryConeSpread, RAY_CONE_MIN_SPREAD));
        if (payload.hitT > 0.0) {
            reflectedHit = surfacePos + specDir * payload.hitT;
            uint reflectedMaterial = payloadMaterial();
            // Closest-hit writes motionPrev for every material. Terrain/water are zero; dynamic opaque and
            // dielectric entities carry their per-vertex/object displacement.
            reflectedMotionPrev = payload.motionPrev;
            if (surface.roughness <= MIRROR_ALPHA_MAX
                    && (reflectedMaterial == MATERIAL_OPAQUE
                        || reflectedMaterial == MATERIAL_PARTICLE)
                    && payloadEmission() <= 0.0) {
                float3 reflectance = payloadReflectance(specDir);
                if (max(reflectance.r, max(reflectance.g, reflectance.b)) > 0.001) {
                    specAlbedo = surface.albedo * reflectance;
                }
            }
        } else {
            reflectedHit = surfacePos + specDir * 1.0e6;
            reflectedMotionPrev = float3(0.0, 0.0, 0.0);
        }
    }
    float3 previousN = length(surface.previousNormal) >= 0.5
            ? normalize(surface.previousNormal) : n;
    bool prevValid;
    float2 prevNdc = previousReflectionNdc(
            surfacePos, previousN, surface.motionPrev,
            reflectedHit, reflectedMotionPrev, prevValid);
    return prevValid ? (prevNdc - currentNdc) * 0.5 * size : motionFromBehind(prevNdc, size);
}

public void setTransmissionGuide(float3 hitCamRel, float3 motionPrev, float3 normal,
                          float roughness, float3 diffuseAlbedo) {
    gv_hitCamRel = hitCamRel;
    gv_motionObjDisp = motionPrev;
    gv_motionUseRefracted = true;
    gv_normal = normal;
    gv_rough = roughness;
    gv_albedo = diffuseAlbedo;
}

// Per-channel floor for the transmittance folded into the transmitted diffuse-albedo guide. FP16
// guide textures flush anything below ~6e-8 to zero, and a zero albedo makes every demodulating
// consumer (DLSS-RR internally, NRD/SVGF after their own floors) divide by ~0. 1e-3 clears both
// hazards while staying invisible: below it the transmitted lobe carries under 0.1% of the floor's
// diffuse, so the pixel is effectively the foreground Fresnel reflection and the guide is moot.
public static const float GUIDE_TRANSMITTANCE_MIN = 1.0e-3;

// How much air may lie between panes for the path to be brought along through all of them (see lookBeyond). What air
// adds to the picture before the start of a path, pass B works out in one piece along the straight line from the eye,
// without the colour of the panes and without the turn in a mirror, for which it is half as much.
static const float AIR_BETWEEN_PANES = 16.0;

// What the eye sees through the glass or water that splits a pixel, or in the mirror of it.
struct Beyond {
    float3 camRel;     // where it seems to be: behind a side that throws the ray back, straight on
    float3 motionPrev;
    float3 normal;     // zero for the sky
    float roughness;
    float3 colour;     // the share of the light on it that reaches the eye: its own colour by that of all the panes
    bool found;
    bool opaque;       // a surface with a colour, neither sky nor glass nor water
};

// Follows one part of a split pixel to what is seen at its end, through everything the eye can look through.
//
// The path pass B takes goes the same way as long as it meets nothing but panes, so it can be brought along (see
// `together`). What waits for it in the queue in the end begins behind the last of them and comes with the surface found there, and pass B need
// not trace any of that again. At each further pane chance decides, as it does in pass B, whether the path goes on or is
// thrown back there. It also stays behind when the next face is water, or a pane too far away. All samples of a pixel
// share what chance has decided here.
//
// `filter` arrives as the transmittance of the camera prefix (Pass A applied the same factor to
// the split throughputs) and leaves as the transmittance of the ENTIRE walk: every segment
// multiplies in the Beer–Lambert attenuation of the medium it travelled through, exactly the factor
// Pass B applies to the real transmitted branch over the same deterministic hops. Folding it into the
// endpoint albedo is what keeps the denoiser's contract honest for translucent pixels:
//
//     colour_diffuse ≈ gAlbedo · destinationIrradiance
//
// The destination's irradiance is CONTINUOUS with the dry land beside the water — the absorption that
// makes the pixel darker lives in the colour, so it must live in the albedo too, or the demodulated
// signal the denoiser filters carries a fake luminance cliff at the waterline. DLSS-RR rebuilds that
// cliff as a bright ring around the body of water (most visible in caves, where the transmitted floor
// is the dominant lobe and RR's auto-exposure amplifies the dark frame), which is why the old guide —
// the destination albedo with NO water attenuation — read as a halo around water. NRD and SVGF
// demodulate by the same texture (and re-modulate by it downstream), so their round trip stays exact;
// only the domain they filter in improves.
Beyond lookBeyond(PathSegment queued, uint record, bool split, uint cullMask, float3 filter) {
    Beyond seen = {};
    PathSegment path = queued;
    // The start is already offset off the foreground interface (Pass A uses
    // waterWaveContinueOrigin so a crest/trough cannot immediately re-hit the rest-plane mesh).
    float3 ro = path.ro;
    float3 direction = path.rd;
    MediumStack medium = path.medium;
    float rayConeWidth = path.rayConeWidth;
    int bounceCap = int(worldPush.maxBounces & 0xFFu);
    // The path is still where this walk is. It only comes along in one row of the performance test: with the surface at
    // the end handed over, pass B had fewer rays to trace, but took longer.
    bool together = worldFeature(worldPush, FEATURE_PROBE_PANES_ONCE);
    if (!together) {
        storePathSegment(record, path, split);
    }
    float air = queued.mirrored ? 0.5 * AIR_BETWEEN_PANES : AIR_BETWEEN_PANES; // that may still lie between panes
    uint seed = path.seed ^ 0x6c8e9cf5u;
    // A ray that meets the side of water or glass at too flat an angle cannot leave and is thrown back inside. What it
    // meets then the eye has in a mirror, straight on behind that side, and there the guides have to put it:
    // place = unfold * (camera-relative position) + unfoldBy.
    float3x3 unfold = float3x3(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0);
    float3 unfoldBy = float3(0.0, 0.0, 0.0);

    // As far as a path of pass B can look through glass and water (see MAX_FREE_LAYERS there).
    for (uint crossing = 0u; crossing < uint(bounceCap) + MAX_FREE_LAYERS; ++crossing) {
        // From 0, as pass B's rays: a block that touches the glass is a tenth of RAY_TMIN behind it.
        traceBeyondGlass(cullMask, ro, direction, medium.current.water, rayConeWidth, path.rayConeSpread);
        if (payload.hitT < 0.0) {
            if (together) {
                path.found = FOUND_SKY;
            }
            seen.camRel = mul(unfold, ro + direction * 1.0e6 - worldPush.camOffset) + unfoldBy;
            seen.roughness = 1.0;
            seen.colour = filter * SKY_DIFF_ALBEDO;
            seen.found = true;
            break;
        }

        uint material = payloadMaterial();
        float3 hitPos = ro + direction * payload.hitT;
        // Transmittance of the segment just traced: Beer–Lambert over the medium it travelled in
        // (water extinction for water, one-block-reference volume extinction for glass), bounded
        // so a long segment cannot denormalize exp().
        // This replaces the old one-shot `filter *= payload.albedo` per glass entry: the medium
        // the stack pushed already encodes that tint as extinction, so applying the physical factor
        // over the real segment length matches Pass B exactly instead of over-darkening thin panes.
        filter = max(filter * exp(-min(medium.current.extinction * payload.hitT,
                float3(32.0, 32.0, 32.0))), float3(GUIDE_TRANSMITTANCE_MIN));

        if (material != MATERIAL_WATER && material != MATERIAL_DIELECTRIC) {
            if (together) {
                path.found = FOUND_SURFACE;
                storeSurface(record);
            }
            float metalness = material == MATERIAL_PARTICLE
                    ? 0.0 : clamp(payloadMetalness(), 0.0, 1.0);
            seen.camRel = mul(unfold, hitPos - worldPush.camOffset) + unfoldBy;
            seen.motionPrev = mul(unfold, float3(payload.motionPrev));
            seen.normal = mul(unfold, float3(payload.normal));
            seen.roughness = material == MATERIAL_PARTICLE
                    ? 1.0 : metallicShininessRoughness(clamp(payloadRoughness(), 0.0, 1.0), metalness);
            seen.colour = filter * payloadReflectance(direction);
            seen.found = true;
            seen.opaque = payloadEmission() <= 0.0;
            break;
        }

        bool isWater = material == MATERIAL_WATER;
        if (queued.mirrored && isWater) {
            // Water in the mirror of glass or water: its own face has to do as a guide.
            seen.camRel = mul(unfold, hitPos - worldPush.camOffset) + unfoldBy;
            seen.motionPrev = mul(unfold, float3(payload.motionPrev));
            seen.found = true;
            break;
        }
        bool entering = payloadDielectricEntering();
        air -= entering ? payload.hitT : 0.0;
        if (together && (isWater || cameraSubmerged() || air < 0.0)) {
            storePathSegment(record, path, split);
            together = false;
        }
        float3 geometricNormal = normalize(payload.normal);
        float3 interfaceNormal = geometricNormal;
        WaterWaves waterSurf = flatWaterWaves(hitPos, payload.hitT, geometricNormal);
        if (isWater && waterWavesEnabled()) {
            float waterFootprint = rayConeWidth
                    / max(abs(dot(-direction, geometricNormal)), 0.2);
            waterSurf = evaluateWaterWaves(ro, direction, payload.hitT, geometricNormal,
                    worldPush.waterParams.w, worldPush.waterParams.w, waterFootprint,
                    payloadWaterRainExposed());
            interfaceNormal = waterSurf.normal;
            hitPos = waterSurf.position;
        }

        float transmission = clamp(payloadTransmission(), 0.0, 1.0);
        Medium entered = makeDielectricMedium(isWater, max(payloadIor(), 1.0),
                                              payload.albedo, transmission);
        float etaT = entering ? entered.ior : medium.outer.ior;
        float3 nextDirection = refract(direction, interfaceNormal, medium.current.ior / etaT);
        bool thrownBack = dot(nextDirection, nextDirection) <= 0.0;
        rayConeWidth = max(rayConeWidth + path.rayConeSpread * payload.hitT, RAY_CONE_MIN_WIDTH);
        if (together) {
            PathSegment before = path;
            path.throughput *= exp(-medium.current.extinction * payload.hitT);
            path.rayConeWidth = rayConeWidth;
            bool goesOn = path.passFace(bounceCap);
            bool reflected = goesOn && !thrownBack && rndf(seed) < dielectricReflectanceBehind(false, entering,
                    clamp(dot(-direction, interfaceNormal), 0.0, 1.0), medium.current.ior, etaT);
            if (reflected) {
                path.rd = reflect(direction, interfaceNormal);
                path.ro = offsetSurfaceOrigin(hitPos, geometricNormal, path.rd, SURF_BIAS);
                path.mirrored = true;
            }
            if (!goesOn || reflected) {
                storePathSegment(record, goesOn ? path : before, split);
                together = false;
            }
        }
        // (No per-interface tint multiply for glass here: the medium push/pop below plus the
        // per-segment factor above applies the tint's extinction over the true segment length.)
        if (thrownBack) {
            nextDirection = reflect(direction, interfaceNormal);
            float3 across = mul(unfold, interfaceNormal);
            unfoldBy += 2.0 * dot(hitPos - worldPush.camOffset, interfaceNormal) * across;
            for (int row = 0; row < 3; ++row) {
                unfold[row] -= 2.0 * across[row] * interfaceNormal;
            }
        } else if (entering) {
            mediumPush(medium, entered);
        } else {
            mediumPop(medium);
        }
        direction = normalize(nextDirection);
        float bias = isWater || thrownBack ? SURF_BIAS : INSET_TRANSMIT_BIAS;
        ro = isWater && waterWavesEnabled()
                ? waterWaveContinueOrigin(waterSurf, direction, bias)
                : offsetSurfaceOrigin(hitPos, geometricNormal, direction, bias);
        if (together) {
            path.ro = ro;
            path.rd = direction;
            path.medium = medium;
        }
    }
    if (together) {
        storePathSegment(record, path, split);
    }
    return seen;
}

// Deterministic ordinary guide behind the first transmitted interface.
public void resolveTransmissionGuide(PathSegment path, uint record, bool split, float3 filter) {
    // The eye sees particles through the glass, but not the player, as without the glass.
    Beyond seen = lookBeyond(path, record, split, CULL_PRIMARY, filter);
    if (seen.found) {
        setTransmissionGuide(seen.camRel, seen.motionPrev, seen.normal, seen.roughness, seen.colour);
    }
}

// The motion guides are stored as rg16f, whose largest finite value is 65504. A guide point that lands
// just in front of the previous camera's plane divides by a tiny w, which a camera jump (teleport, world
// change) makes likely somewhere on screen: the vector overflows to infinity in the store, and DLSS-RR
// and frame generation are handed it. Anything past this bound is many screens away, which they treat
// the same as any other off-screen previous position, so clamping changes no valid vector; a non-finite
// one (isnan/isinf, since clamp() passes NaN through) means no usable previous position: report none.
static const float MOTION_GUIDE_LIMIT = 16384.0;

float2 storableMotion(float2 motion) {
    if (any(isnan(motion)) || any(isinf(motion))) {
        return float2(0.0, 0.0);
    }
    return clamp(motion, -MOTION_GUIDE_LIMIT, MOTION_GUIDE_LIMIT);
}

// Resolve the captured gv_* guide state into the DLSS-RR guide images after Pass A queues continuations.
public void writeGuides(int2 pix, float3 primaryDir, float2 jndc, float2 size, float primaryConeSpread) {
    // Reflection remains owned by the foreground interface even when a dielectric replaced the ordinary
    // tuple with the transmitted destination.
    float3 specAlbedo;
    float2 specMotion = resolveSpecularGuides(
            gv_spec, primaryDir, jndc, size, primaryConeSpread, specAlbedo);

    // Hardware (non-linear, reversed-Z) depth for DLSS-RR + Frame Generation: project the camera-relative
    // primary hit through the forward view-projection and take ndc z/w — exactly the value a rasterizer
    // would write. Reversed-Z (near=1, far=0), so DLSS gets the DepthInverted flag; sky's far hit -> ~0.
    // Clear transmission uses destination depth so the entire ordinary tuple describes one layer.
    float4 curClip = mul(worldPush.curViewProj, float4(gv_hitCamRel, 1.0));
    float depth = curClip.w > 0.0 ? curClip.z / curClip.w : 0.0;

    // NRD IN_VIEWZ / SVGF reprojection guide: linear view depth of the primary hit (positive, grows forward;
    // the perspective divide's w is exactly that distance). Sky/miss pixels place gv_hitCamRel at
    // 1e6 blocks, so their viewZ lands above CommonSettings::denoisingRange — how REBLUR recognizes
    // INF pixels and how SVGF recognizes sky. Written here (Pass A) because the
    // primary hit is owned here; Pass B only reads it for hit-distance normalization.
    if (nrdEnabled() || viewZEnabled()) {
        // BUGFIX: for sky, curClip.w works out to ~1e6 * |rd.z_view|, which is DIRECTION-dependent:
        // sky rays near the view axis exceed denoisingRange (correctly INF) but sky rays far from the
        // axis fall BELOW it, so the NRD mistakes edge-of-screen sky for geometry and tries to denoise
        // it — a visible circular boundary between "sky treated as sky" and "sky treated as geometry".
        // Detect sky robustly by hit distance instead: sky sits at |gv_hitCamRel| = 1e6 exactly (the
        // miss path writes rd*1e6, sq = 1e12), while real geometry never approaches that — even far LOD
        // terrain stays well under 1e5 blocks (sq < 1e10). A 1e11 threshold separates the two with wide
        // margins on both sides. Force sky viewZ to a guaranteed-INF value regardless of ray direction.
        float hitDistSq = dot(gv_hitCamRel, gv_hitCamRel);
        bool isSky = hitDistSq > 1.0e11;
        gViewZ[pix] = isSky ? 1.0e6 : (curClip.w > 0.0 ? min(curClip.w, 1.0e6) : 1.0e6);
    }

    // Motion vector: reproject this guide point through the previous frame's view-projection.
    // The primary ray was cast through the JITTERED ndc (jndc), so this hit's current screen position is
    // jndc, NOT the pixel centre. Subtract jndc so the MV is jitter-free (= 0 when static), which is
    // what DLSS expects with MVJittered unset. Scaled from NDC into render-pixel space.
    // For a dynamic surface, previous-frame position is the current point minus its world-space
    // displacement; subtracting gv_motionObjDisp de-cameras the MV.
    float4 prevClip = mul(worldPush.prevViewProj,
            float4(gv_hitCamRel + worldPush.camDelta - gv_motionObjDisp, 1.0));
    float2 curNdc = jndc; // primary hit's current screen position is exactly the jittered ray ndc
    // Transmitted content is its own feature: compare its previous and current projections rather than
    // subtracting the primary interface's jittered NDC.
    float4 curClipMotion = gv_motionUseRefracted
            ? mul(worldPush.curViewProj, float4(gv_hitCamRel, 1.0))
            : float4(0.0, 0.0, 0.0, 1.0); // unused; keeps the guard below uniform
    // Guard both perspective divides the way the depth above does. A guide point can land behind either
    // camera — most easily a transmitted destination seen at a grazing angle, or one that leaves the
    // frustum as the camera turns — and w at or below zero turns the divide into an arbitrarily large
    // vector that DLSS-RR reprojects with.
    float2 motion;
    if (gv_motionUseRefracted && curClipMotion.w <= 0.0) {
        motion = float2(0.0, 0.0);
    } else if (prevClip.w > 0.0) {
        if (gv_motionUseRefracted) curNdc = curClipMotion.xy / curClipMotion.w;
        motion = (prevClip.xy / prevClip.w - curNdc) * 0.5 * size;
    } else {
        motion = motionFromBehind(prevClip.xy, size);
    }

    // Guide buffers: first-hit or coherently replaced attributes consumed by the denoiser/DLSS-RR.
    gNormal[pix] = float4(gv_normal, gv_rough);
    // The built-in denoiser takes this one guide out of the light it filters. Metal has all of its colour in the
    // reflections: without them it lost its texture there, and copper beside gold became a gradient.
    gAlbedo[pix] = float4(builtInDenoiser() ? gv_albedo + specAlbedo : gv_albedo, 1.0);
    // It also follows one movement only. In a clear mirror there is nothing to follow but the picture in it.
    bool onlyMirror = all(gv_albedo <= 0.0) && gv_spec.roughness <= MIRROR_ALPHA_MAX;
    gDepth[pix] = depth;
    gMotion[pix] = storableMotion(builtInDenoiser() && onlyMirror ? specMotion : motion);
    gSpecAlbedo[pix] = float4(specAlbedo, 1.0);
    gSpecMotion[pix] = storableMotion(specMotion);
}

public void writeDebugView(int2 pix) {
    float4 normalRough = gNormal[pix];
    float3 dbg;
    if (debugViewId(pc.debugViewPacked) == 1u) {
        dbg = normalRough.xyz * 0.5 + 0.5;
    } else if (debugViewId(pc.debugViewPacked) == 2u) {
        dbg = gAlbedo[pix].rgb;
    } else if (debugViewId(pc.debugViewPacked) == 3u) {
        dbg = float3(gDepth[pix], gDepth[pix], gDepth[pix]);
    } else if (debugViewId(pc.debugViewPacked) == 4u) {
        dbg = float3(normalRough.w, normalRough.w, normalRough.w);
    } else if (debugViewId(pc.debugViewPacked) == 6u) {
        dbg = gSpecAlbedo[pix].rgb;
    } else if (debugViewId(pc.debugViewPacked) == 7u) {
        dbg = float3(clamp(0.5 + gSpecMotion[pix] * 0.05, 0.0, 1.0), 0.5);
    } else {
        dbg = float3(clamp(0.5 + gMotion[pix] * 0.05, 0.0, 1.0), 0.5);
    }
    outImage[pix] = float4(dbg, 1.0);
}
