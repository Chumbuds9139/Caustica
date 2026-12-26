// Shared definitions for all ray-tracing stages. The generateShaderRecords task generates typed Java
// records and serializers from Slang reflection.
module world_common;

// Read-only device pointer with explicit std430 layout. The layout parameter is LOAD-BEARING: a bare
// Ptr<T> gets Slang's "natural" layout (no vec4 16-byte alignment → e.g. WorldPush.sunDir lands at 200
// instead of the Java writer's 208, silently reading garbage) and additionally requires the
// scalarBlockLayout device feature. Keep std430 unless RtDeviceBringup explicitly enables that feature;
// this alias is the single layout switch and generated Java serialization stays in lock-step.
public typealias ConstPtr<T> = Ptr<T, Access.Read, AddressSpace.Device, Std430DataLayout>;
public typealias DevicePtr<T> = Ptr<T, Access.ReadWrite, AddressSpace.Device, Std430DataLayout>;

// Push constant block. The hot inline lanes avoid dereferencing WorldPush for values that are read in
// hit shaders or used for raygen control flow — every 64-bit device address lives here for exactly that
// reason, rather than behind the worldPushAddr indirection. tableAddr/entityTableAddr/materialTableAddr
// are read in world.rahit/world.rchit, which never load WorldPush at all; the light-buffer addresses are
// only read in world.rgen, which loads WorldPush anyway, but keeping every Addr in one place means there
// is exactly one struct to check when adding a new device buffer, instead of two.
public struct WorldPushConstants {
    public uint64_t worldPushAddr;
    public uint64_t tableAddr;
    public uint64_t entityTableAddr;
    public uint64_t dhTableAddr;         // coarse DH/Voxy LOD section table (0 = no LOD proxy published)
    public uint64_t dhReadyMaskAddr;     // per-frame vanilla-ready section bitmask (0 = suppress nothing)
    public uint64_t materialTableAddr;
    public uint64_t lightBufAddr;        // RIS emitter-NEE global light buffer (0 = none published)
    public uint64_t lightAliasAddr;      // power-weighted O(1) alias table (0 = uniform fallback)
    public uint64_t lightLocalAliasAddr; // power aliases relative to each section's range
    public uint64_t lightGridCellAddr;   // dense light grid cell headers (0 = global proposals only)
    public uint64_t lightGridSpanAddr;   // packed weighted section spans referenced by cell headers
    public uint64_t pathQueueAddr;       // packed primary -> indirect continuation records
    // ReSTIR ping-pong history. Both are zero while the player toggle is off, so no history memory is
    // reachable (or even allocated) on the legacy RIS path.
    public uint64_t restirPreviousAddr;
    public uint64_t restirCurrentAddr;
    public uint frameIndex;
    // Bits 0-7: debug view id. Bits 8-31: number of entity bindless texture descriptors (see
    // safeTextureSlot). Packed so the block stays at the 128 bytes every Vulkan device guarantees.
    public uint debugViewPacked;
    // Bits 0-6: the published light list. Bits 8-14: the one it replaced, if LIGHT_HISTORY_CARRIES is set.
    public uint lightGeneration;
    // Bit 0: 0=RIS fallback, 1=ReSTIR read+shade (live UI toggle). Bits 8-31: number of records in the
    // material table (see safeMaterialId).
    public uint restirModePacked;
};

// The grid marks where lamps differ from the light list in bits 8-14 of WorldPushConstants.lightGeneration.
public static const uint LIGHT_HISTORY_CARRIES = 0x8000u;

public uint debugViewId(uint packed) {
    return packed & 0xFFu;
}

public uint restirModeFlag(uint packed) {
    return packed & 1u;
}

// Data-derived indices are bounded before they address memory. A material id or texture slot comes out
// of per-primitive data; one that is out of range does not shade a wrong colour, it reads (or samples
// through a descriptor at) an address no allocation backs, and the GPU is lost. Index 0 is always valid:
// the first material record and the block-atlas fallback slot. A limit of 0 means "unknown" and leaves
// the index alone.
public uint safeMaterialId(uint id, uint packed) {
    uint limit = packed >> 8u;
    return (limit == 0u || id < limit) ? id : 0u;
}

public uint safeTextureSlot(int slot, uint packed) {
    uint limit = packed >> 8u;
    uint s = uint(max(slot, 0));
    return (limit == 0u || s < limit) ? s : 0u;
}

public uint safeTextureSlot(uint slot, uint packed) {
    uint limit = packed >> 8u;
    return (limit == 0u || slot < limit) ? slot : 0u;
}

// Block-breaking overlay entry: xyz = breaking block position (rebased, same space as gl_WorldRay*),
// w = bindless entityAlbedoTex slot of the destroy-stage texture.
public struct BreakEntry {
    public int4 posSlot;
};

// The room inside a boat: three rows that take a rebased point to 0..1 along each of its edges.
public struct BoatHull {
    public float4 x;
    public float4 y;
    public float4 z;
};

// Compact persistent ReSTIR ABI. Positions are camera-relative so a terrain-origin rebase cannot
// invalidate otherwise-stationary history. `meta` packs M:16, age:8, the low seven bits of the
// light-hierarchy generation, and the two-sided receiver bit; M==0 is the invalid sentinel. Its std430
// array stride is reflected into RestirReservoirData.BYTE_SIZE, so Java never hand-maintains this size.
public struct PackedRestirReservoir {
    public float3 sampleCameraRelative;
    public float area;
    public float3 surfaceCameraRelative;
    public float W;
    public uint sampleNormal;
    public uint packedLe;
    public uint surfaceNormal;
    public uint meta;
};

// Per-frame world data, read through a 64-bit device address. WorldPushData.java is generated from this
// reflected type, including its serializer, byte size, vector/matrix types, and fixed-array capacities.

