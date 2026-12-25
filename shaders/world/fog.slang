// Volumetric fog: a participating-air term integrated over each path SEGMENT, lit by the
// celestial body and — through the caller's emitter samples — by the block lights themselves.
// The entire medium is the four lanes of worldPush.fogParams: no density grid, no per-light
// splatting, no CPU upload.
//
// WHY THE SEGMENT AND NOT A VOXEL GRID. A fog volume stored in world space answers "what does
// the camera ray see" and nothing else: reflections, refractions and indirect bounces either
// miss the fog entirely or need the same march re-run per ray, and light injected into voxels
// rescales the frame cost with the light count. Inside the path integral, fog is a property of
// the ray's travel between two hits, so every ray kind gets it from one code path.
//
// WHERE THE SUN REACHES is the expensive question, and it is the same one for every path: the
// sun map (sunmap.slang) answers it from rays traced through the real BVH at the start of this very
// frame. There is deliberately no other leak prevention (no sealed-room detection, no heightmap of
// sky): cave air, the far side of a mountain and the shade of a cloud get no sunlight because no
// sunray got there. A lamp's cone has its own shadow ray, blocked by the same geometry that blocks
// the lamp's light on the receiver.
//
// QUALITY TIERS. The full tier (rays the player looks along: camera and specular bounces, i.e.
// showCelestial) marches through the sun map in FOG_SUN_STEPS steps and, at emitter-shaded
// receivers, pays one short ray for the fog's own view of the winning light. The cheap tier (diffuse
// continuations) keeps only the Beer-Lambert darkening and NO in-scatter: the little light that the air
// between two bounces adds is not worth its lookups.
//
// Like clouds.slang this module takes the WorldPush explicitly at every entry point. Unlike
// clouds.slang it is imported by the raygen passes only (never by world.rmiss — the sky/miss
// shading composites fog in the RAYGEN's miss branch instead), so it may import world_core
// (VisibilityResult), trace, medium and clouds freely — Slang imports are not transitive for
// name lookup, so the visibility result type must be imported where it is spelled.

import world_common;
import world_core;
import math;
import trace;
import medium;
import clouds;
import sunmap;

// ---- Tuning. Sliders ride worldPush.fogParams: x = density fraction, y = HG anisotropy,
// z = integration distance (blocks), w = height falloff scale (blocks; 0 = uniform).

// Per-block scattering cross-section at density slider 1. Fog is defined by its SCATTERING;
// extinction (the darkening) is derived from it via the albedo, so one slider tunes the look
// without letting brightness and visibility drift apart. At 0.012 a 100-block view transmits
// exp(-1.2 * 0.95) ~= 32% — strong but not milk.
public static const float FOG_SIGMA_MAX = 0.012;
// Scattering albedo: real fog scatters far more than it absorbs; absorption stays a small
// fraction so dense fog dims without going soot-black.
public static const float FOG_ALBEDO = 0.95;
public static const float FOG_EXTINCTION_SCALE = 1.0 / FOG_ALBEDO;
// Neutral cool-white scatter colour (Mie scattering of water fog is nearly hueless; the faint
// blue is the same Rayleigh bias vanilla's own fog renders).
public static const float3 FOG_TINT = float3(0.84, 0.90, 1.0);
// Fallback integration distance if the push lane is left zero.
public static const float FOG_DEFAULT_FAR = 160.0;
// World Y the fog density plateaus AT when the height profile is on: everything below stays at
// full slider density, everything above decays exp(-dy / H). Pools mist into valleys and lets
// mountain tops and flight clear it, with no occlusion structure to maintain.
public static const float FOG_HEIGHT_BASE_Y = 90.0;
// Steps of a segment lit by the sun map, one lookup each. More of them would only make thin shafts a little
// less grainy: 16 leave a tenth less noise than 8.
public static const int   FOG_SUN_STEPS = 8;
// Quadrature steps of the cheap tier under a height profile. Uniform fog needs no steps at all: closed form.
public static const int   FOG_PROFILE_STEPS_CHEAP = 2;
// Hue-preserving firefly ceiling for the emitter term, matching the reservoir shading budget.
public static const float FOG_MAX_SCATTER_LUMINANCE = 16.0;
// Share of the pixel's light a lamp's fog cone has to add before its shadow ray is always fired (see
// fogEmitterScatter).
public static const float FOG_LAMP_MIN_SHARE = 0.02;
// Weather coupling. Rain is the one weather the fog cannot learn from geometry — the sky's
// overcast is resolved on the CPU — so it rides worldPush.weather, the same single-source lane
// the cloud rework established ("a storm is a STATE, not an occlusion lottery"), behind the
// same feature flag the sky gates on. Rain thickens the medium (wet air holds more of it, and
// one coefficient keeps darkening and glow in lockstep); and because the weather already erases
// the sun disc for the downpour, the celestial shafts dim by the same lane rather than draw
// god rays punching full-bright through rain the sky says is closed.
public static const float FOG_RAIN_DENSITY_GAIN = 1.0;
public static const float FOG_RAIN_SUN_DIM = 0.75;
// How far a full thunderstorm desaturates the scattered air toward its own luminance. This is the
// shared STORM_GREY_MIX from world_common, which world.rmiss also applies to the sky itself, so shafts,
// horizon and ambient fill read as one closed grey lid instead of a blue sky with grey clouds in it.
public static const float FOG_STORM_GREY = STORM_GREY_MIX;

