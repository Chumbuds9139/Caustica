// Indirect pass (pass B of the wavefront split — see docs/WAVEFRONT_PLAN.md).
//
// Resumes the continuations the primary pass queued and runs the bounce loop: NEE toward the sun, RIS
// emitter lighting, thin-surface SSS, BSDF continuation and Russian roulette. It captures no guides and
// owns no motion vectors — guides and primary are deliberately absent from the include list
// below, so guide state cannot leak into this pass by accident.
//
// Lighting is iterative here rather than recursive from closest-hit, so maxRayRecursionDepth stays 1.
// At each surface vertex:
//   * NEE toward the sun — a single analytic directional light, gated by one hit-object visibility
//     query (TerminateOnFirstHit | SkipClosestHit). Lambertian BRDF = albedo/PI.
//   * a cosine-weighted Lambertian continuation ray (throughput *= albedo; the PI and cos cancel).
// Sky / ambient light needs no separate AO pass: continuation rays that escape land in world.rmiss,
// which returns sky radiance — so soft sky fill and contact AO both fall out of the path integral.
//
// Each frame emits a single SPP-averaged (still noisy) estimate; temporal convergence is the denoiser's
// job. With RR disabled the output is the raw noisy path trace — a reference view, not a converged
// image. Output is HDR (R16G16B16A16_SFLOAT); the HDR -> LDR tonemap happens at the display.comp seam.
//
// The build emits an ordinary TraceRay fallback and an optional EXT SER variant from this source.
import world_common;
import world_core;
import math;
import medium;
import segment;
import water;
import trace;
#ifdef CAUSTICA_ENABLE_EXT_SER
import trace_ser;
#endif
import lighting;
import clouds;
import fog;
import sunmap;
import sharc;

// Per-frame path limits, read from the settings where they are used (see worldPush in world_core.slang).
int bounceCap() { return int(worldPush.maxBounces & 0xFFu); }
// Bits 8-15: the last diffuse bounce that still sees entities and block entities (entities.gi-bounces).
int entityBounceCap() { return int((worldPush.maxBounces >> 8u) & 0xFFu); }
// FEATURE_EARLY_ROULETTE (a video option, on by default) starts roulette at the first bounce at any
// bounce count. Unbiased either way; the later start only trades frame time for less multi-bounce noise.
int rouletteStart() { return (bounceCap() <= 3 || worldFeature(worldPush, FEATURE_EARLY_ROULETTE)) ? 1 : 2; }
uint samplesPerPixel() { return max(worldPush.spp, 1u); }
// RIS emitter NEE: direct lighting from block emitters is active when lights are published and the
// candidate count is non-zero. Off => emitters are gathered only on path hits (legacy behaviour).
bool lampSamplingOn() { return worldPush.risCandidates > 0u && worldPush.lightCount > 0u && pc.lightBufAddr != 0; }

// Camera rays, mirror chains and the first few diffuse bounces see everything; deeper diffuse bounces skip
// entities and block entities (CULL_SECONDARY_FAR, see trace.slang).
uint secondaryCull(PathFlags path, int bounce) {
    return (path.showCelestial || bounce <= entityBounceCap()) ? CULL_SECONDARY : CULL_SECONDARY_FAR;
}

// Quality tier of the sky, clouds and fog the current ray sees. FEATURE_SIMPLE_ROUGH_REFLECTION_SKY (a video
// option, on by default): once the path has scattered off a diffuse or rough lobe, its later specular rays take
// the cheap tier, because the lobe has already blurred away the detail the full tier resolves.
bool fullMedia(PathFlags path) {
    return path.showCelestial
            && !(path.scatteredRough && worldFeature(worldPush, FEATURE_SIMPLE_ROUGH_REFLECTION_SKY));
}

// Russian roulette on deeper bounces: a path goes on by the chance of the light it can still bring, and those that do
// count for the others. Where the eye sees clearly along it, in a mirror or through a window, it is spared until little
// is left of that light, because there every path that ends early is a black dot in the picture.
float rouletteChance(bool seenClearly, float3 throughput) {
    float most = max(throughput.r, max(throughput.g, throughput.b));
    return clamp(seenClearly ? 4.0 * most : most, 0.02, 1.0);
}

bool survivesRoulette(bool seenClearly, inout float3 throughput, inout uint seed) {
    float chance = rouletteChance(seenClearly, throughput);
    if (rndf(seed) > chance) {
        return false;
    }
    throughput /= chance;
    return true;
}

// Direct-hit emission of the surface in the payload, free of throughput. It is the material HDR baseline
// (EMISSIVE_STRENGTH * JSON override, baked in Java) times the runtime scale of its kind, so terrain blocks and
// dynamic entities can be adjusted independently from the options menu. Light with a colour of its own, as of an
// enchantment glint, comes on top.
float3 payloadEmittedLight() {
    float3 light = float3(payload.albedo) * payloadEmission()
            * max(payloadDynamicEntity() ? worldPush.lightScales.y : worldPush.lightScales.x, 0.0);
    return (payload.flags & PAYLOAD_ADDED_LIGHT) != 0u ? light + unpackRgb9e5(payload.iorTransmission) : light;
}

// What a surface in plain view gives off itself. The built-in denoiser leaves it out of the light that it filters: there is
// no noise in it, and lava put a pale rim on the blocks that lie in it.
void tellOwnLight(int bounce, float3 light) {
    if (bounce == 0 && builtInDenoiser()) {
        uint2 pixel = DispatchRaysIndex().xy;
        gNrdDiff[pixel] = gNrdDiff[pixel] + float4(light / float(samplesPerPixel()), 0.0);
    }
}

// The share of the sun's or moon's light that arrives from `lightDir` on one side of a surface (`side` is its
// normal there).
//
// What the player looks at gets a shadow ray of its own. A surface that shows only by the light it passes on
// (`blurred`) needs no such sharpness: where the fog has a sun map it asks that, which also knows the clouds.
// Underwater there is no way around the ray, because it finds the wave the light came through.
//
// Scene first, clouds second: what a house already shades is dark, and a cloud must not touch it.
float3 sunOnSurface(float3 hitPos, float3 side, float3 lightDir, bool blurred, bool underwater, inout uint seed) {
    float3 light = float3(0.0, 0.0, 0.0); // left unset, it would be kept across every ray of the path
    if (blurred && !underwater && sunMapActive(worldPush)
            && sunMapOnSurface(worldPush, hitPos, side, float2(rndf(seed), rndf(seed)), light)) {
        return light;
    }
    float3 origin = hitPos + side * SURF_BIAS;
    VisibilityResult shadow = frequentVisibility(origin, lightDir, 10000.0);
    light = shadow.transmittance;
    if (max(light.r, max(light.g, light.b)) > 0.0) {
        light *= cloudSunShadow(worldPush, hitPos - worldPush.camOffset, lightDir);
        // Waves focus the light on what lies below them, and with it everything it does there.
        if (underwater && shadow.waterHitT > 0.0 && waterWavesEnabled()) {
            light *= waterCaustic(origin + lightDir * shadow.waterHitT, lightDir, shadow.waterHitT);
        }
    }
    return light;
}

// The pixel that showed the surface at `hitPos` a frame ago. A straight line from the eye does not find it for what the
// eye sees through glass or water or mirrored in them, but pass A has worked out how the picture moves there.
bool seenLastFrameAt(uint part, bool beyondInterface, float3 hitPos, out int2 pixel) {
    uint2 dimensions = DispatchRaysDimensions().xy;
    if (!beyondInterface) {
        return restirPreviousPixel(hitPos, payload.motionPrev, dimensions, pixel);
    }
    int2 pix = int2(DispatchRaysIndex().xy);
    float2 movement = loadPathSegment(pathRecord(part)).mirrored ? gSpecMotion[pix] : gMotion[pix];
    pixel = int2(floor(float2(pix) + 0.5 + worldPush.jitter + movement));
    return all(pixel >= int2(0, 0)) && all(pixel < int2(dimensions));
}

// Glass and water split a pixel in two: what shows through them and what they mirror. Pass B takes the brighter part
// first, by their shares of the pixel, and works out the other in full only where it can be seen beside it. Head-on, a
// pane mirrors a twentieth of what stands before it: light that adds less than this share of what the pixel has already
// comes from the light cache, whose cubes are too coarse to be looked at but not to be looked at like that.
//
// If it adds more, it is worked out in full by lot, with its share of the pixel as the chance. The light in the cache
// stands in for it either way, and a path that is drawn only brings what differs from that, counted for those that were
// not drawn. On average that is the exact light, without more noise to be seen. Behind further panes the chance is no
// better than that of any path as faint (see survivesRoulette), however bright the room is that they mirror. In a hall of
// glass, working all of it out took 5 ms of a 40 ms frame on an RTX 4050, and 4 ms with the share alone as the chance
// (F8, 2026-12-26).
static const float FAINT_SHARE = 0.08;

// A lamp that shines on a surface only scattered light has reached is, to the eye, a small part of what bounces into a
// spot that sun and lamps light themselves. Where it would add less than this share to what the pixel has already, its
// shadow ray is drawn by lot: the fainter the light, the fewer rays, and each one fired counts for those that were not.
// On average the light stays the same, and no single ray brings more than this share.
static const float FAINT_LAMP_SHARE = 0.25;