public struct WorldPush {
    public float4x4 invViewProj;
    public float3   camOffset;
    public uint     frameIndex;
    public float4x4 prevViewProj;
    public float3   camDelta;
    public uint     spp;
    public float2   jitter;
    public uint     flags;            // see WORLD_FLAG_* below (bit1 was PBR-toggle, now unconditional)
    public uint     maxBounces;
    public float4   sunDir;           // xyz true sun direction, w dayFactor 0..1
    public float4   lightDir;         // xyz active NEE light dir, w square half-angle (rad)
    public float4   lightRadiance;    // xyz HDR light radiance, w star brightness
    public float4   moonDir;          // xyz moon direction, w moonPhase (0 full .. 4 new)
    public float4   celestial;        // xyz celestial rotation axis, w star angle (rad)
    public float4   sunUv;            // vanilla sun sprite atlas rect (u0,v0,u1,v1)
    public float4   moonUv;           // vanilla current-moon-phase sprite atlas rect
    public float4   waterParams;      // xyz camera-biome water tint, w wave time (s)
    public float4   waterAnchor;      // xy world-stable wave-domain anchor, z previous wave time
    public float4x4 curViewProj;      // forward camera-relative view-projection
    public uint     breakCount;
    public BreakEntry breaking[8];    // Java capacity and breakCount serialization are generated from this
    public float4   lightRebase;      // xyz hierarchy-to-current rebase, w inverse total light power
    public float4   lightGridOrigin;     // xyz minimum cell origin in rebased blocks, w cell size
    public int4     lightGridDims;       // xyz dense grid dimensions, w reserved
    public uint     lightCount;       // packed Light records in pc.lightBufAddr
    public uint     risCandidates;    // RIS candidate count M per diffuse vertex (0 = emitter NEE off)
    public float4   lightScales;      // x block emitter scale, y dynamic/entity emission scale
    // Weather state, already resolved on the CPU from the client level (see RtComposite.weatherState).
    // The two strengths drive the look (overcast sky, hidden discs/stars); the two multipliers are the
    // single source of truth for how much the weather dims things, so Java's NEE radiance and the sky
    // shader can never disagree about how dark a storm is.
    public float4   weather;          // x rain 0..1, y thunder 0..1, z sky darkening, w light attenuation
    // Flat vanilla-style cloud deck (clouds.slang). Coverage already folds in the weather on the Java
    // side (RtComposite.cloudState), so the shader reads one resolved state rather than re-deriving the
    // storm ramp the sky darkening also depends on. The two slider lanes (shadow strength, opacity) are
    // pushed raw so a mid-frame change takes effect on the next frame like every other RT option.
    public float4   clouds;           // x coverage 0..1, y opacity 0..1, z shadow strength 0..1, w deck height (camera-relative blocks)
    public float4   cloudAnchor;      // xy wind-scrolled sample anchor (blocks, wrapped), z slab thickness, w view limit
    // Classic-style authored shape + colour. cloudColor.xyz is vanilla's own EnvironmentAttributes
    // CLOUD_COLOR in linear space — the value the game already resolves per dimension AND per weather,
    // so the deck greys in a storm with no hand-tuned ramp. cloudColor.w is the weather overcast fill
    // 0..1: rain pushes it toward 1, and the shader uses it to close the sky beyond the authored/slid
    // coverage (see cloudCoverage). cloudCellsAddr points at the bit-packed clouds.png occupancy map
    // riding this same BDA ring slot (0 = unavailable, fall back to the noise deck) — same transport as
    // the DH ready mask, no extra binding.
    public float4   cloudColor;
    // Volumetric cloud generation parameters (clouds.slang).
    //   x = minimum formation thickness in blocks, y = maximum formation thickness in blocks.
    //       These are the Min/Max Cloud Thickness sliders, in the deck's own units (blocks), and they
    //       drive the actual geometry: each formation's vertical extent is sampled between them, so a
    //       range produces a deck of clouds of different heights and equal values produce uniform ones.
    //   z = shape-evolution offset in blocks, already wrapped to the field's churn period. The 3D
    //       density latices drift through this coordinate slowly, so a cloud billows and morphs in
    //       place on top of the deck's wind drift.
    //   w = reserved (0).
    public float4   cloudShape;
    public uint64_t cloudCellsAddr;
    // Blue-noise dither tile (RtBlueNoise, host side): 64x64 RGBA8 words, R/G = the BSDF direction
    // pair and B/A = the NEE light-position pair. math.slang samples it at pixel coordinates with a
    // per-frame/per-sample toroidal shift, so the first stochastic choice at every shading vertex is
    // spatially well distributed instead of white-noise hash grain. 0 = no tile published (host not
    // ready), and every call site falls back to the PCG stream unchanged.
    public uint64_t blueNoiseAddr;
    // Shader-only Parallax Occlusion Mapping (LabPBR _n alpha height field). Geometry and BLASes are
    // never rebuilt; a zero relief depth disables the effect entirely.
    public float4   parallaxParams;   // x relief depth, y max texel crossings, z unused, w max distance
    public uint     dimension;        // DIMENSION_OVERWORLD / DIMENSION_NETHER / DIMENSION_END
    public uint     featureFlags;     // FEATURE_* toggles resolved from CausticaConfig
    // Analytic held-item light: xyz position in the same rebased space as camOffset, w packed
    // intensity (radiance*area product; 0 = no luminous held item this frame). NEE-sampled at
    // every diffuse receiver in world.rgen and scaled by lightScales.y — held items never enter
    // the RIS emitter buffer, so this term is what makes a torch in hand actually light a cave.
    public float4   handLight;
    // Linear RGB tint of the held light, resolved per item on the CPU (RtComposite.heldLight):
    // torch warm orange, soul torch cyan, lava deep orange-red... Only read when handLight.w > 0.
    public float4   handLightColor;
    // Water controls: x is extra NEUTRAL (per-channel-equal) extinction per block added on top of
    // the biome-tint absorption, 0 = the tuned default clarity. Higher values make water
    // progressively less see-through (the floor/rock behind fades) — the mitigation for the halo
    // DLSS-RR draws around translucent water in near-dark scenes, which is driven by the transmitted
    // lobe's dynamic range. y/z/w are the live Animated Water tuning multiplied into the wave
    // spectrum (see water.slang): y = wave height scale, z = animation speed scale, w = spectrum
    // wave count. 1.0/1.0/7 in those lanes reproduces the authored look exactly.
    public float4   waterOpacity;
    // Material appearance controls: x is extra polish for authored metallic surfaces, 0..1.
    // It only changes the GGX roughness of metals; non-metals keep their authored response.
    public float4   materialParams;
    // SHaRC, the cache of bounced light (see sharc.slang): the raw device address of its buffer, 0 while it is off.
    // sharcParams: x = edge of its cubes (blocks), y = cache strength 0..1 (scale on the cached light), z/w reserved.
    // sharcParams2: x = first bounce that may query the cache, y = the share of the paths that update it, z/w reserved.
    // sharcParams3: x = the fewest samples an entry can be queried with, y/z/w reserved.
    // sharcGridOrigin: xyz = terrain origin block in world coordinates, w = the cache's slots.
    public uint64_t sharcCacheAddr;
    public float4   sharcParams;
    public float4   sharcParams2;
    public float4   sharcParams3;
    public int4     sharcGridOrigin;
    // ReSTIR live anti-flicker tuning (lights.restir-temporal-history / -spatial-neighbours /
    // -max-age), pushed per frame and resolved by lighting.slang against the compiled RESTIR_*
    // hard caps. x = temporal effective-sample cap (more history = less flicker, more ghosting),
    // y = spatial neighbour count (0 = temporal only), z = max reservoir age in frames, w reserved.
    // Kept in the BDA struct rather than the 128-byte push-constant block, which is already full.
    public uint4    restirTuning;
    // Volumetric fog (fog.slang). x = density fraction 0..1 scaled by FOG_SIGMA_MAX — 0 disables
    // every fog term, so the config toggle and a zero slider both write this one lane; y =
    // Henyey-Greenstein anisotropy (forward bias of the scatter, which is what opens up sun
    // shafts); z = integration distance in blocks (a segment integrates no further — past it the
    // medium stops dimming, which is also the sky/miss clamp); w = height falloff scale in blocks
    // (0 = uniform; > 0 keeps full density at and below the base Y and decays above it, so mist
    // pools into valleys and flight clears it).
    public float4   fogParams;
    // The fog scatter's colour, resolved by the game itself: xyz = linear FOG_COLOR camera
    // attribute (the value vanilla's fog fades toward — biome blend, rain, dimension, all
    // composed upstream), w = the player's blend strength 0..1. fog.slang's fogTintNow lerps
    // it against the module's neutral tint, so a zero w costs no branch and the celestial and
    // emitter scatter terms can never tint differently. Trailing lane after fogParams — the
    // generated WorldPushData appends it; RtFogShaderRegressionTest pins the pairing.
    public float4   fogTint;
    // Rain-driven material response. x = global surface wetness 0..1, advanced on the CPU over the
    // configured wet duration and dried over the configured dry duration after rain stops.
    // y = wet-film gloss 0..1; z = ground rain-ripple amplitude (0 disables);
    // w = live wetness-transition radius in blocks (0 keeps the strict rain-exposure cutoff).
    public float4   surfaceWetness;
    // Live controls for rain/water effects. x = water-ripple scale, y = water-ripple strength
    // (0 disables), z = rain-refraction strength, w = rain-driven cloud fill multiplier (0 disables
    // the weather-driven share of cloud coverage). Trailing lanes preserve every earlier offset.
    public float4   rainEffects;
    // Underwater haze. x = haze strength 0..2, y = blue colour bias 0..1, z = reserved (0),
    // w = fallback integration distance for underwater sky misses (0 disables the fallback).
    // Haze density is spatially uniform so it cannot thicken at every roof edge.
    public float4   underwaterEffects;
    // Lightning state, trailing to preserve the established WorldPush offsets: xyz = strike position
    // in terrain-rebased world blocks, w = momentary flash intensity (0 when inactive, negative for a bolt of the
    // game itself, which the sky must not draw).
    public float4   lightning;
    // Ray-traced first-person viewmodel overlay. x = the largest distance from the eye any captured hand
    // vertex reached this frame in blocks, which is what bounds the overlay trace's tmax; 0 = no viewmodel
    // geometry in this frame's TLAS, which switches the pass off entirely. yzw are reserved for the
    // viewmodel's own controls (fade, per-eye offset) so adding them costs no offset shift.
    public float4   viewmodel;
    // Conservative directional bound for that same overlay: xyz = a unit axis, w = the cosine of the half
    // angle of the cone around it that contains the direction of every captured vertex. A primary ray outside
    // it cannot hit the hand and skips the trace; -1 (or lower) means "no bound this frame, always trace".
    // Trailing lanes; the generated WorldPushData appends them, so nothing above shifts.
    public float4   viewmodelCull;
    // Night vision (and Conduit Power underwater): xyz = the fill irradiance it adds before face shade and
    // occlusion, already scaled by the effect's intensity and the dimension's NIGHT_VISION_COLOR and divided
    // by the display exposure (a display-referred floor, see RtComposite.nightVisionPush); w = that intensity,
    // 0 when neither effect is active. Vanilla applies the effect as a floor on the lightmap, which ray
    // tracing never samples, so without this lane the effect did nothing at all. See nightVisionIrradiance.
    public float4   nightVision;
    // The sky cache (FEATURE_SKY_CACHE): SKY_CACHE_W x SKY_CACHE_H float4 texels, written by pass A and
    // read by pass B's misses. 0 = no buffer, and both sides then run the sky as before.
    public uint64_t skyCacheAddr;
    // Camera clouds at half resolution (FEATURE_HALF_RES_CAMERA_CLOUDS): two halves of one float4 per 2x2
    // pixel block of the render. Pass A writes this frame's half from last frame's, pass B reads it. The
    // low bits carry the frame's state (CAMERA_CLOUD_*); see cameraCloudHalf. 0 = off this frame.
    public uint64_t cloudBufferAddr;
    // The sun map (sunmap.slang): what the sun reaches around the camera. Pass A writes it; the fog and surfaces
    // that only bounced light shows read it. 0 = no map, and each of them fires its own shadow ray.
    public uint64_t sunMapAddr;
    // Which lamps can be seen from where (lampsight.slang). 0 = no table, and lamps are picked as if nothing hid any.
    public uint64_t lampSightAddr;
    // Entry counts of the three tables the hit shaders index with the instance custom index: x = terrain
    // section table, y = DH/Voxy LOD table, z = entity geometry table, w reserved.
    public uint4    hitTableLimits;
    // One record written BY the hit shaders, read back by RtComposite when this ring slot comes round again:
    // the last index they refused. x = HIT_FAULT_* kind (0 = none this frame), y = the refused index,
    // z = the limit it was checked against, w = hitFaultTag (instance, geometry, reordered). Three more uint4 hold the
    // corners of a damaged triangle (recordDamagedTriangle). It has a buffer of its own because this structure is in
    // video memory, which the CPU is slow to read and loses with the device.
    public uint64_t hitFaultAddr;
    // Light that is meant for the display and not for the scene (RtComposite.glintPush). w = the light that shows as
    // full brightness on the display, so that an enchantment glint, the red flash of a hurt mob and glow ink are as
    // bright as vanilla's in a cave and at noon. The rest is about the glint: xy = how far its pattern has moved, in
    // texture widths, z = its strength from the accessibility options.
    public float4   glint;
    // The sky of a place (RtDimensionSky).
    // Overworld: xyz = the hue of the camera's biome where it is not the usual blue, as light of luminance 1; w = how
    // much of the sky takes it on (0 almost everywhere).
    // Nether: xyz = the light its air gives off where it is brightest, in the colour of the camera's biome; w = the
    // share of the view that one block of it hides (0 = volumetric fog is off).
    // End: xyz = the direction of the sky flash, as long as the flash looks strong (0..1); w = how strong its light is.
    public float4   dimensionSky;
    // Boats afloat, the nearest first where there are too many entities.
    public uint     boatCount;
    public BoatHull boats[16];
};