public float fogRain(WorldPush push) {
    return worldFeature(push, FEATURE_WEATHER_LIGHTING) ? saturate(push.weather.x) : 0.0;
}

// Rain closes the sky: its disc is gone (world.rmiss), and the light it still sends comes from the brighter part of
// the clouds. A wet floor showed the sun as a white spot all the same. Its highlight widens to that part of the sky.
static const float OVERCAST_SUN_ALPHA = 0.5;

public float sunGlossAlpha(WorldPush push, float alpha) {
    return lerp(alpha, max(alpha, OVERCAST_SUN_ALPHA), fogRain(push));
}

// Biome/weather tint: xyz is vanilla's own FOG_COLOR camera attribute, resolved by the game at
// the camera — biome blend, weather, dimension, all composed by the attribute system this
// renderer already trusts for the sun angle and the cloud colour. w is the player's blend
// strength, so "off" is a constant lerp, not a special case. Both scatter sites (celestial and
// emitter) read it through this one function: a shaft and a torch cone can never disagree about
// what colour the air is, because they ask the same question the same way.
public float3 fogTintNow(WorldPush push) {
    float3 tint = lerp(FOG_TINT, push.fogTint.xyz, saturate(push.fogTint.w));
    // Storm greying. Weather.x is rain, weather.y thunder; their maximum is how "closed" the sky is,
    // smoothstepped so light rain keeps its colour and a real thunderstorm goes neutral. Gated on the
    // same weather-lighting feature the sky uses, so turning weather lighting off restores the tint too.
    float storm = worldFeature(push, FEATURE_WEATHER_LIGHTING)
            ? saturate(max(push.weather.x, push.weather.y)) : 0.0;
    storm = storm * storm * (3.0 - 2.0 * storm);
    float stormLuminance = dot(tint, float3(0.2126, 0.7152, 0.0722));
    return lerp(tint, float3(stormLuminance) * float3(0.93, 0.96, 1.0), FOG_STORM_GREY * storm);
}

public struct FogVolume {
    public float3 scatter;       // premultiplied in-scattered radiance along the segment
    public float transmittance;  // what the segment's background keeps
};

public bool fogEnabled(WorldPush push) {
    return push.fogParams.x > 0.0;
}

// Fog is the AIR medium. A segment that lies inside water or a volume dielectric already carries
// that medium's own extinction (the Beer-Lambert block in world.rgen applies it to the path);
// stacking the air fog on top of it would attenuate the same stretch twice and re-brighten it
// with sunlight the water has already absorbed. Air segments have zero medium extinction, so
// this is one max() against zero on the ordinary path.
public bool fogAppliesHere(MediumStack stack) {
    return max(stack.current.extinction.x, max(stack.current.extinction.y,
            stack.current.extinction.z)) <= 0.0;
}

public float fogFarBlocks(WorldPush push) {
    return push.fogParams.z > 0.0 ? push.fogParams.z : FOG_DEFAULT_FAR;
}

// Density profile multiplier in [0,1]. `yBlock` is the block-space height the path shaders
// already use; the terrain origin from sharcGridOrigin turns it into world Y even when the SHaRC
// cache itself is off (its lanes are pushed unconditionally).
public float fogHeightFactor(WorldPush push, float yBlock) {
    float H = push.fogParams.w;
    if (H <= 0.0) {
        return 1.0;
    }
    float yWorld = yBlock + float(push.sharcGridOrigin.y);
    return exp(-max(0.0, yWorld - FOG_HEIGHT_BASE_Y) / H);
}

// One segment marched front to back, each step lit by what the sun map says about a random point in it.
FogVolume fogSunlit(WorldPush push, float3 originBlock, float3 dir, float d, float sigmaS, inout uint seed) {
    FogVolume v;
    v.transmittance = 1.0;
    float3 lit = float3(0.0, 0.0, 0.0);
    SunMapPath path = sunMapPath(push, originBlock, dir);
    float stepLen = d / float(FOG_SUN_STEPS);
    float tau = sigmaS * FOG_EXTINCTION_SCALE * stepLen;
    float along = rndf(seed);
    float2 across = float2(rndf(seed), rndf(seed));
    for (int i = 0; i < FOG_SUN_STEPS; i++) {
        float dens = fogHeightFactor(push, originBlock.y + dir.y * (float(i) + 0.5) * stepLen);
        float kept = v.transmittance * exp(-tau * dens);
        lit += (v.transmittance - kept) * path.at(push, (float(i) + along) * stepLen, across);
        v.transmittance = kept;
        across = frac(across + float2(0.7548777, 0.5698403)); // spreads the picks evenly over the texels
    }
    v.scatter = fogSunColor(push, dir) * (FOG_ALBEDO * lit);
    return v;
}