// The path tracer: resumes one queued continuation and adds what it gathers to the pixel's sums.
//
// Light is summed per lobe for NRD (REBLUR_DIFFUSE_SPECULAR), together with the first-bounce hit distance of
// each lobe. Every term lands in exactly one of the two sums and the picture is their total, so the ordinary
// (non-NRD) output does not depend on the split. The lobe a path belongs to is decided once: dielectric
// segments are specular from the start; an opaque shading point classifies by its chosen
// continuation lobe; until then (camera prefix, sky) the diffuse sum is the catch-all.
//
// Mind what is still needed after a trace. All of it is stored while the ray is under way and loaded again, on
// every bounce of every pixel (see PathFlags in segment.slang), so settings are re-read, flags share a word and
// each surface term is added the moment it is known.
void tracePath(uint sampleIndex, inout PixelLight light) {
    // Nothing of the pixel's previous path may leak into this one: its shadow rays see the full scene again
    // (narrowed per bounce below), and no first-person surface is being shaded yet (see visibility()).
    gv_secondaryCull = CULL_SECONDARY;
    payload = makeRadiancePayload(0u, 0u);
    PathSegment seg = loadPathSegment(pathRecord(sampleIndex / samplesPerPixel()));
    // Segments split off a dielectric start mid-flight: their first trace inside this call IS the
    // specular continuation hop, so its hit distance feeds the specular channel.
    PathFlags path;
    path.bits = 0u;
    path.firstBounce = seg.bounce;
    path.lobe = seg.bounce > 0 ? LOBE_SPECULAR : LOBE_OPEN;
    path.awaitsHitDistance = seg.bounce > 0;
    // Rays the eye looks along see the sky, clouds and fog in full quality. True after every specular bounce,
    // false after a diffuse one.
    path.showCelestial = seg.showCelestial;
    // Whether an earlier vertex got its sunlight by a shadow ray. The disc in the sky (see world.rmiss) is that
    // light once more, and so small that a scattered ray finds it once in a hundred times: a white speck instead of
    // a reflection. So only a path that has met nothing but mirrors, water and glass (or lobes so tight that
    // the disc can be made out in them) gets to see it.
    path.sunSampled = !seg.showCelestial;
    // Whether the previous vertex's RIS already sampled the block emitters this ray can hit, so a listed
    // emitter it lands on must not add its emission again. True after a diffuse bounce and after a specular
    // one off a lobe wide enough for RIS to carry (EMITTER_NEE_MIN_ALPHA), and still true once such a ray has gone
    // through water or glass, as the lamp's shadow ray did; false for camera rays, reflections off water and glass,
    // tighter lobes and entities, whose emitter reflections come from the traced ray alone.
    path.emittersSampled = !seg.showCelestial;
    path.scatteredRough = !seg.showCelestial;
    path.freeLayers = seg.freeLayers;
    path.straight = seg.bounce > 0 && !seg.mirrored;
    float3 ro = seg.ro;
    float3 throughput = seg.throughput;

    // ---- Cloud over the prefix Pass A already consumed.
    //
    // Pass A hands back a segment that starts AT THE CAMERA for an opaque hit, but for a dielectric
    // (water, glass, ice) it consumes the camera->surface hop itself and queues continuations that
    // start at the surface. Pass A has no radiance accumulator, so it cannot apply the cloud crossed on
    // the way there — and Pass B's loop only ever sees the post-surface segments. The result was the
    // reported bug: looking down at an ocean from above the clouds, the water was drawn at full
    // brightness with no cloud in front of it, while the terrain beside it was correctly dimmed.
    //
    // Recover it here by integrating the cloud over camera -> seg.ro for any segment that does not
    // start at the camera. Applying it to BOTH split branches is exact rather than a double count: the
    // two branches carry throughputs F and (1 - F), so their prefix contributions sum to exactly one
    // crossing (F*S + (1-F)*S = S), and each branch's own throughput picks up the same transmittance
    // the real prefix would have applied.
    // Pass A is fixed at one sample per pixel. Decorrelate each Pass B resample here so configured
    // SPP produces independent lighting/BSDF paths from the shared terminal continuation. The seed
    // is initialised BEFORE the prefix recovery because the fog occlusion sample consumes one rndf
    // draw from it — the march jitter and the path jitter must share one stream.
    uint seed = seg.seed ^ sampleIndex * 2246822519u;
    seed = pcg(seed);
    if (seg.bounce > 0) {
        float3 toStart = ro - worldPush.camOffset;
        float prefixDist = length(toStart);
        // The share of what the prefix adds that this branch stands for. Its throughput has the colour of the glass it
        // has passed since as well, which is behind the prefix or close to its end.
        float branchWeight = saturate(seg.prefixScatterWeight);
        if (prefixDist > 1.0e-4) {
            // Fog first, then cloud: ground-level fog in front of the deck dims the deck's own
            // in-scatter, the same aerial perspective the hit-branch blocks apply in the same order.
            //
            // The medium gate is the CAMERA's own medium, not the continuation's stack: seg.medium
            // already contains the dielectric Pass A consumed at the far end of this prefix (a water
            // or glass entry queues its continuation with the new medium pushed), but the stretch
            // being recovered here was travelled in the medium BEFORE that interface. Atmospheric fog
            // is skipped for a submerged camera; water's extinction and source-lit in-scatter are
            // integrated separately below. fogAppliesHere stays right where the segment really does
            // lie inside the medium it samples: the pass-B hit/miss blocks.
            if (fogEnabled(worldPush) && !cameraSubmerged()) {
                FogVolume preFog = fogSegment(worldPush, worldPush.camOffset, toStart / prefixDist,
                                              prefixDist, seed, seg.showCelestial);
                light.add(branchWeight * preFog.scatter, LOBE_SPECULAR);
                branchWeight *= preFog.transmittance;
                throughput *= preFog.transmittance;
            }
            // Pass A has already attenuated the camera-to-interface prefix before it queued this
            // branch, but it has no radiance accumulator. Add the missing in-scatter here. Fresnel
            // branches share the same prefix, so the branch weight is carried explicitly in
            // PackedPathSegment rather than inferred by dividing throughput by the water
            // transmittance (that ratio collapses once T underflows, which painted moving black
            // circles / concentric contours at a camera-dependent path length).
            if (cameraSubmerged()) {
                light.add(waterHazeScattering(toStart / prefixDist, prefixDist) * branchWeight, LOBE_SPECULAR);
            }
            // Atmospheric clouds are not part of an underwater camera prefix: integrating the deck
            // through water produced a hard horizon seam / dark tile when rays split at the surface.
            // The resumed air segment still evaluates clouds normally after the interface.
            if (!cameraSubmerged()) {
                CloudVolume pre = cloudSegment(worldPush, float3(0.0, 0.0, 0.0), toStart / prefixDist,
                                               prefixDist, cloudSkyAmbient(worldPush), seg.showCelestial);
                light.add(branchWeight * pre.scatter, LOBE_SPECULAR);
                throughput *= pre.transmittance;
                path.cloudBefore = pre.transmittance < 1.0;
            }
        }
    }
    // The rest of the record, read again here because the prefix above may have fired a ray.
    PathSegment start = loadPathSegment(pathRecord(sampleIndex / samplesPerPixel()));
    float3 rd = start.rd;
    path.found = start.found;
    uint rayCone = packHalf2(float2(start.rayConeWidth, max(start.rayConeSpread, RAY_CONE_MIN_SPREAD)));
    // The medium the segment starts in. For the camera segment that is water when the eye is submerged
    // (so the first ray already carries the right relative index and absorption); for a segment split off
    // a dielectric it is whatever the parent was travelling through.
    PackedMediumStack mediumWords = packMediumStack(start.medium);
    // The explicit pc.restirMode uniform chooses the final-color estimator. On the first stable receiver
    // of the pixel's first segment, sample 0 shades the ReSTIR reservoir and is scaled by SPP; sibling SPP paths skip
    // ONLY that receiver. Consequently frame averaging contains one full ReSTIR estimate rather than one
    // ReSTIR estimate diluted by (SPP-1) legacy RIS estimates. Deeper/random paths remain ordinary RIS.
    bool restirOwner = sampleIndex == 0u;
    path.restirPending = sampleIndex < samplesPerPixel() && restirEnabled() && lampSamplingOn();
    // The last two surfaces of this path that counted a visit in the SHaRC cache (see sharc.slang). What the path
    // meets behind them, the next surface, the sky or an entry that ends it, is brought back to them.
    SharcPathState sharcState = sharcInitPath();
    // Decided once per path from the freshly mixed seed, so SPP samples and split leaves gate independently. The
    // second part of a split pixel updates less often, because a path that does may not take the light from the cache.
    path.updatesSharc = sharcEnabled() && sharcReady(worldPush)
            && sharcPathSelected(worldPush, seed) && (sampleIndex < samplesPerPixel() || (seed >> 30u) == 0u);
    // Independent light-proposal RNG. Screen-space coherent selection is intentionally deferred until
    // there is a real presampled RIS tile buffer; direct sharing made tile-shaped lighting noise visible.
    // Measured: making a 16x16 tile share this seed recovers at most 1.3ms, so a future pool should share
    // the POOL rather than the seed — the win is in removing dependent loads, not in coherence.
    uint2 pix = DispatchRaysIndex().xy;
    uint proposalSeed = pix.x * 1973u + pix.y * 9277u + 26699u
            ^ worldPush.frameIndex * 2654435761u ^ sampleIndex * 2246822519u;
    proposalSeed = pcg(proposalSeed);
    for (int bounce = path.firstBounce; bounce <= bounceCap(); bounce++) {
        gv_cheapMedia = path.showCelestial && !fullMedia(path);
        gv_hideDiscs = path.sunSampled;
        // The sky the eye looks straight at, through a window too: the clouds are there already (see world.rmiss). They
        // are those from the eye on, so not where some of them hang before the window.
        gv_cameraRay = path.found == FOUND_SKY && !path.cloudBefore && dot(rd, cameraRay().dir) > 0.999999;
        // Radiance SBT records run any-hit only for true alpha cutout. Translucent/water go straight to
        // closest-hit for dielectric handling. Geometry is double-sided; the chit flips the normal.
        // Bounce rays are secondary (CULL_SECONDARY): they exclude particles and include the player, whom the eye
        // (CULL_PRIMARY) does not see in first person, through glass no more than without.
        // Never hand the tracer a ray it is not defined for (see rayTraceable): the path ends here with
        // what it has gathered, which is all an undefined trace could have added at best.
        if (!rayTraceable(ro, rd)) {
            break;
        }
        // Pass A has traced the first ray already: the surface it found, with the hand over it, waits in the queue,
        // and where it found nothing, a mask that matches nothing takes the ray straight to the sky.
        if (path.found == FOUND_SURFACE) {
            path.found = FOUND_NOTHING;
            loadSurface(pathRecord(sampleIndex / samplesPerPixel()));
        } else {
            uint cullMask = path.found == FOUND_SKY ? 0u : path.straight ? CULL_PRIMARY : secondaryCull(path, bounce);
            float2 cone = unpackHalf2(rayCone);
#ifdef CAUSTICA_ENABLE_EXT_SER
            // SER lifetime phase: keep paths that are not roulette-eligible, paths that may terminate via
            // roulette, and paths guaranteed to end at the bounce cap in separate coherence groups.
            uint pathPhaseHint = bounce >= bounceCap() ? 2u : (bounce >= rouletteStart() ? 1u : 0u);
            // Diagnostic split: only the first serBounces bounces take the hit-object path (15 = all of them).
            uint serBounces = (worldPush.featureFlags >> SER_BOUNCES_SHIFT) & SER_BOUNCES_MASK;
            if (serBounces == SER_BOUNCES_MASK || uint(bounce) < serBounces) {
                traceRadianceReordered(cullMask, ro, 0.0, rd, 10000.0,
                                       path.showCelestial, mediumWords.inWater(), cone.x, cone.y, pathPhaseHint);
            } else {
                traceRadiance(cullMask, ro, 0.0, rd, 10000.0,
                              path.showCelestial, mediumWords.inWater(), cone.x, cone.y);
            }
#else
            traceRadiance(cullMask, ro, 0.0, rd, 10000.0,
                          path.showCelestial, mediumWords.inWater(), cone.x, cone.y);
#endif
        }
        gv_cameraRay = false;
        // The point this ray reaches is shaded with the same view of the scene it was found with.
        gv_secondaryCull = secondaryCull(path, bounce);

        // First-bounce hit distance capture: the trace we just ran is the continuation hop whose
        // distance REBLUR wants for the lobe that spawned it. A miss leaves the distance at 0 —
        // REBLUR's "no data" value, which it treats as a skipped lobe rather than zero distance.
        if (path.awaitsHitDistance && payload.hitT >= 0.0) {
            light.addHitDistance(payload.hitT, path.lobe);
            path.awaitsHitDistance = false;
        }
        MediumStack medium = unpackMediumStack(mediumWords);
        bool mediaFull = fullMedia(path);

        if (payload.hitT < 0.0) {
            // world.rmiss writes sky radiance (gradient + sun/moon disc + stars) into payload.albedo. The
            // packed show-celestial flag decides whether this path segment may see the bright disc.
            float3 sky = payload.albedo;
            // A TLAS miss while still marked underwater did NOT hit the water interface (that is the
            // dielectric hit path above). Treat it as an underwater environment miss instead of
            // intersecting a horizontal plane with rd.y — which produced camera-centred equal-distance
            // rings. The long water column is integrated, then converges to a dark blue far-water
            // environment; the haze's source attenuation uses a fixed reference column, so an overhead
            // block cannot alter its density.
            float skyWaterDistance = clamp(worldPush.underwaterEffects.w, 0.0, 128.0);
            if (medium.current.water && cameraSubmerged() && skyWaterDistance > 0.0) {
                float waterColumnDistance = skyWaterDistance;
                float3 waterColumnScatter = waterHazeScattering(float3(0.0, 1.0, 0.0),
                        waterColumnDistance);
                float hazeStrength = clamp(worldPush.underwaterEffects.x, 0.0, 2.0);
                float fallbackOpticalDepth = waterColumnDistance * 0.075 * hazeStrength;
                float fallbackOpacity = 1.0 - exp(-max(fallbackOpticalDepth, 0.0));
                float blueBias = saturate(worldPush.underwaterEffects.y);
                float3 farWaterBlue = lerp(float3(0.010, 0.035, 0.095),
                                           float3(0.008, 0.045, 0.145), blueBias);
                sky = waterColumnScatter + farWaterBlue * fallbackOpacity;
            }
            // Fog between here and the sky: a ray that misses runs through the whole air column,
            // so the sky it carries — sun and moon discs included, which is half of what makes
            // god rays read — arrives dimmed by the column's transmittance and lifted by its
            // in-scatter. The integration-distance clamp lives inside fogSegment; the SHaRC
            // propagation below sees the SAME dimmed sky the eye does, never the raw one.
            // The Nether's sky is its haze already.
            if (fogEnabled(worldPush) && worldPush.dimension != DIMENSION_NETHER && fogAppliesHere(medium)) {
                FogVolume skyFog = fogSegment(worldPush, ro, rd, 1.0e9, seed, mediaFull);
                // The cheap tier brings no in-scatter, because sunlight needs a shadow test. Skylight does not
                // here: this ray reached the sky, and what the fog scatters out of it, it scatters in from
                // the sky around it. Only the absorbed share is lost; darkening by the full extinction took
                // the skylight out of every shaded place as soon as fog was on.
                float skyKept = mediaFull ? skyFog.transmittance
                        : lerp(1.0, skyFog.transmittance, 1.0 - FOG_ALBEDO);
                sky = sky * skyKept + skyFog.scatter;
            }
            light.add(throughput * sky, path.lobe);
            // The sky lights the surfaces behind like any other, so the cache is told. Not of a sky with the
            // sun's or moon's disc in it, though: the entries have that light from NEE already, and the disc
            // would fill them with fireflies.
            if (path.updatesSharc && path.sunSampled) {
                sharcBringBack(worldPush, sharcState, sky, throughput);
            }
            break;
        }

        // Beer–Lambert: attenuate along the segment just travelled by the medium it lay inside. Applies
        // to every hit reached while inside a volume dielectric (its own exit face, or whatever content
        // lies within it), shifting the transmitted radiance with distance. Air's extinction is zero, so
        // the ordinary case costs one comparison.
        if (any(medium.current.extinction > 0.0)) {
            float3 mediumTransmittance = exp(-max(medium.current.extinction * max(payload.hitT, 0.0),
                    float3(0.0, 0.0, 0.0)));
            // Add only light that the current celestial source can actually provide. The factor is
            // bounded and blue-biased; because it is proportional to lightRadiance, this term fades
            // into darkness at night instead of creating the old glowing blue water.
            if (medium.current.water && cameraSubmerged()) {
                light.add(throughput * waterHazeScattering(rd, payload.hitT), path.lobe);
            }
            throughput *= mediumTransmittance;
        }

        // ---- Volumetric fog crossed on the way to this hit (see fog.slang).
        //
        // Same {scatter, transmittance} shape as the cloud block right below, deliberately applied
        // BEFORE it so ground fog dims the cloud's in-scatter like any other background. Fog lives
        // in the path integral, not at a display seam, which is what makes it show up in
        // reflections, refractions and the cave's dark in exactly the places the surface shadows
        // do — there is no second fog world to keep in sync.
        //
        // segmentKept: the share of the light behind it that this segment's fog and clouds let through. A
        // segment's own in-scatter must be weighted by everything the path travelled through BEFORE it, not
        // by the segment's own darkening; the emitter term below accumulates at shading time (the light
        // sample only exists then) and divides this share out again, so it never picks up this segment's T.
        float segmentKept = 1.0;
        if (fogEnabled(worldPush) && fogAppliesHere(medium)) {
            FogVolume segFog = fogSegment(worldPush, ro, rd, payload.hitT, seed, mediaFull);
            light.add(throughput * segFog.scatter, path.lobe);
            // The Nether's haze shines on the surface behind just as its sky does.
            if (path.updatesSharc && worldPush.dimension == DIMENSION_NETHER) {
                sharcBringBack(worldPush, sharcState, segFog.scatter, throughput);
            }
            throughput *= segFog.transmittance;
            segmentKept = segFog.transmittance;
        }

        // Cloud crossed on the way to this hit. The deck is a real volume in the world, so a ray that
        // ends on GEOMETRY can still pass through cloud before it gets there — looking down at the
        // ground from above the deck is exactly that case, and it is the one that was broken: clouds
        // were composited only in the miss shader, which a terrain hit never reaches, so the world
        // showed straight through them. Bounded by payload.hitT, so cloud in front of the surface is
        // drawn and cloud behind it is rejected.
        //
        // Expressed as the same in-scatter/transmittance pair the medium extinction above uses, because
        // it is the same kind of thing: a participating medium along this segment. Being in the path
        // integral rather than at a display seam is what makes it correct in reflections and
        // refractions too.
        // showCelestial marks the rays whose clouds are seen directly (camera + specular bounces),
        // so it selects the full march; diffuse continuations take the cheap one — see cloudSegment.
        CloudVolume segCloud = cloudSegment(worldPush, ro - worldPush.camOffset, rd,
                                            payload.hitT, cloudSkyAmbient(worldPush),
                                            cloudFullTier(worldPush, bounce == 0, mediaFull));
        light.add(throughput * segCloud.scatter, path.lobe);
        throughput *= segCloud.transmittance;
        segmentKept *= segCloud.transmittance;

        float3 n = payload.normal; // oriented toward the incoming ray by the closest-hit
        float3 hitPos = ro + rd * payload.hitT;
        // A hit hands the cone it was traced with back in the payload, so it need not be kept separately.
        float2 hitCone = unpackHalf2(payload.rayCone);
        float rayConeWidth = max(hitCone.x + hitCone.y * max(payload.hitT, 0.0), RAY_CONE_MIN_WIDTH);
        float rayConeSpread = hitCone.y;
        uint material = payloadMaterial();
        // Pass B treats every hit it sees as one indirect-depth step, regardless of material or selected
        // continuation lobe. Deliberately counted from the segment's first bounce: the first hit of either
        // queued split branch is still the primary-terminal shading point. Hits 0 and 1 retain SSS; RIS
        // remains active with its full configured candidate count at every hit. Pass A's primary/interface
        // prefix is outside this SSS quality budget.
        int hitDepth = bounce - path.firstBounce;

        // ---- Dielectric interface: water, stained glass, ice. ONE handler and one behaviour — every
        // dielectric is a volume. Fresnel from the relative index across the face, then reflect or
        // refract; no diffuse response and no sun NEE, because the surface is specular. Transmission
        // pushes or pops a participating medium, and the segment travelled inside it is attenuated by
        // that medium's extinction rather than by a tint multiply at the interface.
        //
        // Water is the only material that adds anything: the animated geometric wave (height-field
        // intersection + matching normal), and a medium marked for the caustic term. Which side of the
        // face we are on comes from the geometry (payloadDielectricEntering), so a stray or missing
        // face cannot desync the medium for the rest of the path.
        if (material == MATERIAL_WATER || material == MATERIAL_DIELECTRIC) {
            // No water stands inside a boat: the ray goes on as if it had met nothing.
            if (material == MATERIAL_WATER && path.freeLayers < MAX_FREE_LAYERS
                    && insideBoat(pc.worldPushAddr, hitPos)) {
                path.freeLayers = path.freeLayers + 1u;
                bounce--;
                ro = hitPos + rd * SURF_BIAS;
                rayCone = packHalf2(float2(rayConeWidth, rayConeSpread));
                continue;
            }
            // Whatever the eye looks through, it should see something behind it. The first two faces, one pane or
            // the surface of a pool, count as bounces like any other hit; further ones do not, or three windows in
            // a row and a stack of slime blocks were black. Neither do they for the light that falls on what is behind
            // them, or the shaded side of everything in a glass house was black.
            if (bounce >= min(2, bounceCap())
                    && path.freeLayers < (path.scatteredRough ? MAX_FREE_SCATTERED_LAYERS : MAX_FREE_LAYERS)) {
                path.freeLayers = path.freeLayers + 1u;
                bounce--;
            }
            // A dielectric has no local shading term. At the path cap its continuation cannot be traced,
            // so avoid computing an unused Fresnel choice, medium update, and roulette step.
            if (bounce >= bounceCap()) {
                break;
            }
            bool isWater = material == MATERIAL_WATER;
            bool entering = payloadDielectricEntering();
            float3 tint = payload.albedo;
            float transmission = clamp(payloadTransmission(), 0.0, 1.0);

            // Lift the (near-flat) rest-plane hit onto the wave height field before any Fresnel use →
            // real crests/troughs, glints, broken reflections, wobbling refraction. The wave domain is
            // world-stable: rebased hit XZ plus the pushed anchor (terrain origin mod 4096) survives
            // the per-move terrain rebase.
            float3 geometricNormal = n; // unrippled; ray origins offset along this
            bool waterWaves = waterWavesEnabled(); // animated geometric water waves
            WaterWaves waterSurf = flatWaterWaves(hitPos, payload.hitT, geometricNormal);
            if (isWater && waterWaves) {
                float waterFootprint = rayConeWidth / max(abs(dot(-rd, geometricNormal)), 0.2);
                waterSurf = evaluateWaterWaves(ro, rd, payload.hitT, geometricNormal,
                        worldPush.waterParams.w, worldPush.waterParams.w, waterFootprint,
                        payloadWaterRainExposed());
                n = waterSurf.normal;
                hitPos = waterSurf.position;
            }

            // The medium this face opens into, and the one it returns to on the way out — which is what
            // the stack remembers.
            Medium entered = makeDielectricMedium(isWater, max(payloadIor(), 1.0), tint, transmission);
            float etaI = medium.current.ior;
            float etaT = entering ? entered.ior : medium.outer.ior;

            float cosI = clamp(dot(-rd, n), 0.0, 1.0);
            float F = path.scatteredRough ? dielectricReflectance(isWater, entering, cosI, etaI, etaT)
                    : dielectricReflectanceBehind(isWater, entering, cosI, etaI, etaT);
            float3 transmittedDir = refract(rd, n, etaI / etaT);
            // The translucent terrain layer is recessed by TRANSLUCENT_INSET (RtTerrainMesher), so a
            // glass/ice face touching a slab or stair sits a hair behind that neighbour's surface. A full
            // SURF_BIAS would restart the transmitted ray past the neighbour and see through it. Water
            // comes from the fluid mesher, which applies no inset, so it takes the ordinary bias.
            float transmitBias = isWater ? SURF_BIAS : INSET_TRANSMIT_BIAS;

            bool chooseReflection = rndf(seed) < F || dot(transmittedDir, transmittedDir) <= 0.0;
            if (chooseReflection) {
                rd = waterMirror(rd, n, geometricNormal);
                ro = isWater && waterWaves
                        ? waterWaveContinueOrigin(waterSurf, rd, SURF_BIAS)
                        : offsetSurfaceOrigin(hitPos, geometricNormal, rd, SURF_BIAS);
            } else {
                rd = normalize(transmittedDir);
                ro = isWater && waterWaves
                        ? waterWaveContinueOrigin(waterSurf, rd, transmitBias)
                        : offsetSurfaceOrigin(hitPos, geometricNormal, rd, transmitBias);
                // Crossing into or out of the volume. Absorption is the medium's job from here, so the
                // tint is NOT also multiplied into the throughput — that would double-count it.
                if (entering) {
                    mediumPush(medium, entered);
                } else {
                    mediumPop(medium);
                }
                mediumWords = packMediumStack(medium);
            }
            // A dielectric interface IS the specular event for this path: from here on everything
            // belongs to the specular channel, and the next trace's hit distance is the specular hit
            // distance REBLUR wants (measured from the interface).
            if (path.lobe == LOBE_OPEN) {
                path.lobe = LOBE_SPECULAR;
                path.awaitsHitDistance = true;
            }
            // Scattered light stays scattered light on its way through a window or into a pool.
            if (!path.scatteredRough) {
                path.showCelestial = true;
            }
            // Shadow rays go straight through water and glass, so what the ray meets beyond them has been sampled by
            // the vertex before. What it meets by way of a reflection has not.
            if (chooseReflection) {
                path.emittersSampled = false;
                path.straight = false;
            }
            rayCone = packHalf2(float2(rayConeWidth, rayConeSpread));
            if (bounce >= rouletteStart() && !survivesRoulette(!path.scatteredRough, throughput, seed)) {
                break;
            }
            continue;
        }

        path.straight = false;

        // Particles (material == 2): camera-facing receiver billboard. The instance mask keeps particles
        // off secondary rays, so this only fires where the eye looks straight at them, through glass and water too;
        // they receive direct light and one diffuse path continuation into the scene, but never appear in
        // shadows/reflections/GI. A glowing particle's own light is seen by the eye only and lights nothing around it.
        if (material == MATERIAL_PARTICLE) {
            // Particles shade diffuse-only (no specular term exists for billboards), so an
            // unclassified path hitting one becomes a diffuse path here.
            if (path.lobe == LOBE_OPEN) {
                path.lobe = LOBE_DIFFUSE;
            }
            float3 albedo = payload.albedo;

            // Rain sheets are not opaque blue panels: alpha is stochastic coverage in any-hit,
            // and the accepted sample behaves like a thin refractive droplet. Add only a very faint,
            // mostly-neutral glint, bend the continuation ray slightly, and keep tracing the
            // background. The next iteration uses CULL_SECONDARY so the same camera-facing sheet
            // cannot be hit again.
            //
            // Snow never enters this branch: world.rchit gives a snowflake its own payload tag instead
            // of PAYLOAD_WEATHER, because a flake is a diffuse ice crystal and not a lens. It falls
            // through to the ordinary billboard shading below with its white albedo.
            if ((payload.flags & PAYLOAD_WEATHER) != 0u) {
                float coverage = saturate(payloadRoughness());
                // Ignore vanilla's blue weather tint: the sprite texture supplies coverage, not a
                // coloured material. Keep only a restrained near-white reflection so drops read as
                // clear water rather than opaque blue pixels; background transport stays refracted.
                float3 dropTint = float3(0.92, 0.96, 0.98);
                float weatherSheet = lerp(0.0025, 0.018, saturate(worldPush.sunDir.w));
                light.add(throughput * dropTint * weatherSheet * coverage, path.lobe);

                // Procedural micro-lens displacement; the irregular phase moves with world position
                // and the shared animation clock, avoiding the fixed blue streak look of vanilla
                // sheets. A thin-lens approximation of a water/glass droplet: surface curvature varies
                // across the streak, so the continuation ray bends and displaces the background.
                float3 dropPos = hitPos + worldPush.camOffset;
                float phaseX = dot(dropPos, float3(12.9898, 78.233, 37.719))
                        + worldPush.waterParams.w * 5.7;
                float phaseZ = dot(dropPos, float3(39.346, 11.135, 83.155))
                        - worldPush.waterParams.w * 4.3;
                float refractStrength = clamp(worldPush.rainEffects.z, 0.0, 2.0);
                float3 sheetNormal = normalize(n);
                float3 tangent = normalize(abs(sheetNormal.y) < 0.92
                        ? cross(sheetNormal, float3(0.0, 1.0, 0.0))
                        : cross(sheetNormal, float3(1.0, 0.0, 0.0)));
                float3 bitangent = normalize(cross(sheetNormal, tangent));
                float2 lensSlope = float2(sin(phaseX), cos(phaseZ))
                        * (0.16 * refractStrength * (0.45 + 0.55 * coverage));
                // Enter water (IOR 1.333), then leave through a slightly different curved normal. Two
                // Snell refractions create genuine direction-dependent lensing rather than just alpha.
                float3 entryNormal = normalize(sheetNormal + tangent * lensSlope.x + bitangent * lensSlope.y);
                if (dot(rd, entryNormal) > 0.0) entryNormal = -entryNormal;
                float3 insideDirection = refract(normalize(rd), entryNormal, 1.0 / 1.333);
                if (dot(insideDirection, insideDirection) < 1.0e-6) {
                    insideDirection = reflect(normalize(rd), entryNormal);
                }
                float3 exitNormal = normalize(-entryNormal + tangent * lensSlope.y * 0.35
                        - bitangent * lensSlope.x * 0.35);
                if (dot(insideDirection, exitNormal) > 0.0) exitNormal = -exitNormal;
                float3 refractedDirection = refract(insideDirection, exitNormal, 1.333);
                if (dot(refractedDirection, refractedDirection) < 1.0e-6) {
                    refractedDirection = reflect(insideDirection, exitNormal);
                }
                // A small macro displacement supplements Snell's law because the source is a thin
                // camera-facing vanilla billboard, not a closed spherical droplet.
                float bendX = sin(phaseX) * 0.026 * refractStrength * (0.45 + 0.55 * coverage);
                float bendZ = cos(phaseZ) * 0.026 * refractStrength * (0.45 + 0.55 * coverage);
                rd = normalize(refractedDirection + float3(bendX,
                        0.009 * refractStrength * sin(phaseX + phaseZ), bendZ));
                throughput *= 1.0 - 0.035 * coverage * saturate(refractStrength);
                ro = hitPos + rd * 0.035;
                rayCone = packHalf2(float2(rayConeWidth, rayConeSpread));
                path.showCelestial = false;
                continue;
            }

            float particleEmission = payloadEmission();
            if (particleEmission > 0.0) {
                light.add(throughput * albedo * particleEmission * max(worldPush.lightScales.y, 0.0), path.lobe);
                tellOwnLight(bounce, throughput * albedo * particleEmission * max(worldPush.lightScales.y, 0.0));
            }

            float3 lightDir = worldPush.lightDir.xyz;
            float lightHalfAngle = worldPush.lightDir.w;
            if (lightHalfAngle > 0.0) {
                lightDir = sampleSquare(lightDir, lightHalfAngle, seed);
            }
            // Billboards are effectively two-sided receivers. Bias from the side facing the light; shadow
            // rays exclude particles anyway, but this keeps the origin sane when the light is behind the
            // camera side. Same zero-radiance skip as the surface NEE below (Nether/End, or a fully
            // overcast sky with weather lighting on).
            bool particleCelestialLit = max(worldPush.lightRadiance.x,
                    max(worldPush.lightRadiance.y, worldPush.lightRadiance.z)) > 0.0;
            float signedNdl = dot(n, lightDir);
            float ndl = particleCelestialLit ? abs(signedNdl) : 0.0;
            if (ndl > 0.0) {
                float3 shadowOrigin = hitPos + (signedNdl >= 0.0 ? n : -n) * SURF_BIAS;
                float3 vis = frequentVisibility(shadowOrigin, lightDir, 10000.0).transmittance;
                if (max(vis.r, max(vis.g, vis.b)) > 0.0) {
                    // Particles are lit by the same sun as everything else, so they must dim under the
                    // same cloud. Do this only after scene visibility survives: an opaque house/wall has
                    // already removed the direct sun, and running the cloud attenuator on that fully
                    // blocked path is both wasted work and the overlap that made block shadows appear
                    // double-dark when ray-traced clouds were enabled.
                    vis *= cloudSunShadow(worldPush, hitPos - worldPush.camOffset, lightDir);
                    if (max(vis.r, max(vis.g, vis.b)) > 0.0) {
                        light.add(throughput * albedo * INV_PI * worldPush.lightRadiance.xyz * ndl * vis, path.lobe);
                    }
                }
            }

            // Same analytic held-item light as surfaces. Billboards are two-sided receivers; bias
            // the shadow origin toward the light's side, exactly like the celestial NEE above does.
            // Night vision's fill too, unweighted: vanilla particles take the lightmap floor with no per-face shade.
            if (worldPush.handLight.w > 0.0 || worldPush.lightning.w != 0.0 || worldPush.nightVision.w > 0.0) {
                float3 toHand = worldPush.handLight.xyz - hitPos;
                float3 handOrigin = hitPos + (dot(n, toHand) >= 0.0 ? n : -n) * SURF_BIAS;
                float3 particleSpecialIrr = handLightIrradiance(handOrigin, hitPos, n, true)
                        + lightningIrradiance(handOrigin, hitPos, n, true)
                        + max(worldPush.nightVision.xyz, float3(0.0, 0.0, 0.0));
                if (max(particleSpecialIrr.x, max(particleSpecialIrr.y, particleSpecialIrr.z)) > 0.0) {
                    light.add(throughput * albedo * INV_PI * particleSpecialIrr, path.lobe);
                }
            }

            float3 v = -rd;

            // RIS direct lighting from block emitters (lava, glowstone, torches, ...) — same reservoir
            // sampler as terrain/entities, but two-sided: a billboard has no back face, so light
            // striking either side of the quad should still land (matches the sun/moon NEE above).
            if (lampSamplingOn()) {
                bool shadeWithRestir = path.restirPending && restirOwner;
                bool skipSiblingRis = path.restirPending && !restirOwner;
                path.restirPending = false;
                if (!skipSiblingRis) {
                    uint freshCandidates = shadeWithRestir
                            ? min(worldPush.risCandidates, RESTIR_FRESH_CANDIDATES)
                            : worldPush.risCandidates;
                    Reservoir r = risInitial(hitPos, n, v, rd, albedo,
                            float3(0.0, 0.0, 0.0), 1.0, true, 0.0, 0.0, freshCandidates,
                            seed, proposalSeed);
                    if (shadeWithRestir) {
                        int2 previousPixel;
                        bool hasPreviousPixel = seenLastFrameAt(sampleIndex / samplesPerPixel(),
                                path.firstBounce > 0, hitPos, previousPixel);
                        r = restirSpatiotemporal(r, pix, DispatchRaysDimensions().xy,
                                hasPreviousPixel, previousPixel, hitPos, payload.motionPrev,
                                n, v, rd, albedo, float3(0.0, 0.0, 0.0),
                                1.0, true, 0.0, seed);
                    }
                    LampShot shot = aimLamp(r, hitPos, n, v, rd, albedo,
                            float3(0.0, 0.0, 0.0), 1.0, true, 0.0, 0.0, false);
                    // twoSided shading has no specular term — the whole estimate is diffuse.
                    light.add(throughput * traceLamp(shot, hitPos, n)
                            * (shadeWithRestir ? float(samplesPerPixel()) : 1.0), path.lobe);
                }
            }

            if (bounce >= bounceCap()) {
                break;
            }
            throughput *= albedo;
            ro = hitPos + n * SURF_BIAS;
            rd = cosineDir(n, seed);
            rayCone = packHalf2(float2(rayConeWidth, max(rayConeSpread, RAY_CONE_DIFFUSE_SPREAD)));
            path.showCelestial = false;
            path.sunSampled = true;
            path.emittersSampled = true;
            path.scatteredTwice = path.scatteredRough;
            path.scatteredRough = true;
            continue;
        }

        float3 albedo = payload.albedo;
        // What this surface's matt side makes of the light of sun, lamps and hand, free of the path's throughput. The
        // SHaRC update below wants it once more, after it has gone into the pixel's sums.
        float3 reflected = float3(0.0, 0.0, 0.0);
        // LabPBR SSS strength (0 when the material has none, or when the player turned SSS off:
        // payloadActiveSss returns a hard zero in that case, so every SSS term below — the RIS back
        // lobe and the explicit transmission pass — collapses without needing its own check).
        float sss = payloadActiveSss();
        float3 p = hitPos + n * SURF_BIAS;
        float3 v = -rd; // view direction (toward the camera / incoming ray)

        // Blue-noise dither for this vertex (see blueNoiseTexel in math.slang): xy is the BSDF
        // direction pair, zw the NEE light-position pair. Reading the tile costs one word and does not
        // touch the PCG stream, so with no tile published every call site below keeps its exact old
        // draw order — the tile-absent path stays bit-identical to the white-noise renderer.
        // The BSDF pair is read again further down: a word from the tile is cheaper than a value kept alive
        // across the shadow rays in between.
        bool blueNoiseOn = blueNoiseEnabled();
        uint blueNoiseSalt = uint(bounce) * 17u + sampleIndex * 131u;
        float4 blueNoise = blueNoiseTexel(pix, blueNoiseSalt);

        // Material split. Metals tint F0 by albedo and have no diffuse lobe; dielectrics use a fixed
        // 0.04 F0, sourced from the chit (LabPBR custom/metal F0, or the dielectric default it applies).
        float metal = clamp(payloadMetalness(), 0.0, 1.0);
        float rough = metallicShininessRoughness(clamp(payloadRoughness(), 0.0, 1.0), metal);
        // A path that has scattered already is too coarse for a sharp reflection: polished metal throws the sun at it
        // from one direction in a thousand, and what gets there is a bright spark now and then. Taken for a duller
        // surface, it sends the same light to many more paths.
        if (path.scatteredRough) {
            rough = max(rough, SCATTERED_MIN_ALPHA);
        }
        // Unresolvably tight lobes become exact delta mirrors; everything else keeps its authored value.
        // Snapping to 0 also propagates into the guide buffers, which is what tells RR to hold the
        // reflection sharp instead of accumulating it as a glossy lobe.
        bool exactSpecular = isDeltaAlpha(rough);
        rough = exactSpecular ? 0.0 : rough;
        float3 diffAlb = albedo * (1.0 - metal);
        float3 F0 = payload.f0;
        bool isMetal = metal > 0.5;

        // End portal night sky, glow ink, glow around a redstone torch: UNLIT. The radiance is purely its own emission
        // (albedo * emission, same term the emissive block below would add), and the path ends
        // right here — before NEE, hand light, RIS, the SHaRC cache query and the indirect bounce.
        // Without this, a torch placed near the portal showed up as a specular glint (F0) and a
        // diffuse wash over the starfield, and the bounce could even carry that light back into
        // the scene. The emitter gate mirrors the regular emission term below: a surface that RIS
        // samples as a light source is not double-counted on continuations RIS already covered.
        if ((payload.flags & PAYLOAD_UNLIT) != 0u) {
            // Emission has no lobe; REBLUR convention is to carry it in the diffuse signal.
            if (!(lampSamplingOn() && payloadEmitterInList() && path.emittersSampled)) {
                light.add(throughput * payloadEmittedLight(), path.lobe);
                tellOwnLight(bounce, throughput * payloadEmittedLight());
                if (path.updatesSharc) {
                    sharcBringBack(worldPush, sharcState, payloadEmittedLight(), throughput);
                }
            }
            break;
        }

        // ---- SHaRC: take the light of this surface from the cache (see sharc.slang).
        //
        // It has to come before any local term, because it holds them all. Only for surfaces with a diffuse side,
        // and never for the one that owes the ReSTIR estimate. A diffuse or rough lobe must have blurred the view
        // first: the cubes are too coarse to be seen directly, in a mirror or through water. After that it does not
        // matter how the path began. Close to the surface before, they are too coarse for a first blurring bounce as
        // well. In a room or a tunnel nearly every ray is that short, and behind a second one the difference is gone.
        // A path that updates the cache shades its first bounce in any case: what no camera ray reaches would else live
        // on what it once was.
        //
        // The fainter part of a split pixel may ask at every surface (see FAINT_SHARE), but the entry lacks what only the
        // eye sees, the fill light of night vision, and has a small glow such as a mob's eyes only as an average.
        bool blurred = path.scatteredRough
                && bounce >= max(int(worldPush.sharcParams2.x), path.updatesSharc ? 2 : 1)
                && (path.scatteredTwice || payload.hitT > worldPush.sharcParams.x * SHARC_NEAR);
        bool shines = payloadEmission() > 0.0 || (payload.flags & PAYLOAD_ADDED_LIGHT) != 0u;
        bool inEntry = !(path.showCelestial && worldPush.nightVision.w > 0.0)
                && (!shines || (lampSamplingOn() && payloadEmitterInList()));
        bool fainterPart = sampleIndex >= samplesPerPixel() && !path.updatesSharc && inEntry
                && !worldFeature(worldPush, FEATURE_PROBE_PANES_TWICE);
        if (sharcEnabled() && sharcReady(worldPush)
                && (blurred || fainterPart)
                && !exactSpecular
                && worldPush.sharcParams.y > 0.0
                && !path.restirPending) {
            gv_sharcDbg |= SHARC_DBG_QUERIED;
            float3 sharcCached;
            float sharcVisits;
            if (sharcQuery(worldPush, hitPos, n, sharcCached, sharcVisits)) {
                // Entries leave out the emission of listed emitters: RIS at the previous vertex already
                // sampled it for almost every ray that gets here. Add it back for the rest.
                if (!path.emittersSampled && lampSamplingOn() && payloadEmitterInList()) {
                    sharcCached += payloadEmittedLight();
                }
                float3 cachedLight = throughput * sharcCached * worldPush.sharcParams.y;
                float share = blurred ? 0.0 : luminance(cachedLight) * float(samplesPerPixel())
                        / max(luminance(light.diffuse + light.specular), 1.0e-20);
                float chance = share < FAINT_SHARE ? 0.0
                        : min(share, path.firstBounce > 1 ? rouletteChance(true, throughput) : 1.0);
                // No more of the cached light than can be taken back from what the pixel has already.
                float standIn = chance > 0.0 ? min(1.0, 1.0 / max(share * (1.0 / chance - 1.0), 1.0e-6)) : 1.0;
                if (rndf(seed) >= chance) {
                    sharcDebugHit(sharcVisits);
                    light.add(cachedLight * standIn, path.lobe);
                    // The surfaces before learn it too. This is how light spreads over any number of bounces.
                    if (path.updatesSharc) {
                        sharcBringBack(worldPush, sharcState, sharcCached, throughput);
                    }
                    break;
                }
                light.add(cachedLight * standIn * (1.0 - 1.0 / chance), path.lobe);
                throughput /= chance;
            }
        }

        // Emissive surfaces (lava, glowstone, torches, ...) add radiance directly, colored by albedo.
        // RIS emitter NEE: the direct-hit emission term is gated only for emitters RIS actually samples
        // (payload emitter-in-list bit) — and then only off continuation rays the previous vertex's RIS
        // already accounted for (emittersSampled: diffuse bounces, and specular ones off a rough lobe); the
        // primary ray, dielectric bounces and tight specular lobes still add it, since no emitter NEE
        // happened along those. Emitters NOT in the light buffer (sparse/sub-threshold footprints, entities) are
        // never NEE-sampled, so they always gather — bit-identical to the no-NEE path, no energy lost.
        // One gate drives both the RIS call below and the direct-hit emission suppression here. They must
        // agree: gateEmitter exists only because RIS already accounted for this emitter, so a bounce where
        // RIS is skipped must also gather emission directly or that light is lost outright.
        bool gateEmitter = lampSamplingOn() && payloadEmitterInList();
        if (shines && (!gateEmitter || !path.emittersSampled)) {
            float3 emissive = payloadEmittedLight();
            // Emission has no lobe; REBLUR convention is to carry it in the diffuse signal (a
            // specular bucket would mislead the hit-distance-driven specular filter).
            light.add(throughput * emissive, path.lobe);
            tellOwnLight(bounce, throughput * emissive);
        }

        // NEE: direct light from the dominant celestial body (sun by day, moon by night) — Lambert
        // diffuse + GGX specular, one shadow ray. Jitter the light direction within its square angular
        // extent (worldPush.lightDir.w half-angle) so the shadow ray samples the light's quad — soft penumbrae
        // over accumulation. The same sampled direction drives ndl, the shadow ray, and the specular
        // half-vector.
        //
        // The radiance itself already carries the weather attenuation and the dimension's celestial
        // state: Java writes a zeroed lightRadiance in the Nether and the End (neither has a sun or a
        // moon) and a rain/thunder-scaled one in the Overworld. celestialLit therefore skips the whole
        // NEE block — including its shadow ray — wherever the celestial light cannot contribute, which
        // is every pixel of every Nether and End frame.
        bool celestialLit = max(worldPush.lightRadiance.x,
                max(worldPush.lightRadiance.y, worldPush.lightRadiance.z)) > 0.0;
        float3 lightDir = worldPush.lightDir.xyz;
        float lightHalfAngle = worldPush.lightDir.w;
        if (lightHalfAngle > 0.0) {
            // Blue-noise pair when the tile is published: the shadow-ray direction is the first
            // stochastic event of the vertex and the one penumbrae are built from, so well-distributed
            // per-pixel samples dissolve the usual speckle in soft shadows.
            lightDir = blueNoiseOn
                    ? sampleSquare(lightDir, lightHalfAngle, blueNoise.z, blueNoise.w)
                    : sampleSquare(lightDir, lightHalfAngle, seed);
        }
        float activeSss = hitDepth <= MAX_SSS_INDIRECT_DEPTH ? sss : 0.0;
        // One-sided for mobs too, unlike their lamp light: the face itself shades a side turned away from the sun, and
        // a ray from there got through only beside an edge, as a line of bright pixels.
        float ndl = celestialLit ? dot(n, lightDir) : 0.0;
        // Sunlight on the back shows only through a leaf or another thin surface that lets some of it pass. It is
        // one side or the other, never both, so one ray serves: neighbouring leaves lit from either side then
        // trace together. The ray starts on the side the light falls on, so that the surface is not in its own way.
        bool fromBehind = ndl < 0.0;
        if (ndl > 0.0 || (fromBehind && activeSss > 0.0)) {
            float3 vis = sunOnSurface(hitPos, fromBehind ? -n : n, lightDir, path.scatteredRough,
                    medium.current.water, seed);
            if (max(vis.r, max(vis.g, vis.b)) > 0.0) {
                float3 arriving = worldPush.lightRadiance.xyz * abs(ndl) * vis;
                if (fromBehind) {
                    // Thin-surface SSS transmission. Light entering from the back face scatters through toward the
                    // viewer via a forward-biased HG phase (leaves/grass backlit by the sun glow when you look
                    // through them toward the light source). cosT = dot(lightDir, rd): rd tracks the ray toward
                    // the sun when the sun is behind the slab, giving cosT ≈ 1 → forward-scatter peak.
                    // Back-face transmission is a diffuse-scattering event.
                    float3 shining = diffAlb * activeSss * SSS_STRENGTH * arriving;
                    light.add(throughput * shining * hg(dot(lightDir, rd), SSS_G), path.lobe);
                    reflected += shining * SSS_MEAN;
                } else {
                    // Lambertian diffuse (f = albedo/PI) and Cook–Torrance specular kept as separate
                    // terms: an unclassified primary hit hands each to its own lobe's sum.
                    float3 brdfDiff = diffAlb * INV_PI;
                    float3 h = normalize(lightDir + v);
                    float ndh = max(0.0, dot(n, h));
                    float ndv = max(1.0e-4, dot(n, v));
                    float vdh = max(0.0, dot(v, h));
                    float glossy = exactSpecular ? 0.0 : sunGlossAlpha(worldPush, rough);
                    float D = ggxD(ndh, glossy);
                    float G = ggxG1(ndv, glossy) * ggxG1(ndl, glossy); // separable Smith masking
                    float3 F = fresnelSchlick(vdh, F0);
                    float3 brdfSpec = (D * G) * F / (4.0 * ndv * ndl); // Cook–Torrance specular
                    light.add(throughput * brdfDiff * arriving, throughput * brdfSpec * arriving, path.lobe);
                    reflected += (isMetal ? brdfDiff + brdfSpec : brdfDiff) * arriving;
                }
            }
        }

        // Analytic held-item light: direct NEE toward the luminous item in the player's hand
        // (WorldPush.handLight). Held items never enter the RIS emitter buffer, so without this
        // term their captured flame lights the scene through rare indirect bounce hits only —
        // a torch in hand would barely brighten the blocks in front of it. Lambertian only; the
        // flame itself still gathers as ordinary emissive geometry on direct hit. One-sided, like the
        // sunlight above. Night vision's fill light rides the same term, on surfaces a camera or mirror ray
        // reached only (see nightVisionIrradiance).
        float3 specialIrr = handLightIrradiance(p, hitPos, n, false) + lightningIrradiance(p, hitPos, n, false);
        reflected += diffAlb * INV_PI * specialIrr;
        if (path.showCelestial && worldPush.nightVision.w > 0.0) {
            specialIrr += nightVisionIrradiance(p, n, seed); // no light of this surface, so a cache entry leaves it out
        }
        if (max(specialIrr.x, max(specialIrr.y, specialIrr.z)) > 0.0) {
            light.add(throughput * diffAlb * INV_PI * specialIrr, path.lobe);
        }

        // Boats and minecarts have concave interior faces, where a single-sided cosine would be negative and
        // leave the interior black.
        bool twoSidedEmitter = payloadDynamicEntity();

        // Emitter direct lighting. In ReSTIR mode the owner sample shades the reused reservoir here and
        // sibling SPP samples omit this one receiver, so frame averaging contains the ReSTIR result rather
        // than silently blending it back toward RIS. OFF and deeper vertices execute the original RIS path.
        // Front lobe + SSS backlighting still share one shadow ray.
        if (lampSamplingOn()) {
            bool shadeWithRestir = path.restirPending && restirOwner;
            bool skipSiblingRis = path.restirPending && !restirOwner;
            path.restirPending = false;
            if (!skipSiblingRis) {
                uint freshCandidates = shadeWithRestir
                        ? min(worldPush.risCandidates, RESTIR_FRESH_CANDIDATES)
                        : worldPush.risCandidates;
                float spread = path.scatteredRough ? lampSpread(payload.hitT) : 0.0;
                Reservoir r = risInitial(hitPos, n, v, rd, diffAlb, F0, rough, twoSidedEmitter,
                        activeSss, spread, freshCandidates, seed, proposalSeed);
                if (shadeWithRestir) {
                    int2 previousPixel;
                    bool hasPreviousPixel = seenLastFrameAt(sampleIndex / samplesPerPixel(),
                            path.firstBounce > 0, hitPos, previousPixel);
                    r = restirSpatiotemporal(r, pix, DispatchRaysDimensions().xy,
                            hasPreviousPixel, previousPixel, hitPos, payload.motionPrev,
                            n, v, rd, diffAlb, F0, rough, twoSidedEmitter, activeSss, seed);
                }
                float estimatorScale = shadeWithRestir ? float(samplesPerPixel()) : 1.0;
                LampShot shot = aimLamp(r, hitPos, n, v, rd, diffAlb, F0, rough, twoSidedEmitter, activeSss,
                        spread, path.updatesSharc || (path.lobe == LOBE_OPEN && nrdEnabled()));
                // Fog in-scatter from the very light the reservoir is about to shade the surface with —
                // same sample, same estimator scale, no second light selection anywhere, which is
                // the whole trick that keeps cost flat at five hundred torches. The term fires its
                // own short shadow ray from the fog's quadrature point instead of reusing the
                // receiver's, so a wall between the flame and the MIDDLE of the segment cannot leak
                // the cone (fog.slang). Emission-family light rides the diffuse bucket, matching
                // the direct-hit emission convention above, and the pre-fog segment throughput
                // keeps it from eating this segment's own darkening twice.
                //
                // It comes before the surface's own ray because it needs the whole lamp; the surface only
                // needs the light and the point it already took from it. What the lamp would add to the surface
                // counts as gathered light, so the cone is judged against the lit pixel.
                if (fogEnabled(worldPush) && fogAppliesHere(medium) && mediaFull
                        && r.W > 0.0 && r.phat > 0.0) {
                    float3 fogSegThroughput = segmentKept > 0.0 ? throughput / segmentKept : float3(0.0, 0.0, 0.0);
                    float3 gathered = light.diffuse + light.specular + throughput * shot.light * estimatorScale;
                    light.add(fogEmitterScatter(worldPush, ro, rd, payload.hitT,
                            r.pos, r.lnrm, r.le, r.area, fogSegThroughput * estimatorScale,
                            luminance(gathered), seed), path.lobe);
                }
                // Not for a path that updates the cache, which learns the light of this surface as such.
                if (path.scatteredRough && !shadeWithRestir && !path.updatesSharc
                        && !worldFeature(worldPush, FEATURE_PROBE_EVERY_LAMP)) {
                    float chance = saturate(luminance(throughput * shot.light)
                            / max(FAINT_LAMP_SHARE * luminance(light.diffuse + light.specular), 1.0e-20));
                    shot.light = rndf(seed) < chance ? shot.light / chance : float3(0.0, 0.0, 0.0);
                }
                float3 lamp = traceLamp(shot, hitPos, n) * estimatorScale;
                float3 lampSpecular = lamp * shot.specularShare();
                light.add(throughput * (lamp - lampSpecular), throughput * lampSpecular, path.lobe);
                reflected += isMetal ? lamp : lamp - lampSpecular;
            }
        }

        // ---- SHaRC: tell the cache of this surface's light (see sharc.slang).
        //
        // Every surface with a diffuse side that an updating path shades counts a visit, not just the first few:
        // the queries look up those that no camera ray reaches.
        //
        // Terms that depend on how this path arrived stay out, or an entry would hold them whenever the
        // camera happened to look at the surface: the fog between the previous vertex and here, night
        // vision's fill, and a listed emitter's own emission, which RIS at the querying path's previous
        // vertex has already sampled. The earlier vertices do get that emission: it was only added at all
        // when no RIS had covered it.
        //
        // Nor may the entry hold a gloss as this path sees it. Down a tunnel toward a lamp, floor and walls shine at the
        // camera ten times brighter than to any other side, and as light for all sides that lit up the whole tunnel. The
        // gloss counts as a little more albedo instead, the mean over all sides. What polished metal shows the eye is a
        // mirror image and nothing else, so it does not count at all. Scattered paths take metal for dull, and come
        // to it from everywhere, which makes the mean by itself.
        bool glossInAlbedo = false;
        if (path.updatesSharc && !(exactSpecular || (isMetal && !path.scatteredRough))) {
            float3 matt = max(diffAlb, 0.001);
            float3 gloss = isMetal ? float3(0.0, 0.0, 0.0)
                                   : meanSpecularAlbedo(F0, max(rough, SCATTERED_MIN_ALPHA));
            float3 gain = (matt + gloss) / matt;
            float3 ownLight = reflected * gain;
            if (shines && !gateEmitter) {
                ownLight += payloadEmittedLight();
            }
            float3 outgoing = ownLight;
            if (shines && gateEmitter && !path.emittersSampled) {
                outgoing += payloadEmittedLight();
            }
            sharcBringBack(worldPush, sharcState, outgoing, throughput);
            // The path ends at its last bounce: a visit there would say that nothing lies beyond.
            if (bounce < bounceCap()) {
                glossInAlbedo = sharcVisit(worldPush, sharcState, hitPos, n, ownLight, throughput / gain, pcg(seed))
                        && !isMetal;
            }
        }

        // Preserve all local lighting at the terminal hit, but do not sample a continuation that the
        // bounce loop cannot trace.
        if (bounce >= bounceCap()) {
            break;
        }

        // Indirect continuation: importance-sample the diffuse OR the GGX specular lobe, chosen by their
        // relative reflectance.
        float ps = exactSpecular && luminance(diffAlb) <= 1.0e-6
                       ? 1.0
                       : clamp(luminance(F0) / (luminance(F0) + luminance(diffAlb) + 1.0e-4), 0.1, 0.9);
        blueNoiseOn = blueNoiseEnabled();
        blueNoise = blueNoiseTexel(pix, blueNoiseSalt);
        if (rndf(seed) < ps) {
            if (glossInAlbedo) {
                sharcForgetLast(sharcState); // the entry has the light of this lobe already
            }
            float3 l;
            if (exactSpecular) {
                // Authored zero is a delta distribution, not a narrow finite GGX lobe. This avoids the
                // degenerate VNDF at alpha=0 and preserves a genuinely sharp reflection without a floor.
                l = reflect(rd, n);
                throughput *= fresnelSchlick(clamp(dot(n, v), 0.0, 1.0), F0) / ps;
            } else {
                float3 h = blueNoiseOn
                        ? sampleGGXVNDF(n, v, rough, blueNoise.x, blueNoise.y)
                        : sampleGGXVNDF(n, v, rough, seed);
                l = reflect(rd, h); // rd = -v: reflect the incoming ray about the microfacet normal
                float ndl2 = dot(n, l);
                if (ndl2 <= 0.0) {
                    break; // microfacet reflects below the surface: terminate this path
                }
                // VNDF + separable Smith ⇒ weight = F · G2/G1(v) = F · G1(l); divide by the lobe pdf ps.
                float3 F = fresnelSchlick(max(0.0, dot(v, h)), F0);
                throughput *= F * ggxG1(ndl2, rough) / ps;
                rayConeSpread = max(rayConeSpread, rough * RAY_CONE_GLOSSY_SPREAD_SCALE);
            }
            ro = p;
            rd = l;
            path.showCelestial = true;
            // Whether the shadow rays above carried this lobe's lights: a tighter lobe leaves its lamps to the ray, and
            // shows the disc of the sun. RIS never does on entities: their two-sided estimate is diffuse only
            // (see evalSampleContribSplit).
            bool lightsSampled = rough >= EMITTER_NEE_MIN_ALPHA;
            path.emittersSampled = lightsSampled && !twoSidedEmitter;
            if (lightsSampled) {
                path.sunSampled = true;
            }
            if (rough > MIRROR_MEDIA_MAX_ALPHA) {
                path.scatteredTwice = path.scatteredRough;
                path.scatteredRough = true; // a lobe this wide blurs the sky's detail away (see fullMedia)
            }
            // First-bounce decomposition: the lobe chosen at the unclassified primary hit decides the
            // sum everything from here on belongs to, and the next trace's hit distance is that
            // lobe's hit distance for REBLUR. Deeper bounces keep the lobe they inherited.
            if (path.lobe == LOBE_OPEN) {
                path.lobe = LOBE_SPECULAR;
                path.awaitsHitDistance = true;
            }
        } else {
            throughput *= diffAlb / (1.0 - ps);
            ro = p;
            rd = blueNoiseOn ? cosineDir(n, blueNoise.x, blueNoise.y)
                             : cosineDir(n, seed);
            rayConeSpread = max(rayConeSpread, RAY_CONE_DIFFUSE_SPREAD);
            path.showCelestial = false;
            path.sunSampled = true;
            path.emittersSampled = true;
            path.scatteredTwice = path.scatteredRough;
            path.scatteredRough = true;
            if (path.lobe == LOBE_OPEN) {
                path.lobe = LOBE_DIFFUSE;
                path.awaitsHitDistance = true;
            }
        }
        rayCone = packHalf2(float2(rayConeWidth, rayConeSpread));

        if (bounce >= rouletteStart()
                && !survivesRoulette(exactSpecular && !path.scatteredRough, throughput, seed)) {
            break;
        }
    }
}