// Whether a point of the water's surface lies inside a boat, where there is no water (RtBoatHull).
public bool insideBoat(uint64_t worldPushAddr, float3 rebased) {
    ConstPtr<WorldPush> push = ConstPtr<WorldPush>(worldPushAddr);
    uint count = push[0].boatCount;
    for (uint i = 0u; i < count; i++) {
        BoatHull hull = push[0].boats[i];
        float4 p = float4(rebased, 1.0);
        float3 at = float3(dot(hull.x, p), dot(hull.y, p), dot(hull.z, p));
        if (all(at >= 0.0) && all(at <= 1.0)) {
            return true;
        }
    }
    return false;
}

// Which lookup refused its index (x of the record at WorldPush.hitFaultAddr). Mirrored by RtComposite's log.
public static const uint HIT_FAULT_TERRAIN_INSTANCE = 1u;
public static const uint HIT_FAULT_TERRAIN_PRIM = 2u;
public static const uint HIT_FAULT_LOD_INSTANCE = 3u;
public static const uint HIT_FAULT_LOD_PRIM = 4u;
public static const uint HIT_FAULT_ENTITY_INSTANCE = 5u;
public static const uint HIT_FAULT_ENTITY_PRIM = 6u;
// Not an index: the indirect raygen's hit object described a different hit after the thread reorder than
// it did before it (y = fingerprint after, z = fingerprint before). The hit was dropped uninvoked.
public static const uint HIT_FAULT_HIT_OBJECT_CHANGED = 7u;
// Not an index either: the corners that the acceleration structure has of a terrain triangle do not fit the normal
// that the mesher gave it. What the graphics card has stored of that section is damaged, and RtTerrainDamage has it
// built again.
public static const uint HIT_FAULT_TERRAIN_DAMAGED = 8u;

// Every address a hit shader dereferences is reached through an index the TRAVERSAL hands it (instance
// custom index, geometry index, primitive index). Nothing in Vulkan bounds those against our buffers, and
// one bad value is a read from unmapped memory, which is a lost device rather than a wrong pixel. So each
// lookup checks its index against the count Java published for that table and, when it does not fit,
// records what it saw and tells the caller to drop the hit. The record is a plain racy store: any one of
// the refused values is as good a witness as another.
public bool hitIndexInRange(uint64_t worldPushAddr, uint kind, uint value, uint limit, uint instanceId) {
    if (value < limit) {
        return true;
    }
    recordHitFault(worldPushAddr, kind, value, limit, instanceId);
    return false;
}

public void recordHitFault(uint64_t worldPushAddr, uint kind, uint value, uint limit, uint instanceId) {
    DevicePtr<uint4> record = DevicePtr<uint4>(ConstPtr<WorldPush>(worldPushAddr)[0].hitFaultAddr);
    // One record per frame. An ordinary-trace record is the rarer and more telling one, so a reordered
    // trace does not replace it.
    uint4 recorded = record[0];
    if (recorded.x != 0u && (recorded.w & 0x80000000u) == 0u && (instanceId & 0x80000000u) != 0u) {
        return;
    }
    record[0] = uint4(kind, value, limit, instanceId);
}

// A damaged triangle, unless this frame has something to tell already. The low half of the address of the section's
// records tells it from one that had the same slot before.
public void recordDamagedTriangle(uint64_t worldPushAddr, uint triangle, uint64_t primAddr, float3 a, float3 b, float3 c,
                                  float3 n, uint tag) {
    uint64_t at = ConstPtr<WorldPush>(worldPushAddr)[0].hitFaultAddr;
    uint before;
    InterlockedCompareExchange(DevicePtr<uint>(at)[0], 0u, HIT_FAULT_TERRAIN_DAMAGED, before);
    if (before != 0u) {
        return;
    }
    DevicePtr<uint4> record = DevicePtr<uint4>(at);
    record[0] = uint4(HIT_FAULT_TERRAIN_DAMAGED, triangle, uint(primAddr), tag);
    record[1] = asuint(float4(a, n.x));
    record[2] = asuint(float4(b, n.y));
    record[3] = asuint(float4(c, n.z));
}

// worldPush.dimension: the sky/lighting model this frame renders with. The Overworld runs the full
// Rayleigh/Mie/ozone atmosphere with the sun/moon cycle; the other two dimensions have no celestial
// cycle at all, so they draw their own skybox.
public static const uint DIMENSION_OVERWORLD = 0u;
public static const uint DIMENSION_NETHER = 1u;
public static const uint DIMENSION_END = 2u;

// The Nether's air overhead next to its glow above the lava below: how bright it is, and how much of its colour it
// has lost.
static const float NETHER_AIR_OVERHEAD = 0.3;
static const float NETHER_AIR_OVERHEAD_GREY = 0.15;

// The Nether's air along `dir`: what a ray sees where the terrain ends, and what the haze (fog.slang) hides the
// terrain behind, so that the one runs into the other.
public float3 netherAir(WorldPush push, float3 dir) {
    float3 below = push.dimensionSky.xyz;
    float grey = dot(below, float3(0.2126, 0.7152, 0.0722));
    float3 overhead = NETHER_AIR_OVERHEAD * lerp(below, float3(grey, grey, grey), NETHER_AIR_OVERHEAD_GREY);
    return lerp(overhead, below, smoothstep(-0.75, 0.35, -dir.y));
}

// worldPush.featureFlags: player-facing toggles that gate whole effects rather than tune them. They
// live in their own word (not WorldPush.flags, which describes the camera's physical state) so a new
// option can never be confused with a per-frame state bit.
public static const uint FEATURE_SSS = 1u;               // LabPBR subsurface scattering
public static const uint FEATURE_WEATHER_LIGHTING = 2u;  // rain/storm sky darkening + light attenuation
public static const uint FEATURE_DENOISER = 4u;          // temporal/spatial denoising filter is active
public static const uint FEATURE_CLOUDS = 8u;            // cloud deck in the sky + its sun shadow
public static const uint FEATURE_CLOUDS_VOLUMETRIC = 16u; // clouds are ray-marched, not a flat deck
public static const uint FEATURE_RESTIR = 32u;            // temporal + spatial emitter-reservoir reuse
public static const uint FEATURE_NRD = 64u;              // NRD denoiser signal capture (per-lobe radiance + hit distance)
public static const uint FEATURE_VIEWZ = 128u;           // a renderer-side denoiser needs gViewZ (reprojection validation + sky cutoff)
public static const uint FEATURE_SHARC = 256u;           // experimental spatial-hash radiance cache
// Shader Execution Reordering diagnostics, read only by the SER build of the indirect raygen.
public static const uint FEATURE_SER_NO_REORDER = 0x200u; // trace through hit objects, never ReorderThread
public static const uint SER_KEY_SHIFT = 10u; // 2 bits: what ReorderThread sorts by (SER_KEY_*)
public static const uint SER_KEY_MASK = 0x3u;
public static const uint SER_KEY_HIT_AND_HINT = 0u; // hit object plus the coherence hint
public static const uint SER_KEY_HIT = 1u;          // hit object alone
public static const uint SER_KEY_HINT = 2u;         // coherence hint alone
public static const uint SER_BOUNCES_SHIFT = 12u; // 4 bits: leading bounces on the hit-object path
public static const uint SER_BOUNCES_MASK = 0xFu; // 15 = every bounce
// Speed-ups chosen with the F8 performance test; each is a video option, on by default.
// Sky, clouds and fog at full quality only along a mirror chain the camera sees: once a path has
// scattered off a diffuse or rough lobe, its later specular rays take the cheap tier diffuse rays use.
public static const uint FEATURE_SIMPLE_ROUGH_REFLECTION_SKY = 65536u;
public static const float MIRROR_MEDIA_MAX_ALPHA = 0.2; // GGX alpha above which a specular lobe counts as rough
public static const float SCATTERED_MIN_ALPHA = 0.4; // the smoothest a surface looks to a path that has scattered already
public static const uint MAX_FREE_LAYERS = 12u; // faces the eye looks through beyond those that count as bounces
public static const uint MAX_FREE_SCATTERED_LAYERS = 4u; // the same for light that has scattered: two panes
// Russian roulette from the first bounce instead of the second at four or more bounces.
public static const uint FEATURE_EARLY_ROULETTE = 131072u;
// Full-tier volumetric cloud march with fewer samples: march cap 44 -> 24, light march 5 -> 3.
public static const uint FEATURE_FAST_VOLUMETRIC_CLOUDS = 262144u;
// Sky cache for bounced light (a video option). Pass A fills a small direction map of the sky as the cheap
// tier sees it (no sun/moon disc, the lighter atmosphere and cloud march), once per frame from the camera;
// pass B's cheap-tier misses (bounced light, rough reflections) read it instead of marching the atmosphere
// and the cloud deck again for every pixel and bounce. See skyCacheSample.
public static const uint FEATURE_SKY_CACHE = 524288u;
// Camera clouds at half resolution (a video option): pass A marches the cloud deck once per 2x2 pixel block
// into cloudBufferAddr, and pass B's camera-ray sky misses blend the four nearest blocks instead of
// marching their own (see cameraCloudBufferSample).
public static const uint FEATURE_HALF_RES_CAMERA_CLOUDS = 16777216u;
// Later full-tier rays (clear reflections and refractions) march the deck at the cheap tier, as bounced
// light does; a video option, off by default.
public static const uint FEATURE_SIMPLE_REFLECTION_CLOUDS = 268435456u;