// How much of the light that arrives at an angle of `cosT` to the view goes to the eye: a lobe towards the light, or
// away from it when the slider is below zero. The other half of the directions gets what lies at right angles, which
// stands in for the light that is scattered more than once.
float fogPhase(WorldPush push, float cosT) {
    float g = push.fogParams.y;
    return hg(saturate(g < 0.0 ? -cosT : cosT), abs(g));
}

// The light the fog scatters along `dir` per unit it scatters at all, where the sun reaches it.
//
// Storm is a STATE: the weather lane that erases the sun disc also dims the shafts, so the fog never argues
// with the sky about whether the sun is out. Geometry stays the only occlusion authority for clear-weather
// clouds and mountains.
//
// Forward peak toward the sun, same convention as the SSS term: the ray direction and the light direction align
// when the eye looks INTO the light, and the shafts open up there.
float3 fogSunColor(WorldPush push, float3 dir) {
    float phase = fogPhase(push, dot(dir, push.lightDir.xyz));
    return fogTintNow(push) * phase * push.lightRadiance.xyz * (1.0 - FOG_RAIN_SUN_DIM * fogRain(push));
}

// The Nether has no sun for its fog to scatter, and vanilla's fog there is not lit by anything: from
// NETHER_HAZE_START blocks on it hides the terrain behind the biome's colour. The air glows by itself, so no ray has
// to ask what reaches it, and every kind of path gets the same haze. Only the blocks between the eye and the start of a
// ray it looks along have used up the clear ones (`before`), or the haze would begin anew behind every pane of glass.
static const float NETHER_HAZE_START = 10.0;

FogVolume netherHaze(WorldPush push, float3 dir, float distance, float before) {
    FogVolume v;
    v.transmittance = exp(-push.dimensionSky.w * max(0.0, distance - max(0.0, NETHER_HAZE_START - before)));
    v.scatter = netherAir(push, dir) * (1.0 - v.transmittance);
    return v;
}

// ---- Celestial in-scatter over one segment.
//
// Returns the same {scatter, transmittance} pair the cloud block composites with, and is applied
// the same way: scatter at the segment's entry throughput, then the transmittance darkens
// whatever the path finds further on. Origin is block-space (the space hitPos/ro live in).
//
// On the full tier fogSunlit does all of this with the sun map. Sunlight is scattered in ONLY there: in-scatter
// is useless without its occlusion test. A cheap-tier segment that scattered the unshadowed sun would paint full
// daylight into cave air the primary ray correctly found dark, every diffuse bounce adding the entire celestial
// column. The cheap tier is therefore pure Beer-Lambert darkening, as the QUALITY TIERS header promises, and its
// scatter stays 0. In uniform fog that is a closed form; a height profile takes a few midpoint steps.
public FogVolume fogSegment(WorldPush push, float3 originBlock, float3 dir, float maxDistance,
                            inout uint seed, bool highQuality) {
    if (push.dimension == DIMENSION_NETHER) {
        return netherHaze(push, dir, maxDistance, highQuality ? length(originBlock - push.camOffset) : 0.0);
    }
    FogVolume v;
    v.scatter = float3(0.0, 0.0, 0.0);
    v.transmittance = 1.0;
    float sigmaS = push.fogParams.x * FOG_SIGMA_MAX;
    sigmaS *= 1.0 + FOG_RAIN_DENSITY_GAIN * fogRain(push);
    float d = min(maxDistance, fogFarBlocks(push));
    float3 sun = push.lightRadiance.xyz;
    // Degenerate segment, fog off, or no celestial light to scatter (the End pushes a zeroed
    // lightRadiance, so the whole term folds to this comparison there — the same gate that
    // skips the sun NEE, kept deliberately so fog and sunlight can never disagree).
    if (sigmaS <= 0.0 || d <= 0.0 || max(sun.x, max(sun.y, sun.z)) <= 0.0) {
        return v;
    }
    if (highQuality && sunMapActive(push)) {
        return fogSunlit(push, originBlock, dir, d, sigmaS, seed);
    }
    float fogBlocks = d; // the segment's length in fog of full density
    if (push.fogParams.w > 0.0) {
        float stepLen = d / float(FOG_PROFILE_STEPS_CHEAP);
        fogBlocks = 0.0;
        for (int i = 0; i < FOG_PROFILE_STEPS_CHEAP; i++) {
            fogBlocks += stepLen * fogHeightFactor(push, originBlock.y + dir.y * (float(i) + 0.5) * stepLen);
        }
    }
    v.transmittance = exp(-sigmaS * FOG_EXTINCTION_SCALE * fogBlocks);
    return v;
}