[shader("raygeneration")]
void main() {
    uint2 dispatchIndex = DispatchRaysIndex().xy;
    uint2 dimensions = DispatchRaysDimensions().xy;
    uint pixelIndex = dispatchIndex.y * dimensions.x + dispatchIndex.x;
    if (restirEnabled()) {
        // Every pixel owns exactly one record. Invalidate first so sky, a terminal dielectric, a debug
        // frame, or a frame with no emitters cannot leave stale current-buffer history behind.
        restirInvalidate(pixelIndex);
    }
    if (debugViewId(pc.debugViewPacked) != 0u && debugViewId(pc.debugViewPacked) != SHARC_DEBUG_VIEW_ID) {
        return; // pass A owns guide visualization output
    }
    // SHaRC debug view state, aggregated over every sample and split leaf this pixel traced.
    gv_sharcDbg = 0u;
    if (builtInDenoiser()) {
        gNrdDiff[dispatchIndex] = float4(0.0, 0.0, 0.0, 0.0); // see tellOwnLight
    }
    PixelLight light;
    light.diffuse = float3(0.0, 0.0, 0.0);
    light.specular = float3(0.0, 0.0, 0.0);
    light.hitDistances = 0u;
    // One counter for segments and samples alike: it lives across every trace of the pixel, and which record of the queue
    // a path begins with is looked up from it each time.
    for (uint sampleIndex = 0u; sampleIndex < MAX_PATH_SEGMENTS * samplesPerPixel(); ++sampleIndex) {
        if (sampleIndex == samplesPerPixel() && !pixelIsSplit()) {
            break;
        }
        tracePath(sampleIndex, light);
    }
    int2 pix = int2(DispatchRaysIndex().xy);
    uint spp = samplesPerPixel();
    float3 radiance = (light.diffuse + light.specular) / float(spp);

    // Sanitize the combined radiance every downstream consumer reads. A single non-finite sample
    // (a 0/0 or inf-inf from some BSDF corner surviving the walk) would be written into outImage
    // and from there straight into DLSS-RR's or SVGF's history, where it survives every temporal
    // blend and then spreads through the spatial kernels — one bad pixel becomes a persistent
    // bright smudge. The NRD branch below scrubs its own lobe images; this is the same guard for
    // the combined image. The FP16 bound also matters for RR specifically: outImage is the raw
    // R16G16B16A16 colour input, and anything above 65504 stores as Inf in that texture.
    // isnan/isinf rather than a bare clamp: clamp() propagates NaN on most implementations.
    if (any(isnan(radiance)) || any(isinf(radiance))) {
        radiance = float3(0.0, 0.0, 0.0);
    }
    radiance = clamp(radiance, 0.0, 65504.0);

    // Firefly clamp for the raw (undenoised) view only — see UNDENOISED_FIREFLY_MAX_LUMINANCE. Scaling
    // the whole colour by the luminance ratio preserves hue and saturation, so a clamped highlight
    // desaturates toward nothing rather than shifting colour.
    if (!denoiserEnabled()) {
        float lum = luminance(radiance);
        if (lum > UNDENOISED_FIREFLY_MAX_LUMINANCE) {
            radiance *= UNDENOISED_FIREFLY_MAX_LUMINANCE / lum;
        }
    }

    // SHaRC cache debug view: green = a query hit (brightness tracks the entry's sample count, so
    // the cache is seen warming up), red = a query missed (cold cell / rejected entry), dark grey =
    // no query reached (path ended before the start bounce, specular, sky, or SHaRC off). This is
    // the first-class replacement for the temporary red/green overlay used to diagnose the cache.
    if (debugViewId(pc.debugViewPacked) == SHARC_DEBUG_VIEW_ID) {
        float3 sharcDbg;
        if ((gv_sharcDbg & SHARC_DBG_HIT) != 0u) {
            float warm = clamp(float(gv_sharcDbg & SHARC_DBG_COUNT_MASK) / 64.0, 0.0, 1.0);
            sharcDbg = lerp(float3(0.05, 0.30, 0.05), float3(0.10, 1.00, 0.10), warm);
        } else if ((gv_sharcDbg & SHARC_DBG_QUERIED) != 0u) {
            sharcDbg = float3(0.55, 0.04, 0.04);
        } else {
            sharcDbg = float3(0.12, 0.12, 0.14);
        }
        radiance = sharcDbg;
    }
    outImage[pix] = float4(radiance, 1.0);

    if (nrdEnabled()) {
        // ---- REBLUR front-end pack. Mirrors REBLUR_FrontEnd_PackRadianceAndNormHitDist: DEMODULATED
        // YCoCg radiance clamped to the FP16 range, plus the normalized hit distance. Invalid
        // (NaN/Inf) samples become black with "no data" rather than poisoning the denoiser's history.
        // The undenoised firefly clamp above deliberately does NOT apply here — REBLUR's own
        // anti-firefly pass owns that job on the denoised path, and clamping twice would darken it.
        float3 diffRad = light.diffuse / float(spp);
        float3 specRad = light.specular / float(spp);
        if (any(isnan(diffRad)) || any(isinf(diffRad))) {
            diffRad = float3(0.0, 0.0, 0.0);
        }
        if (any(isnan(specRad)) || any(isinf(specRad))) {
            specRad = float3(0.0, 0.0, 0.0);
        }
        diffRad = clamp(diffRad, 0.0, 65504.0);
        specRad = clamp(specRad, 0.0, 65504.0);

        // ---- Relative firefly bound on the per-lobe signals.
        //
        // These used to be handed to REBLUR unclamped, on the assumption that its own anti-firefly
        // pass owns the job. It does not catch this case: a low-pdf sample in shadow is a ~100x
        // outlier against a surface level of ~0.05, and REBLUR's suppressor works against a local
        // mean it forms AFTER accumulation, by which point the spike has already been averaged in
        // and spread. The result is bright specks in shadow that appear with NRD exactly as they do
        // with the built-in denoiser, because the cause is upstream of both.
        //
        // The bound is relative to this pixel's own combined radiance, so it scales with the local
        // light level: a real highlight in a bright area keeps its energy, while a lone spike over a
        // dark surface is cut to a multiple of what that surface is actually receiving.
        {
            float localLevel = luminance(radiance) + NRD_FIREFLY_FLOOR;
            float maxLobe = localLevel * NRD_FIREFLY_RELATIVE_MAX;
            float diffLum = luminance(diffRad);
            if (diffLum > maxLobe) {
                diffRad *= maxLobe / diffLum;
            }
            float specLum = luminance(specRad);
            if (specLum > maxLobe) {
                specRad *= maxLobe / specLum;
            }
        }

        // Material demodulation (NRD_MaterialFactors). NRD wants radiance with the surface material
        // divided out, so its spatial kernels never average across albedo/texture detail; the
        // combine pass multiplies the same factors back after denoising. Both sides read the factors
        // from the SAME guide textures, so the round trip is exact — see nrdMaterialFactors.
        float3 albedoGuide = gAlbedo[pix].rgb;
        float3 specAlbedoGuide = gSpecAlbedo[pix].rgb;
        float rough = clamp(gNormal[pix].w, 0.0, 1.0);
        float3 diffFactor;
        float3 specFactor;
        nrdMaterialFactors(albedoGuide, specAlbedoGuide, rough, diffFactor, specFactor);
        diffRad /= diffFactor;
        specRad /= specFactor;
        // The division can push a bright sample past FP16; re-clamp so the stored signal is always
        // representable (an Inf here would spread through REBLUR's history).
        diffRad = clamp(diffRad, 0.0, 65504.0);
        specRad = clamp(specRad, 0.0, 65504.0);

        // viewZ was written at the primary hit by Pass A (sky = 1e6 = INF for NRD).
        float viewZ = gViewZ[pix];
        float2 hitDistances = unpackHalf2(light.hitDistances);
        float normHitDiff = hitDistances.x > 0.0 ? nrdNormHitDist(hitDistances.x, viewZ, rough) : 0.0;
        float normHitSpec = hitDistances.y > 0.0 ? nrdNormHitDist(hitDistances.y, viewZ, rough) : 0.0;
        gNrdDiff[pix] = float4(nrdLinearToYCoCg(diffRad), normHitDiff);
        gNrdSpec[pix] = float4(nrdLinearToYCoCg(specRad), normHitSpec);
    }
}