// F8 performance-test probes (RtPerfSweep sets each for one row, they are never settings).
//   KEEP_SKY_MAPS: the sky cache and the sun map stay as the last frame left them, so the test shows what filling
//                  them costs.
//   HIDDEN_LAMPS:  lamps are picked without asking which can be seen from the place (see lampsight.slang), so the test
//                  shows what asking costs. The picture has more grain.
//   PANES_ONCE:    pass B begins where the ways through glass and off it end, which pass A follows for the guides (see
//                  lookBeyond in guides.slang), instead of following them once more from the first face on.
//   FAINT_MIRROR:  the light cache stands in for what glass and water mirror faintly (see FAINT_SHARE in world.rgen).
//                  Both are less work, and yet the two together took 4 to 6 ms longer in a hall of glass on an RTX 4050.
//   SOLID_SHADOWS: shadow rays pass glass, water, leaves and plants without a question, so the test shows what asking
//                  each of them costs.
//   SHADOWS_IN_TWO: a shadow ray looks for solid blocks first and only asks glass, leaves and plants if there are none.
//                  Same picture.
public static const uint FEATURE_PROBE_SHADOWS_IN_TWO = 134217728u;
public static const uint FEATURE_PROBE_KEEP_SKY_MAPS = 67108864u;
public static const uint FEATURE_PROBE_HIDDEN_LAMPS = 536870912u;
public static const uint FEATURE_PROBE_PANES_ONCE = 1073741824u;
public static const uint FEATURE_PROBE_FAINT_MIRROR = 33554432u;
public static const uint FEATURE_PROBE_SOLID_SHADOWS = 2147483648u;

// How far a full thunderstorm pulls the sky and the fog toward their own luminance, in 0..1. One shared
// number on purpose: world.rmiss desaturates the sky with it and fog.slang desaturates the scattered
// air with it, so the horizon, the shafts and the ambient fill read as one closed grey lid instead of
// a blue sky with grey clouds pasted into it. Both sites gate on FEATURE_WEATHER_LIGHTING.
public static const float STORM_GREY_MIX = 0.35;

// WorldPush.flags: physical state of the camera/frame, not user options (those are featureFlags).
public static const uint WORLD_FLAG_SUBMERGED = 1u; // bit0: the eye is inside a water volume
public static const uint WORLD_FLAG_WAVES = 16u;   // bit4: animated geometric water waves
public static const uint WORLD_FLAG_POM_SMOOTHING = 32u; // bit5: bilinear LabPBR normal/surface sampling
// bit6: the camera is inside a solid-rendering block (spectator, or a free-camera mod in any game mode).
// Camera rays then skip terrain back faces; see PAYLOAD_SKIP_TERRAIN_BACK_FACES.
public static const uint WORLD_FLAG_CAMERA_IN_SOLID = 64u;
// POM walks the LabPBR height field as a grid of per-texel box columns (world.rchit parallaxTrace), so
// the walk is bounded by texel crossings rather than by a fixed layer count: a head-on view resolves in
// one step and only grazing views walk far. parallaxParams.y carries the budget RtComposite derives
// from the relief depth; these bounds keep a bad push value from either killing the effect or letting a
// single hit sample the height page an unbounded number of times.
public static const int PARALLAX_MIN_CROSSINGS = 8;
public static const int PARALLAX_MAX_CROSSINGS = 128;
// How far a column side wall leans back toward the face it stands on. Raygen reuses the shading normal
// both to offset the next ray origin and as the cosine hemisphere's axis, so a wall reported exactly
// parallel to the face (the geometric truth) would launch half of its bounces into the solid block and
// print black speckle along every relief edge. Leaning the wall ~27 degrees off the face keeps the ray
// spawn safe while the wall still shades as its own surface.
public static const float PARALLAX_WALL_TILT = 0.5;

// Flag accessors live here, next to the bit definitions, and take the push explicitly: world.rmiss
// loads its own WorldPush and must NOT import world_core (that module declares the raygen bindings).
// world_core re-exports the same predicates against its module-level `worldPush` for every other pass.
public bool worldFeature(WorldPush push, uint feature) { return (push.featureFlags & feature) != 0u; }

// Whether this ray marches the deck at the full tier: what the caller chose, except for the reflections
// and refractions FEATURE_SIMPLE_REFLECTION_CLOUDS demotes.
public bool cloudFullTier(WorldPush push, bool cameraRay, bool fullTier) {
    return fullTier && (cameraRay || !worldFeature(push, FEATURE_SIMPLE_REFLECTION_CLOUDS));
}

// Sky cache layout: an equirectangular map, x = azimuth (wraps), y = polar angle from straight up. At
// 256 x 128 a texel spans 1.4 degrees, finer than anything a diffuse or rough bounce can resolve.
public static const uint SKY_CACHE_W = 256u;
public static const uint SKY_CACHE_H = 128u;

public bool skyCacheActive(WorldPush push) {
    return worldFeature(push, FEATURE_SKY_CACHE) && push.skyCacheAddr != 0u
            && push.dimension == DIMENSION_OVERWORLD;
}

// The direction through the centre of texel `texel` (row-major index).
public float3 skyCacheTexelDir(uint texel) {
    float x = float(texel % SKY_CACHE_W) + 0.5;
    float y = float(texel / SKY_CACHE_W) + 0.5;
    float phi = (x / float(SKY_CACHE_W) - 0.5) * 6.28318530718;
    float theta = y / float(SKY_CACHE_H) * 3.14159265359;
    float s = sin(theta);
    return float3(s * cos(phi), cos(theta), s * sin(phi));
}

// Bilinear read of the cache along `dir`: azimuth wraps, the polar angle clamps at the poles.
// rgb = sky radiance without the discs, a = the cloud deck's transmittance.
public float4 skyCacheSample(uint64_t addr, float3 dir) {
    float u = atan2(dir.z, dir.x) * (1.0 / 6.28318530718) + 0.5;
    float v = acos(clamp(dir.y, -1.0, 1.0)) * (1.0 / 3.14159265359);
    float fx = u * float(SKY_CACHE_W) - 0.5;
    float fy = clamp(v * float(SKY_CACHE_H) - 0.5, 0.0, float(SKY_CACHE_H - 1u));
    float x0 = floor(fx);
    float y0 = floor(fy);
    float wx = fx - x0;
    float wy = fy - y0;
    uint xa = uint(int(x0) + int(SKY_CACHE_W)) % SKY_CACHE_W;
    uint xb = (xa + 1u) % SKY_CACHE_W;
    uint ya = min(uint(y0), SKY_CACHE_H - 1u);
    uint yb = min(ya + 1u, SKY_CACHE_H - 1u);
    ConstPtr<float4> cache = ConstPtr<float4>(addr);
    float4 top = lerp(cache[ya * SKY_CACHE_W + xa], cache[ya * SKY_CACHE_W + xb], wx);
    float4 bottom = lerp(cache[yb * SKY_CACHE_W + xa], cache[yb * SKY_CACHE_W + xb], wx);
    return lerp(top, bottom, wy);
}
public bool worldFlag(WorldPush push, uint flag) { return (push.flags & flag) != 0u; }

// WorldPush.cloudBufferAddr's low bits (the buffer is 16-byte aligned): which half is this frame's, and
// whether the other half holds last frame's blocks for this same world and buffer.
public static const uint CAMERA_CLOUD_PARITY = 1u;
public static const uint CAMERA_CLOUD_HISTORY_VALID = 2u;
// How much of each frame's fresh march goes into a block. The rest is last frame's, reprojected, which is
// what averages away the per-frame step dither a 2x2 block would otherwise show as moving blotches.
public static const float CAMERA_CLOUD_BLEND = 0.2;

public bool cameraCloudBufferActive(WorldPush push) {
    return worldFeature(push, FEATURE_HALF_RES_CAMERA_CLOUDS) && push.cloudBufferAddr != 0u;
}