// ---- Emitter in-scatter over one segment, sampled from the caller's already-chosen light.
//
// The caller hands over the SAME reservoir winner its surface shading uses (position, normal,
// radiance, area), so the fog never re-runs light selection: with five hundred torches lit, the
// cost per segment is still one quadrature and one short shadow ray, whatever the light count —
// the RIS reservoir already shrank "all lights" to "the one that matters here".
//
// The visibility test is fired from the FOG's sample point, not from the receiver: a wall
// between the flame and the middle of the segment has to block the cone even when the far end
// sees the light, and vice versa. That single choice is what removes the whole leak family.
//
// Most of these cones are far too faint to see next to the surface behind them, yet each costs a ray. So
// the ray is fired in proportion to what it can still matter: `pathLuminance` is what the pixel has gathered
// so far, and a cone that would add less than FOG_LAMP_MIN_SHARE of that is traced with a matching
// probability and scaled up when it is. The average is unchanged, and one sample never adds more than that
// share. `weight` is the path's throughput at the segment's start; the result already contains it.
public float3 fogEmitterScatter(WorldPush push, float3 originBlock, float3 dir, float segLen,
                                float3 lightPos, float3 lightNormal, float3 le, float area,
                                float3 weight, float pathLuminance, inout uint seed) {
    float sigmaS = push.fogParams.x * FOG_SIGMA_MAX;
    // Same rain gain as the celestial term: the cone travels through the thickened wet medium,
    // so its self-absorption and its visible reach change together — one coefficient, no
    // second knob for Java and the shader to disagree about.
    sigmaS *= 1.0 + FOG_RAIN_DENSITY_GAIN * fogRain(push);
    float d = min(segLen, fogFarBlocks(push));
    if (sigmaS <= 0.0 || d <= 0.0 || max(le.x, max(le.y, le.z)) <= 0.0) {
        return float3(0.0, 0.0, 0.0);
    }
    // Quadrature point: where the segment passes closest to the light, clamped onto the segment.
    float s = clamp(dot(lightPos - originBlock, dir), 0.0, d);
    float3 sp = originBlock + dir * s;
    float3 toL = lightPos - sp;
    float dist2 = dot(toL, toL);
    if (dist2 < 1.0e-4) {
        return float3(0.0, 0.0, 0.0); // grazing the flame: no finite scattering to resolve there
    }
    float dist = sqrt(dist2);
    float3 wi = toL / dist;
    float cosL = max(0.0, dot(lightNormal, -wi));
    if (cosL <= 0.0) {
        return float3(0.0, 0.0, 0.0); // the fog sees the emitter's back face
    }
    // Area-light geometry term in the same shape as the surface transport's (G * area), softened
    // by the emitter footprint so a path that grazes the quad stays finite.
    float geom = cosL * area / (dist2 + max(0.25 * area, 1.0e-3));
    float profile = fogHeightFactor(push, sp.y);
    float sigmaT = sigmaS * FOG_EXTINCTION_SCALE * profile;
    // Camera -> sample and sample -> light legs, then the closed-form segment weight — the
    // single-sample Beer integral (1 - e^-sigma_t d) / sigma_t, the same expression the
    // celestial term uses, evaluated at the sample's local density.
    float pathT = exp(-sigmaT * (s + dist));
    float dTau = sigmaT * d;
    float I = dTau < 1.0e-4 ? d : (1.0 - exp(-dTau)) / sigmaT;
    float phase = fogPhase(push, dot(dir, wi));
    float3 scatter = fogTintNow(push) * (sigmaS * profile) * phase * le * geom * I * pathT;
    float lum = luminance(scatter);
    if (lum > FOG_MAX_SCATTER_LUMINANCE) {
        scatter *= FOG_MAX_SCATTER_LUMINANCE / lum;
    }
    float visibleFrom = FOG_LAMP_MIN_SHARE * pathLuminance;
    scatter *= weight;
    float added = luminance(scatter);
    if (added < visibleFrom) {
        float chance = added / visibleFrom;
        if (rndf(seed) < chance) {
            scatter /= chance;
        } else {
            return float3(0.0, 0.0, 0.0);
        }
    }
    // Stop just short of the emitter's own face, exactly like traceLamp does for the receiver: a
    // blocked sample has no cone to draw.
    return scatter * frequentVisibility(sp, wi, max(dist * 0.999, 1.0e-3)).transmittance;
}