/** Texel grid of the camera cloud buffer: one texel per 2x2 block of the render. */
public uint2 cameraCloudBufferDims(uint2 renderDims) {
    return (renderDims + 1u) / 2u;
}

/** Address of one half of the buffer: this frame's (current = true) or last frame's. */
public uint64_t cameraCloudHalf(uint64_t tagged, uint2 renderDims, bool current) {
    uint2 dims = cameraCloudBufferDims(renderDims);
    uint64_t base = (tagged >> 4u) << 4u;
    bool upper = ((uint(tagged) & CAMERA_CLOUD_PARITY) != 0u) == current;
    return upper ? base + uint64_t(dims.x * dims.y) * 16u : base;
}

// The blocks are grouped in square tiles of CAMERA_CLOUD_TILE x CAMERA_CLOUD_TILE (32 x 32 pixels). Pass B's
// camera-ray sky misses mark their tile in this frame's sky mask; pass A next frame marches only the tiles
// within one tile of a marked one and writes the rest as empty (w < 0), so a view with little sky does not
// pay for marching the whole screen. A miss whose blocks are empty (sky the camera has just turned toward
// or uncovered) marches its own, as it would with the option off, and marks its tile for the next frame.
// Tiles are large and the sky is one connected region, so a warp's threads nearly always agree.
public static const uint CAMERA_CLOUD_TILE = 16u;

public uint2 cameraCloudTileDims(uint2 renderDims) {
    return (cameraCloudBufferDims(renderDims) + CAMERA_CLOUD_TILE - 1u) / CAMERA_CLOUD_TILE;
}

/**
 * Address of one sky mask (one uint per tile, nonzero = a camera-ray miss reached the deck there): this
 * frame's (current = true), which pass A clears and pass B sets, or last frame's, which pass A reads. The
 * two masks follow both halves in the buffer and alternate with the same parity.
 */
public uint64_t cameraCloudMask(uint64_t tagged, uint2 renderDims, bool current) {
    uint2 dims = cameraCloudBufferDims(renderDims);
    uint2 tiles = cameraCloudTileDims(renderDims);
    uint64_t base = ((tagged >> 4u) << 4u) + uint64_t(dims.x * dims.y) * 32u;
    bool upper = ((uint(tagged) & CAMERA_CLOUD_PARITY) != 0u) == current;
    return upper ? base + uint64_t(tiles.x * tiles.y) * 4u : base;
}

/** Pass B: a camera-ray miss at render pixel `pix` reached the deck; mark its tile for next frame's fill. */
public void cameraCloudMarkSky(uint64_t tagged, uint2 pix, uint2 renderDims) {
    uint2 tiles = cameraCloudTileDims(renderDims);
    uint2 tile = min(pix / (2u * CAMERA_CLOUD_TILE), tiles - 1u);
    DevicePtr<uint> mask = DevicePtr<uint>(cameraCloudMask(tagged, renderDims, true));
    uint index = tile.y * tiles.x + tile.x;
    // Every writer stores the same value, so the race is harmless; the read only saves most of the stores.
    if (mask[index] == 0u) {
        mask[index] = 1u;
    }
}

/** Pass A: whether last frame's mask marks block tile `tile` or one of its eight neighbours. */
public bool cameraCloudTileWanted(uint64_t lastMask, uint2 tile, uint2 tiles) {
    ConstPtr<uint> mask = ConstPtr<uint>(lastMask);
    uint x0 = tile.x > 0u ? tile.x - 1u : 0u;
    uint y0 = tile.y > 0u ? tile.y - 1u : 0u;
    uint x1 = min(tile.x + 1u, tiles.x - 1u);
    uint y1 = min(tile.y + 1u, tiles.y - 1u);
    for (uint y = y0; y <= y1; y++) {
        for (uint x = x0; x <= x1; x++) {
            if (mask[y * tiles.x + x] != 0u) {
                return true;
            }
        }
    }
    return false;
}

public bool cameraCloudHistoryValid(uint64_t tagged) {
    return (uint(tagged) & CAMERA_CLOUD_HISTORY_VALID) != 0u;
}

/**
 * Bilinear read of one half at texel coordinate `u` (texel t centred at u = t), clamped to the grid. w is
 * negative when any of the four blocks is empty, so a reader never blends a march with an empty block.
 */
public float4 cameraCloudBilinear(uint64_t half, uint2 dims, float2 u) {
    u = clamp(u, float2(0.0, 0.0), float2(dims) - 1.0);
    uint2 a = uint2(floor(u));
    uint2 b = min(a + 1u, dims - 1u);
    float2 w = u - float2(a);
    ConstPtr<float4> buf = ConstPtr<float4>(half);
    float4 t00 = buf[a.y * dims.x + a.x];
    float4 t10 = buf[a.y * dims.x + b.x];
    float4 t01 = buf[b.y * dims.x + a.x];
    float4 t11 = buf[b.y * dims.x + b.x];
    float4 result = lerp(lerp(t00, t10, w.x), lerp(t01, t11, w.x), w.y);
    if (min(min(t00.w, t10.w), min(t01.w, t11.w)) < 0.0) {
        result.w = -1.0;
    }
    return result;
}

/**
 * The camera clouds of render pixel `pix` from this frame's half, bilinear between the four nearest
 * blocks: xyz premultiplied scatter, w transmittance (negative: a block is empty, march instead). Block t is centred on the corner its four pixels
 * share (pixel coordinate 2t + 1), so pixel p, centred at p + 0.5, sits at block coordinate (p - 0.5) / 2.
 */
public float4 cameraCloudBufferSample(uint64_t tagged, uint2 pix, uint2 renderDims) {
    return cameraCloudBilinear(cameraCloudHalf(tagged, renderDims, true), cameraCloudBufferDims(renderDims),
                               (float2(pix) - 0.5) * 0.5);
}

// 32-byte hot area-light record. Radiance uses packed R11G11B10 and the grid-relative owner section
// uses three unsigned 10-bit coordinates; the geometric normal is reconstructed from the half axes.
//
// 32 divides the 64-byte cache line, so a record never straddles one. At the previous 48 bytes about
// half of them did, costing two transactions apiece — and RIS fetches these at random indices, M per
// shading vertex, so that is the layout's whole purpose. float3 forces 16-byte struct alignment and 32
// is a multiple of it, so this lands with no tail padding.
//
// The rectangle area is derived rather than stored: the rect spans 2U x 2V, so area = 4*|U x V|, which
// is exactly what the collector used to write (halfU = 0.5*(aHi-aLo)*e01 and rectArea =
// |e01 x e03|*(aHi-aLo)*(bHi-bLo)). lightGeometricNormal already needs that cross product, so the
// freed lane costs one length() the compiler shares with the normalize.
public struct Light {
    public float3 pos;      // rebased world centre, f32 (the RIS target divides by distance to it)
    public uint   le;       // bitcast R11G11B10 radiance
    public uint   halfUxy;  // half2(U.x, U.y)
    public uint   halfUzVx; // half2(U.z, V.x)
    public uint   halfVyz;  // half2(V.y, V.z)
    public uint   section;  // 10:10:10 grid-relative section coord + bit 30 normal-flip
};

// Eight-byte Vose alias-table column. PDFs are reconstructed from the selected Light.
public struct LightAlias {
    public uint  aliasIndex;
    public float accept;
};

// Dense light grid cell entry. Empty coordinates have spanCount=0; populated section cells point into
// an immutable list of weighted section light ranges built and published alongside this grid. Bit 31 of
// spanCount says that a lamp within two sections of the cell came, went or changed since the light list
// before this one; findLightGridCell takes it off.
public static const uint LIGHT_GRID_CELL_CHANGED = 0x80000000u;
public struct LightGridCell {
    public uint spanOffset;
    public uint spanCount;
    public float invWeightSum;
};

// One 16-byte Vose alias column for a cell's section distribution. The two light counts are uint16s.
public struct LightGridSpan {
    public uint firstLight;
    public uint aliasFirstLight;
    public uint packedLightCounts; // low16 self, high16 alias
    public float accept;
};

// TerrainPrim.flags bit 0: this emissive quad is in the light buffer (RtLightCollector membership).
public static const uint TERRAIN_PRIM_IN_LIGHT_BUFFER = 1u;
// TerrainPrim.flags bits 1..2: portal surfaces tagged by RtTerrainMesher. The mesher routes their
// quads into the SOLID bucket (never the translucent/glass path), and world.rchit shades them with
// the dedicated portal branches (Nether swirl / End night sky) instead of the block texture.
public static const uint TERRAIN_PRIM_PORTAL_NETHER = 2u;
public static const uint TERRAIN_PRIM_PORTAL_END = 4u;
// TerrainPrim.flags bit 3: the surface column reaches the motion-blocking rain heightmap at this
// block's own height, i.e. precipitation can land on it. Also set on water fluid surfaces.
public static const uint TERRAIN_PRIM_RAIN_EXPOSED = 8u;
// Bit 4: an alpha-tested terrain surface (leaves, grass, …) that may still take the wet film.
public static const uint TERRAIN_PRIM_CUTOUT = 16u;
// Bit 5: a thin translucent surface (glass, ice); excluded from the wet-film overlay.
public static const uint TERRAIN_PRIM_TRANSLUCENT = 32u;
// Bit 6: this column's biome receives LIQUID rain (vanilla's Biome.getPrecipitationAt == RAIN), sampled
// by the mesher from the same per-chunk snapshot that bakes the shelter distances. Deliberately a hard
// bit rather than part of that distance field: "is the sky open here" should fade out under a roof over
// the transition radius, while "is this a rainy biome" must change exactly at the biome border — blending
// it would put impact rings several blocks inside a snow biome, which is the bug this bit exists to fix.
public static const uint TERRAIN_PRIM_RAIN_BIOME = 64u;
// Bit 7: one quad for both sides of a flat part (plants, ladders, leaves): vanilla's second face, on its
// back, is left out of the mesh. The spectator's view through solid blocks, which passes the backs of
// ordinary faces, must stop at it from either side.
public static const uint TERRAIN_PRIM_TWO_SIDED = 128u;
// Bit 8: glow rather than matter. Light goes through (alpha.slang): flames kept half of their own light in and
// cast shadows. Only for the cutout bucket, whose triangles rays ask about.
public static const uint TERRAIN_PRIM_LIGHT_PASSES = 256u;
// Bit 9: seen from its front only, as a rasterizer that hides the backs of faces draws it. Vanilla's glow around
// the head of a lit redstone torch is a box turned inside out. Cutout bucket only, like bit 8.
public static const uint TERRAIN_PRIM_ONE_SIDED = 512u;
// Bits 10..13, on faces with relief: past this border of the picture (left is towards smaller u, up towards smaller v)
// comes the same block, so the same picture goes on there. See parallaxTexel.
public static const uint TERRAIN_PRIM_GOES_ON_LEFT = 1024u;
public static const uint TERRAIN_PRIM_GOES_ON_UP = 2048u;
public static const uint TERRAIN_PRIM_GOES_ON_RIGHT = 4096u;
public static const uint TERRAIN_PRIM_GOES_ON_DOWN = 8192u;
// Bit 14: the corners do not fit the normal, and are not meant to. Both halves of a face have the normal of the first,
// but the surface of lava can be bent.
public static const uint TERRAIN_PRIM_BENT = 16384u;
// Bit 15: a large face of a glass pane, which is an eighth of a block thick.
public static const uint TERRAIN_PRIM_PANE = 32768u;
// Prim.flags (entity prims): a vanilla rain/snow sheet captured by RtWeatherCapture, or one of
// vanilla's little rain-impact/splash billboards. Shares the flags lane the portal tags use on terrain —
// particles never carry portal tags, so the bit is unambiguous. It selects the weather COVERAGE rules:
// neutral near-white albedo and stochastic alpha in any-hit, so the sheets stop reading as opaque blue
// bars. The sheets stay real BLAS geometry, so terrain still occludes them and the heightmap clip still
// works. Refraction is a separate decision — see PRIM_WEATHER_SNOW and PAYLOAD_WEATHER.
public static const uint PRIM_WEATHER = 16u;
// Prim.flags bit 5: the weather sheet above is SNOW, not rain. Both kinds share the capture path and
// the coverage dither, but a snowflake is a diffuse ice crystal: it scatters light instead of passing
// it through, so raygen must not bend the continuation ray around it. world.rchit turns this bit into
// PAYLOAD_WEATHER_SNOW (and deliberately not PAYLOAD_WEATHER), which shades the flake as an ordinary
// white billboard — NEE, RIS and hand light included — like every other particle.
public static const uint PRIM_WEATHER_SNOW = 32u;
// Prim.flags (entity prims): vanilla's enchantment glint runs over this surface. aux1 then holds the glint
// texture's slot in bits 0-15 and the size of the pattern (GLINT_ENTITY, GLINT_ARMOUR, otherwise an item's) above.
// Entity-only bit: terrain never sets it, and the weather bit (16) is unambiguous there.
public static const uint PRIM_GLINT = 8u;
public static const uint GLINT_ENTITY = 1u;
public static const uint GLINT_ARMOUR = 2u;
// Prim.flags (entity prims): glow rather than matter, like terrain's TERRAIN_PRIM_LIGHT_PASSES: the flames of a
// burning mob, the beams of beacons, end gateways and guardians, lightning. Only for triangles that rays ask about.
public static const uint PRIM_LIGHT_PASSES = 64u;
// Prim.flags (entity prims): drawn in its own colour whatever the light there, as vanilla draws glow ink.
public static const uint PRIM_FULL_BRIGHT = 4096u;
// Prim.flags (entity prims): a dying ender dragon, which breaks up into holes. aux1 is the slot of a mask, and the
// surface is gone where the coverage in aux0 has fallen below the mask's alpha.
public static const uint PRIM_DISSOLVE = 8192u;
// Prim.flags (entity prims): the charge around a creeper or wither, which vanilla adds to what is behind it. The
// brighter it is somewhere, the more rays stop there, and those see its hue at full light.
public static const uint PRIM_ADDED = 16384u;
public float addedStrength(float4 texel) {
    return max(texel.r, max(texel.g, texel.b)) * texel.a;
}
// Prim.flags (entity prims): vanilla's overlay texture (OverlayTexture), which its entity shader mixes
// into the surface colour before lighting. PRIM_OVERLAY_RED is the hurt/death flash (rows 0-7 of the
// texture: red at alpha 178/255, so the surface keeps 70% of its colour); bits 8-11 hold the white-flash
// level u of a swelling creeper (rows 8-15: white, the surface keeping 1 - u/15 * 0.75). Red wins, as it
// does in vanilla, whose red rows ignore u. Entity-only: terrain's bit 7 and up are not these.
public static const uint PRIM_OVERLAY_RED = 128u;
public static const uint PRIM_OVERLAY_WHITE_SHIFT = 8u;

// Shared exponent colour, 9 bits a channel (DXGI_FORMAT_R9G9B9E5_SHAREDEXP), implemented locally because Slang
// exposes no packing intrinsic.
public uint packRgb9e5(float3 value) {
    float3 v = clamp(value, 0.0, 65408.0);
    float maxChannel = max(v.x, max(v.y, v.z));
    uint exponent = maxChannel < exp2(-16.0)
            ? 0u : uint(floor(log2(maxChannel))) + 16u;
    exponent = min(exponent, 31u);
    float scale = exp2(float(int(exponent) - 24));
    uint maxMantissa = uint(floor(maxChannel / scale + 0.5));
    if (maxMantissa == 512u && exponent < 31u) {
        exponent++;
        scale *= 2.0;
    }
    uint3 mantissa = min(uint3(floor(v / scale + 0.5)), uint3(511u, 511u, 511u));
    return mantissa.x | (mantissa.y << 9u) | (mantissa.z << 18u) | (exponent << 27u);
}

public float3 unpackRgb9e5(uint p) {
    float scale = exp2(float(int(p >> 27u) - 24));
    return float3(p & 0x1ffu, (p >> 9u) & 0x1ffu, (p >> 18u) & 0x1ffu) * scale;
}

// Largest finite half. The payload's half3 lanes carry HDR values (sky radiance most of all), so
// producers clamp to this instead of letting the conversion round up to +inf.
public static const float HALF_MAX = 65504.0;

// Radiance-ray payload (location 0). Member order and types are a cross-stage ABI.
//
// The three-component lanes are half3: they cost 6 bytes instead of 12, and payload storage is reserved
// per trace call site, so every byte here is paid twice per radiance trace (once for TraceRay, once for
// Invoke) and is preserved across the SER reorder. hitT stays f32 — it reaches 10000 blocks and the hit
// position is reconstructed from it, where half's ~4-block spacing at that magnitude would be visible.
public struct Payload {
    // Sky radiance on a miss, so this carries HDR values well above 1; half tops out at 65504.
    public half3  albedo;      // hit: block albedo. miss: sky radiance.
    public half3  normal;      // hit: geometric normal, viewer-oriented.
    public float  hitT;        // >= 0 on hit, < 0 on miss.
    public half3  motionPrev;  // per-vertex world displacement since last frame.
    public half3  f0;          // specular F0.
    public uint  flags;       // bits 0..1 material, bit 2 celestial, bit 3 water-entering, bits 4..6 emission source, bit 7 emitter-in-list, bit 8 dynamic entity, bit 9 weather, bit 10 unlit (light, no surface), bit 11 ray still in water (miss), bit 12 rain-exposed water (hit), bit 14 ray-traced viewmodel, bits 20-21 camera-in-solid back-face skip (request, answer), bit 22 sun map ray, bit 23 sky without discs, bit 24 light with a colour of its own.
    public uint   roughMetal;  // packHalf2x16(roughness, metalness)
    public uint   emissionSss; // packHalf2x16(emission, sss)
    public uint   iorTransmission; // packHalf2x16(IOR, transmission factor), or light (PAYLOAD_ADDED_LIGHT)
    public uint   rayCone;     // packHalf2x16(width, spread)
};

// The sky in full quality with the sun and moon discs in it: camera rays and rays off specular surfaces.
public static const uint PAYLOAD_SHOW_CELESTIAL = 4u;
// ... but without the discs: the sunlight has reached an earlier vertex of the path already.
public static const uint PAYLOAD_HIDE_DISCS = 8388608u;
// Set by raygen on every trace taken while the current medium stack is still water. world.rmiss uses
// it to skip the above-water cloud deck and the lightning bolt, so a horizon miss cannot leak a hard
// cloud/bolt tile through the water column; raygen clears it once refraction has left the medium.
public static const uint PAYLOAD_RAY_IN_WATER = 2048u;
// Set by world.rchit on water hits whose surface is open to precipitation (the mesher's rain-exposed
// bit): cave/roof water gets no rain-impact rings.
public static const uint PAYLOAD_WATER_RAIN_EXPOSED = 4096u;
// RAIN sheet (Prim.flags carried through by world.rchit): raygen treats an accepted sample as a thin
// refractive droplet — a faint near-white glint plus a Snell-bent continuation — instead of lighting
// the sheet like a diffuse surface. See PRIM_WEATHER.
public static const uint PAYLOAD_WEATHER = 512u;
// SNOW sheet: the flake is a diffuse scatterer, so world.rchit sets this INSTEAD of PAYLOAD_WEATHER.
// Raygen's droplet branch is gated on PAYLOAD_WEATHER, so snow simply falls through to the ordinary
// billboard shading (white albedo, sun/moon NEE, RIS emitters, held light) and the background behind
// it is left unbent — a snowflake does not act like a lens.
public static const uint PAYLOAD_WEATHER_SNOW = 8192u;
// Set by world.rchit on the ray-traced first-person viewmodel (the geometry-table kind flag
// ENTITY_GEOM_VIEWMODEL carried through). Two consumers, both about keeping the hand a *viewmodel*:
// raygen's above-blocks overlay sets nothing else with it, and visibility() swaps to
// CULL_VIEWMODEL_SHADOW while a viewmodel surface is being shaded, so the first-person body, particles and
// the hand's own geometry can never throw a shadow across the item held in it.
public static const uint PAYLOAD_VIEWMODEL = 16384u;
// Diagnostic only: set by traceRadianceReordered on the payloads of a hit-object trace, never read for
// shading. The hit guards copy it into WorldPush.hitFault so a refused index says whether it came from a
// reordered trace or from an ordinary TraceRay through the very same acceleration structures.
public static const uint PAYLOAD_REORDERED = 32768u;
// Set by raygen on a show-celestial ray that should still take the cheap sky/cloud tier (see
// FEATURE_SIMPLE_ROUGH_REFLECTION_SKY). world.rmiss reads it; nothing else does.
public static const uint PAYLOAD_CHEAP_MEDIA = 65536u;
// world.rmiss: this miss fills a sky-cache texel (world_primary.rgen), so it computes the sky instead of
// reading the cache it is filling, and leaves out the lightning, which every reader adds live.
public static const uint PAYLOAD_SKY_CACHE_BUILD = 131072u;
// Pass B's trace of a camera ray. world.rmiss gives it the half-resolution clouds, and its own march stays at the
// full tier when FEATURE_SIMPLE_REFLECTION_CLOUDS demotes the others.
public static const uint PAYLOAD_CAMERA_RAY = 262144u;
// world.rmiss: this miss fills a camera cloud buffer texel (world_primary.rgen): it returns the cloud deck
// alone, scatter in albedo and transmittance in normal.x, instead of the sky.
public static const uint PAYLOAD_CLOUD_BUFFER_BUILD = 524288u;
// Camera inside a solid block (WORLD_FLAG_CAMERA_IN_SOLID), camera rays only: vanilla culls the back
// faces of terrain, which is what lets a camera inside stone see into the caves around it; ray tracing
// treats every face as two-sided, so the camera saw the back of each cave's near wall instead. Set by
// raygen on the trace; world.rchit answers a back-facing terrain hit with only its distance and
// PAYLOAD_TERRAIN_BACK_FACE, and trace.slang traces on from there. See traceBeyondTerrainBackFaces.
public static const uint PAYLOAD_SKIP_TERRAIN_BACK_FACES = 1048576u;
public static const uint PAYLOAD_TERRAIN_BACK_FACE = 2097152u;
// A ray of the sun map (sunmap.slang), which wants to know where the light stops and nothing about the surface:
// world.rchit answers a terrain hit with its distance and, as its material, whether light passes through.
public static const uint PAYLOAD_SUN_MAP_RAY = 4194304u;
// Set by world.rchit on an opaque surface with light that has a colour of its own, an enchantment glint for one:
// iorTransmission, which only transparent surfaces need, holds that light (packRgb9e5).
public static const uint PAYLOAD_ADDED_LIGHT = 16777216u;
// WorldPush.hitFault.w: bits 0-23 instance custom index, bits 24-25 geometry index, bit 31 reordered trace.
public static const uint HIT_FAULT_REORDERED = 0x80000000u;
// Bits 26-27: where the index was refused. 0 = inside a hit shader; the other two are the indirect
// raygen's own checks of the hit object, straight after traversal and after the thread reorder (the
// latter compares the hit object with what it said before the reorder, HIT_FAULT_HIT_OBJECT_CHANGED).
public static const uint HIT_FAULT_STAGE_TRAVERSAL = 0x04000000u;
public static const uint HIT_FAULT_STAGE_REORDER = 0x08000000u;

public uint hitFaultTag(uint instanceId, uint geometryIndex, uint payloadFlags) {
    return (instanceId & 0xFFFFFFu) | ((geometryIndex & 3u) << 24u)
            | ((payloadFlags & PAYLOAD_REORDERED) != 0u ? HIT_FAULT_REORDERED : 0u);
}
// Set by world.rchit on what is light and no surface: the End portal's night sky (terrain and block entity), glow ink
// and the glow around a redstone torch's head (TERRAIN_PRIM_ONE_SIDED). Raygen adds only its own emission, then the
// path ends: no NEE, no hand light, no RIS, no SHaRC and no bounce, so nothing lights it or is mirrored in it.
public static const uint PAYLOAD_UNLIT = 1024u;
// Set by world.rchit on a terrain hit whose prim carries TERRAIN_PRIM_IN_LIGHT_BUFFER: this emitter is
// RIS-sampled, so raygen gates its direct-hit emission on diffuse continuation rays (no double count).
public static const uint PAYLOAD_EMITTER_IN_LIST = 128u;
// Set by world.rchit for dynamic entity/block-entity/item geometry, letting raygen apply the dynamic
// light scale to direct-hit emission while terrain uses the block-emissive scale.
public static const uint PAYLOAD_DYNAMIC_ENTITY = 256u;
// Set by world.rchit on any dielectric hit (water or glass/ice): true when the incoming ray travels
// against the prim's outward face normal (entering the volume), false when it exits. Derived from face
// orientation rather than toggled, so a stray or missing face cannot corrupt the medium for the rest of
// the path — each crossing re-derives which side it is on. Bit 2 (PAYLOAD_SHOW_CELESTIAL) is only
// meaningful on a miss and this bit only on a hit, so they never need to be read together, but they get
// distinct bits anyway to keep the two concerns unambiguous.
public static const uint PAYLOAD_DIELECTRIC_ENTERING = 8u;
public static const uint PAYLOAD_EMISSION_SOURCE_SHIFT = 4u;
public static const uint PAYLOAD_EMISSION_SOURCE_MASK = 7u;
public static const uint EMISSION_SOURCE_NONE = 0u;
public static const uint EMISSION_SOURCE_UNIFORM = 1u;
public static const uint EMISSION_SOURCE_HEURISTIC = 2u;
public static const uint EMISSION_SOURCE_LAB_PBR = 3u;

public static const uint PAYLOAD_MATERIAL_MASK = 3u;
public static const uint MATERIAL_OPAQUE = 0u;
// Both dielectrics are volumes: they refract and push a participating medium. They stay distinct ids
// because water owns behaviour nothing else has — an animated wave surface, the caustic term, biome-tint
// absorption calibrated per block of depth, and a chit path fed by the fluid mesher rather than the
// (inset) translucent terrain layer. MATERIAL_DIELECTRIC is everything else transparent: glass, ice, and
// any solid transparent block a pack defines.
public static const uint MATERIAL_WATER = 1u;
public static const uint MATERIAL_PARTICLE = 2u;
public static const uint MATERIAL_DIELECTRIC = 3u;

// Distant Horizons / Voxy retain coarse geometry, vertex colours and a mini-material category, but no
// original block sprite. The CPU importer stores these surface classes in TerrainPrim.tint.w.
public static const uint DH_SURFACE_SOLID = 0u;
public static const uint DH_SURFACE_WATER = 1u;
public static const uint DH_SURFACE_GLASS = 2u;
public static const uint DH_SURFACE_EMISSIVE = 3u;
public static const uint DH_SURFACE_EMISSIVE_GLASS = 4u;
// A face of a known block (Voxy). The rest of the record means what it means in the terrain nearby, and it is shaded by
// the same code. In place of the corners' UVs stand the corner and the extent of its sprite in the block atlas.
public static const uint DH_SURFACE_LOOK = 5u;
// Distant (DH/Voxy LOD) water: the share of the biome water colour returned diffusely by the water body,
// and the roughness of its reflective surface. See the LOD water branch in world.rchit.
public static const float DH_WATER_BODY_ALBEDO = 0.18;
public static const float DH_WATER_ROUGHNESS = 0.04;

public static const uint DH_MATERIAL_UNKNOWN = 0u;
public static const uint DH_MATERIAL_LEAVES = 1u;
public static const uint DH_MATERIAL_STONE = 2u;
public static const uint DH_MATERIAL_WOOD = 3u;
public static const uint DH_MATERIAL_METAL = 4u;
public static const uint DH_MATERIAL_DIRT = 5u;
public static const uint DH_MATERIAL_LAVA = 6u;
public static const uint DH_MATERIAL_DEEPSLATE = 7u;
public static const uint DH_MATERIAL_SNOW = 8u;
public static const uint DH_MATERIAL_SAND = 9u;
public static const uint DH_MATERIAL_TERRACOTTA = 10u;
public static const uint DH_MATERIAL_NETHER_STONE = 11u;
public static const uint DH_MATERIAL_WATER = 12u;
public static const uint DH_MATERIAL_GRASS = 13u;
public static const uint DH_MATERIAL_AIR = 14u;
public static const uint DH_MATERIAL_ILLUMINATED = 15u;

// Entity per-triangle record (48 B). The final lane mirrors TerrainPrim's integer material metadata.
public struct Prim {
    public float4 normal; // xyz = geometric normal, w = per-primitive emission strength
    public float4 tint;   // rgb = un-premultiplied vertex/model tint, w = bindless albedo texture slot
    public uint materialId;
    public uint flags;
    public uint aux0;     // asfloat(aux0) = primitive coverage multiplier for stochastic alpha
    public uint aux1;     // the enchantment glint on this surface (PRIM_GLINT)
};

// Terrain per-triangle record (48 B). The final 16-byte lane contains integer geometry-local metadata;
// shared surface parameters live once in MaterialHeader instead of being copied into every triangle.
public struct TerrainPrim {
    public float4 normal;
    public float4 tint;
    public uint materialId;
    public uint flags;
    // asfloat(aux0) = wetness shelter distance in blocks: how far this face is from the nearest
    // column where precipitation reaches the same height. 0 = directly rain-exposed. Written by
    // RtTerrainMesher from RtSectionSnapshots' per-section chamfer field; read only by the wet-film
    // term in world.rchit. Terrain meshed without a section snapshot (Distant Horizons LODs) writes
    // RtSectionSnapshots.RAIN_SHELTER_FALLBACK (one block past the largest radius) instead, so it
    // stays dry rather than guessing an unsheltered surface.
    public uint aux0;
    public uint aux1;
};

// Compiled material record (80 B). Source-format data has already been decoded into canonical pages;
// texturePage indexes the dedicated canonical page arrays. materialUv maps sprite-local UV into the packed
// page, while albedoUv maps the vanilla atlas rectangle back to sprite-local UV.
public struct MaterialHeader {
    public uint model;
    public uint features;        // low feature bits; bits 24..31 = maximum valid material-page LOD
    public uint texturePage;
    // 0, or for an animated sprite that glows by its bright spots the luminance that counts as fully bright:
    // the page has one mask for all of its frames, so up close the closest-hit judges the frame on show.
    public float animatedGlow;
    public float4 materialUv; // packed-page uvMin.xy + uvExtent.xy
    public float4 albedoUv;   // vanilla atlas uvMin.xy + inverse uvExtent.xy
    public float4 params;  // roughness, metalness, IOR, transmission
    public float4 average; // whole-sprite linear-input average RGBA for translucent shadow filtering
};

public static const uint MATERIAL_FEATURE_SPEC = 1u;
public static const uint MATERIAL_FEATURE_NORMAL = 2u;
public static const uint MATERIAL_FEATURE_HEURISTIC_EMISSION = 4u;
public static const uint MATERIAL_FEATURE_SPEC_EMISSION = 8u; // the pack's own maps say what of it glows
public static const uint MATERIAL_FEATURE_STOCHASTIC_ALPHA = 16u;
// Another sprite, an overlay, covers part of this one; surface1.a marks these texels. See parallaxBehindOverlay.
public static const uint MATERIAL_FEATURE_UNDER_OVERLAY = 32u;
// Final HDR emission strength baseline (EMISSIVE_STRENGTH * any JSON override multiplier), baked in
// Java at material-compile time (RtMaterialRegistry) and packed here as a 16-bit fraction of the max.
// Runtime global scales are separate WorldPush values so players can tune block and dynamic lights live.
public static const uint MATERIAL_EMISSION_STRENGTH_SHIFT = 8u;
public static const uint MATERIAL_EMISSION_STRENGTH_MASK = 65535u;
public static const float MATERIAL_MAX_EMISSION_STRENGTH = 32.0;
// Runtime-generated dynamic item lights may use the neutral fallback material (packed strength 0).
// Give an explicitly emissive primitive the same baseline radiance as Java's RtMaterialRegistry.
public static const float MATERIAL_DEFAULT_DYNAMIC_EMISSION_STRENGTH = 5.0;
public static const uint MATERIAL_MAX_LOD_SHIFT = 24u;
public static const uint MATERIAL_MAX_LOD_MASK = 255u;

// Per-section geometry record: packed buffer addresses + per-bucket triangle offsets
// (gl_PrimitiveID restarts at 0 per geometry, so hit shaders re-add triBase[geometryIndex]).
public struct Section {
    public uint64_t primAddr;
    public uint64_t uvAddr;
    public uint triBase[4]; // fixed bucket order: solid/cutout/translucent/water
    // Number of TerrainPrim records behind primAddr (and of UV triples behind uvAddr). The hit shaders
    // refuse a triangle index at or past it — see hitIndexInRange.
    public uint primCount;
    public uint reserved;
};

// Entity geometry record: packed buffer addresses, motion, and per-geometry triangle bases. Entity BLAS
// geometry order is opaque/any-hit; PrimitiveIndex restarts at zero for each geometry.
public struct EntityGeom {
    public uint64_t primAddr;
    public uint64_t idxAddr;
    public uint64_t uvAddr;
    public uint64_t dispAddr;
    public float4 rigidDisp;
    public uint triBase[2];
    // Geometry kind flags (ENTITY_GEOM_* below), written by RtEntities.writeTableEntry's +56 lane. This is
    // the only per-geometry channel the viewmodel can use: its instance keeps the ordinary ENTITY_BIT custom
    // index so every entity material path (cutout alpha, glint, portal, emission) applies to held geometry
    // unchanged, and an extra custom-index kind bit is not available — ENTITY_BIT|PARTICLE_BIT already means
    // Distant Horizons, and the hit shaders decode the table index as InstanceID() & ~ENTITY_BIT.
    public uint flags;
    // Number of Prim records behind primAddr (and of index triples behind idxAddr), over both BLAS
    // geometries. The hit shaders refuse a triangle index at or past it — see hitIndexInRange.
    public uint triCount;
};

// ENTITY_GEOM_VIEWMODEL: this geometry is the first-person hand and whatever it holds. It forces the
// dielectric/water surface classes opaque (a screen-fixed refractor would bend the world it is drawn over,
// and POM only runs on opaque geometry), and it marks the hit payload so shadow rays from it ignore the
// player. Mirrored by RtViewmodel.GEOM_FLAG_VIEWMODEL and pinned by RtShaderConstantMirrorTest.
public static const uint ENTITY_GEOM_VIEWMODEL = 1u;
// Above the flags: the slot of the cracks that a chest, a skull or a bell shows while it is being broken, or 0.
public static const uint ENTITY_CRACK_SHIFT = 8u;

// TLAS instance-custom-index encoding + terrain geometry buckets (shared by rahit/rchit).
public static const uint ENTITY_BIT = 0x800000u;
public static const uint PARTICLE_BIT = 0x400000u; // particles share the entity cutout path
// ENTITY_BIT | PARTICLE_BIT never occurs for real entities/particles, so this combination marks
// coarse Distant Horizons / Voxy LOD instances while still fitting Vulkan's 24-bit custom index.
public static const uint DH_INSTANCE_KIND = ENTITY_BIT | PARTICLE_BIT;
public static const uint IDX_MASK = 0x3FFFFFu;     // low 22 bits = geom-table index
public static const uint BUCKET_SOLID = 0u;
public static const uint BUCKET_CUTOUT = 1u;
public static const uint BUCKET_TRANSLUCENT = 2u;
public static const uint BUCKET_WATER = 3u;

// packHalf2x16 equivalent (Slang core module has no GLSL pack builtin; f32tof16 returns the half
// bit-pattern in the low 16 bits).
public uint packHalf2(float2 v) {
    return (f32tof16(v.y) << 16) | (f32tof16(v.x) & 0xFFFFu);
}

public float2 unpackHalf2(uint p) {
    return float2(f16tof32(p & 0xFFFFu), f16tof32(p >> 16));
}

// Turn DH's baked transparent vertex colour into a stable optical filter. Saturation keeps stained
// glass coloured even when the source alpha is low, while clear glass remains close to neutral.
public float3 glassTransmissionFilter(float3 linearColor, float alpha) {
    float3 color = max(linearColor, float3(0.0, 0.0, 0.0));
    float hi = max(color.r, max(color.g, color.b));
    float lo = min(color.r, min(color.g, color.b));
    float saturation = hi > 1.0e-4 ? (hi - lo) / hi : 0.0;
    float dyeStrength = clamp(max(alpha, saturation * 0.92), 0.0, 0.96);
    return max(lerp(float3(1.0, 1.0, 1.0), color, dyeStrength),
            float3(0.012, 0.012, 0.012));
}
