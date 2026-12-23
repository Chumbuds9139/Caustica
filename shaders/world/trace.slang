// Ray dispatch: SBT/cull constants, payload construction, ordinary/reordered radiance, guide probes,
// and shadow visibility. Depends on core.

// receiver billboards only. The first-person camera owner uses 0x01 (secondary only).

import world_common;
import world_core;
#if defined(CAUSTICA_INLINE_SHADOWS) || defined(CAUSTICA_INLINE_RADIANCE)
import alpha;
#endif
#if defined(CAUSTICA_INLINE_RADIANCE)
import surface;
#endif

public static const uint CULL_SECONDARY = 0x01u;
public static const uint CULL_PRIMARY = 0x02u;
// Bit 3 belongs to the ray-traced first-person viewmodel and to nothing else: every other instance mask in
// the world starts at 0xF7 (see RtEntities.MASK_ALL / RtAccel.Instance's default), so a trace with exactly
// this mask finds the hand and no terrain, entity, particle or LOD geometry. That reservation is what makes
// the viewmodel a viewmodel: the camera reaches it only through traceViewmodelOverlay below, and shadow, GI,
// reflection and held-light rays — which never carry this bit — cannot hit it at all, so it casts no shadow
// and never hides what is behind it.
public static const uint CULL_VIEWMODEL = 0x08u;
// Deep diffuse bounces (see entities.gi-bounces): bit 5 is set on terrain (0xF7) and DH/Voxy LOD (0x23)
// but deliberately clear on entities and block entities (0xD7), on the first-person body (0x01) and on
// particles (0x02). A ray carrying only this bit is skipped past every mob, item and chest by the
// traversal hardware itself. Those objects add next to nothing to the second and later bounces of
// diffuse light, while dense crowds of them made those bounces cost twice as much.
public static const uint CULL_SECONDARY_FAR = 0x20u;
// The mask the current shading point's shadow rays use: CULL_SECONDARY, or CULL_SECONDARY_FAR when the
// point was reached by a deep diffuse bounce. Set by world.rgen per bounce; per-invocation state.
public static uint gv_secondaryCull = CULL_SECONDARY;
// Raygen sets this on a show-celestial ray that should still take the cheap sky/cloud tier
// (FEATURE_SIMPLE_ROUGH_REFLECTION_SKY); it travels to world.rmiss as PAYLOAD_CHEAP_MEDIA.
public static bool gv_cheapMedia = false;
// The next radiance ray sees the sky without the sun's and the moon's disc (PAYLOAD_HIDE_DISCS).
public static bool gv_hideDiscs = false;
// Raygen sets this for pass B's trace of a camera ray; it travels to world.rmiss as PAYLOAD_CAMERA_RAY.
public static bool gv_cameraRay = false;
// How many back faces one camera ray may step through before it takes whatever it hits. A ray out of
// stone usually passes one (the near wall of the first cave, or the underside of the ground); a few more
// cover grass overlays and stacked caves.
public static const int TERRAIN_BACK_FACE_MAX_SKIPS = 8;
// Shadow-ray mask for the analytic held-item light: ordinary occluders MINUS the first-person
// viewmodel. Instance masks in play: terrain/entities/block entities 0xF7, DH LOD 0x03, particles
// 0x02, the first-person player 0x01. Bits 2 and 4..7 keep every 0xF7 occluder while matching neither
// the viewmodel (0x01) nor particles (0x02); DH LOD drops out too, but that geometry sits beyond
// the vanilla render distance, where the short-range held light neither reaches nor gets blocked
// by it. Without the exclusion the captured arm/item floats a phantom shadow inside the very beam
// it casts (the visible hand is vanilla's screen-space overlay, not the captured pose). Bit 3 joins that
// exclusion list for free: it is the ray-traced viewmodel's own bit, and a held block must not shade the
// hand holding it either.
public static const uint CULL_HAND_LIGHT = 0xD4u; // bit 5 clear so LOD (0x23) stays excluded
// Shadow rays fired from a viewmodel surface. Terrain and ordinary entities still occlude (0xF7 matches),
// but the first-person body (0x01), particles (0x02), the hand's own geometry (0x08) and DH LODs (0x03) do
// not — otherwise the arm the camera is sitting inside throws a hard shadow across the item in it, and the
// held block shadows the fingers holding it. Selected by visibility() whenever the surface being shaded
// carries PAYLOAD_VIEWMODEL, which is how "ignore the player's own shadow when shading the viewmodel" is
// enforced without threading a flag through every lighting and fog call site.
public static const uint CULL_VIEWMODEL_SHADOW = 0xD0u; // bit 5 clear so LOD (0x23) stays excluded
public static const uint TERRAIN_BUCKETS = 4u;
public static const uint SBT_RADIANCE = 0u;
public static const uint SBT_SHADOW = TERRAIN_BUCKETS;
public static const uint SBT_STRIDE_BUCKET = 1u;
public static const uint MISS_RADIANCE = 0u;
public static const uint MISS_GUIDE = 1u;

public RayDesc makeRay(float3 origin, float tmin, float3 dir, float tmax) {
    RayDesc r;
    r.Origin = origin;
    r.TMin = tmin;
    r.Direction = dir;
    r.TMax = tmax;
    return r;
}

// Vulkan leaves a trace undefined when the origin or direction is not finite or the direction is zero.
// A path tracer does produce such rays now and then (a degenerate sampled lobe, a zero-length reflect),
// and "undefined" on a driver means anything up to a lost device, most of all where the ray's state is
// handed to the scheduler (hit objects and ReorderThread). Every trace site asks this first.
public bool rayTraceable(float3 origin, float3 dir) {
    float len2 = dot(dir, dir);
    // The sums fold all six finite tests into two: any NaN or infinity poisons them. The bounds reject an
    // overflowing or vanishing direction without rejecting anything a renormalised sample can produce.
    float originSum = abs(origin.x) + abs(origin.y) + abs(origin.z);
    return originSum < 1.0e30 && len2 > 1.0e-12 && len2 < 1.0e12;
}

public float3 offsetSurfaceOrigin(float3 position, float3 surfaceNormal,
                           float3 outgoingDirection, float bias) {
    float3 sideNormal = dot(surfaceNormal, outgoingDirection) >= 0.0
            ? surfaceNormal : -surfaceNormal;
    return position + sideNormal * bias;
}

// A radiance payload carrying only the two words the invoked hit/miss shader READS: `flags`
// (show-celestial gate, consumed by world.rmiss) and the packed ray cone (consumed by world.rchit for
// texture LOD). Every other member is an OUTPUT that world.rchit/world.rmiss write, so it carries no
// information into a trace and is initialized to a neutral value here.
public Payload makeRadiancePayload(uint flags, uint rayCone) {
    Payload p;
    p.albedo = half3(0.0h, 0.0h, 0.0h);
    p.normal = half3(0.0h, 0.0h, 0.0h);
    p.hitT = -1.0; // miss sentinel: world.rmiss writes only albedo, so a miss leaves this negative
    p.motionPrev = half3(0.0h, 0.0h, 0.0h);
    p.f0 = half3(0.0h, 0.0h, 0.0h);
    p.flags = flags;
    p.roughMetal = 0u;
    p.emissionSss = 0u;
    p.iorTransmission = 0u;
    p.rayCone = rayCone;
    return p;
}

// Pass B's trace of a bounced ray, or of a camera ray that pass A saw reach the sky. It invokes the hit and miss
// shaders directly and therefore requires no invocation-reorder capability.
public void traceRadiance(uint cullMask, float3 ro, float tmin, float3 rd, float tmax,
                    bool showCelestial, bool rayInWater, float rayConeWidth, float rayConeSpread) {
    payload = makeRadiancePayload(radianceFlags(showCelestial, rayInWater, gv_cheapMedia),
            packHalf2(float2(rayConeWidth, rayConeSpread)));
    RayDesc ray = makeRay(ro, tmin, rd, tmax);
#if defined(CAUSTICA_INLINE_RADIANCE)
    if (cullMask != 0u && answeredInline(ray, cullMask, true)) {
        return;
    }
#endif
    TraceRay(topLevelAS, RAY_FLAG_NONE, cullMask,
            SBT_RADIANCE, SBT_STRIDE_BUCKET, MISS_RADIANCE, ray, payload);
}

#if defined(CAUSTICA_INLINE_RADIANCE)
// Follows a radiance ray in this shader itself. What this invocation holds then need not be written to memory for the ray
// and read back after it, and no shader is called for what it meets: alpha.slang answers for each triangle, as it does
// for the any-hit shaders. False if nothing stops the ray; else `hit` is where it stopped and `vertices` the triangle there
// (not for rays that stand for light, which need no more than the place).
bool followInline(RayDesc ray, uint cullMask, bool light, out RayCandidate hit, out float3 vertices[3]) {
    RayQuery<RAY_FLAG_NONE> query;
    query.TraceRayInline(topLevelAS, RAY_FLAG_NONE, cullMask, ray);
    hit.origin = ray.Origin;
    hit.dir = ray.Direction;
    hit.shadow = false;
    hit.light = light;
    while (query.Proceed()) {
        hit.instance = query.CandidateInstanceID();
        hit.geometry = query.CandidateGeometryIndex();
        hit.primitive = query.CandidatePrimitiveIndex();
        hit.barycentrics = query.CandidateTriangleBarycentrics();
        hit.t = query.CandidateTriangleRayT();
        hit.tag = hitFaultTag(hit.instance, hit.geometry, 0u);
        if (atTriangle(pc, hit).stops) {
            query.CommitNonOpaqueTriangleHit();
        }
    }
    vertices = { float3(0.0, 0.0, 0.0), float3(0.0, 0.0, 0.0), float3(0.0, 0.0, 0.0) };
    bool stopped = query.CommittedStatus() != COMMITTED_NOTHING;
    if (stopped) {
        hit.instance = query.CommittedInstanceID();
        hit.geometry = query.CommittedGeometryIndex();
        hit.primitive = query.CommittedPrimitiveIndex();
        hit.barycentrics = query.CommittedTriangleBarycentrics();
        hit.t = query.CommittedRayT();
        if (!light) {
            vertices = query.CommittedGetIntersectionTriangleVertexPositions();
        }
    } else {
        hit.instance = 0u;
        hit.geometry = 0u;
        hit.primitive = 0u;
        hit.barycentrics = float2(0.0, 0.0);
        hit.t = -1.0;
    }
    hit.tag = hitFaultTag(hit.instance, hit.geometry, 0u);
    return stopped;
}

// Follows a radiance ray and shades the terrain it meets, or the sky pass A put in the sky cache; without `sky` a miss is
// all the caller wants to know. False where the answer is up to a shader of its own: a mob, an item, the full sky. The
// ray and its mask are then cut down to that.
bool answeredInline(inout RayDesc ray, inout uint cullMask, bool sky) {
    RayCandidate hit;
    float3 vertices[3];
    if (!followInline(ray, cullMask, false, hit, vertices)) {
        cullMask = 0u; // nothing stops it on its way to the sky
        if (sky) {
            return cachedSkyInline(ray.Direction);
        }
        payload.flags = 0u; // as world_guide.rmiss does
        return true;
    }
    uint kind = hit.instance & DH_INSTANCE_KIND;
    if (kind == DH_INSTANCE_KIND) {
        shadeDistantTerrain(pc, hit, payload);
        return true;
    }
    if (kind == 0u && shadeTerrain(pc, hit, vertices[0], vertices[1], vertices[2], payload)) {
        return true;
    }
    float margin = 1.0e-4 + hit.t * 1.0e-5;
    ray.TMin = max(ray.TMin, hit.t - margin);
    ray.TMax = min(ray.TMax, hit.t + margin);
    return false;
}

// The part of world.rmiss that nearly all bounced light which misses comes to. Same conditions, same result.
bool cachedSkyInline(float3 dir) {
    if ((payload.flags & (PAYLOAD_SHOW_CELESTIAL | PAYLOAD_RAY_IN_WATER)) != 0u || worldPush.lightning.w > 1.0e-4
            || !skyCacheActive(worldPush)) {
        return false;
    }
    payload.albedo = half3(clamp(skyCacheSample(worldPush.skyCacheAddr, normalize(dir)).rgb,
            float3(0.0, 0.0, 0.0), float3(HALF_MAX, HALF_MAX, HALF_MAX)));
    payload.flags = 0u;
    return true;
}
#endif

// Pass A's trace: the hit shaders run exactly as in traceRadiance, but a miss takes the guide miss
// record. Pass A reads only hit-vs-miss from a miss and hands the segment to Pass B, which shades the sky
// there; the radiance miss's atmosphere and cloud march was paid for every sky pixel a second time and
// thrown away. `skipTerrainBackFaces` is for a camera ray while the camera is inside a solid block
// (cameraInSolidBlock): it passes through the back faces of terrain, as vanilla's culling does.
public void tracePrimarySurface(uint cullMask, float3 ro, float tmin, float3 rd, float tmax,
                    bool showCelestial, bool rayInWater, float rayConeWidth, float rayConeSpread,
                    bool skipTerrainBackFaces) {
    payload = makeRadiancePayload(radianceFlags(showCelestial, rayInWater, gv_cheapMedia)
            | (skipTerrainBackFaces ? PAYLOAD_SKIP_TERRAIN_BACK_FACES : 0u),
            packHalf2(float2(rayConeWidth, rayConeSpread)));
    RayDesc ray = makeRay(ro, tmin, rd, tmax);
#if defined(CAUSTICA_INLINE_RADIANCE)
    if (!answeredInline(ray, cullMask, false))
#endif
    {
        TraceRay(topLevelAS, RAY_FLAG_NONE, cullMask,
                SBT_RADIANCE, SBT_STRIDE_BUCKET, MISS_GUIDE, ray, payload);
    }
    traceBeyondTerrainBackFaces(ro, rd, tmax, rayInWater);
}

// One sky-cache texel (world_primary.rgen): a ray nothing can stop (cull mask 0) through the radiance
// miss record, from the camera, flagged like bounced light (no celestials) plus the build flag. Returns
// the sky radiance and, in w, the cloud transmittance world.rmiss hands back in payload.normal.x.
public float4 traceSkyCacheTexel(float3 origin, float3 dir) {
    payload = makeRadiancePayload(PAYLOAD_SKY_CACHE_BUILD, 0u);
    TraceRay(topLevelAS, RAY_FLAG_NONE, 0u,
            SBT_RADIANCE, SBT_STRIDE_BUCKET, MISS_RADIANCE,
            makeRay(origin, 0.0, dir, 1.0e9), payload);
    return float4(float3(payload.albedo), float(payload.normal.x));
}

// Pass A: the camera clouds of one 2x2 pixel block (FEATURE_HALF_RES_CAMERA_CLOUDS), through the miss
// shader so the deck is marched with the same sky behind it, and at the same tier, as a camera ray's own miss.
// xyz = premultiplied scatter, w = transmittance.
public float4 traceCameraCloudTexel(float3 origin, float3 dir) {
    payload = makeRadiancePayload(PAYLOAD_SHOW_CELESTIAL | PAYLOAD_CAMERA_RAY | PAYLOAD_CLOUD_BUFFER_BUILD, 0u);
    TraceRay(topLevelAS, RAY_FLAG_NONE, 0u,
            SBT_RADIANCE, SBT_STRIDE_BUCKET, MISS_RADIANCE,
            makeRay(origin, 0.0, dir, 1.0e9), payload);
    return float4(float3(payload.albedo), float(payload.normal.x));
}

// The state a radiance ray tells its hit or miss shader. `rayInWater` is the CURRENT medium's water state: the
// miss shader uses it to keep the above-water cloud deck and the lightning bolt out of rays that have not left
// the water column yet.
public uint radianceFlags(bool showCelestial, bool rayInWater, bool cheapMedia) {
    return (showCelestial ? PAYLOAD_SHOW_CELESTIAL : 0u)
            | (rayInWater && worldPush.underwaterEffects.w > 0.0 ? PAYLOAD_RAY_IN_WATER : 0u)
            | (cheapMedia ? PAYLOAD_CHEAP_MEDIA : 0u)
            | (gv_hideDiscs ? PAYLOAD_HIDE_DISCS : 0u)
            | (gv_cameraRay ? PAYLOAD_CAMERA_RAY : 0u);
}

// The camera-in-solid back-face skip (PAYLOAD_SKIP_TERRAIN_BACK_FACES): while the last trace stopped on the back
// of a terrain face, trace again from just beyond it, along the same ray from the same origin, so hitT keeps
// measuring from the eye and the guides, motion and shading all see the surface vanilla would draw. The step
// stays well under the mesher's 2e-4 coplanar offsets (an inset glass face, a grass overlay) so it cannot
// jump a face sitting just behind the one skipped, and grows with t so it still advances far away. A ray
// out of skips takes one last trace without the request, so it always ends on a real hit or a miss.
//
// Closest-hit reports a back face only when asked, and only camera rays ask, so the payload alone says whether
// there is anything to do and the camera ray's own mask and flags are rebuilt here rather than kept.
void traceBeyondTerrainBackFaces(float3 ro, float3 rd, float tmax, bool rayInWater) {
    for (int i = 0; i < TERRAIN_BACK_FACE_MAX_SKIPS && payload.hitT >= 0.0
            && (payload.flags & PAYLOAD_TERRAIN_BACK_FACE) != 0u; i++) {
        // tmin may equal tmax (an empty interval just misses), never exceed it.
        float next = min(payload.hitT + 5.0e-5 + payload.hitT * 2.4e-7, tmax);
        bool last = i == TERRAIN_BACK_FACE_MAX_SKIPS - 1;
        payload = makeRadiancePayload(radianceFlags(true, rayInWater, false)
                | (last ? 0u : PAYLOAD_SKIP_TERRAIN_BACK_FACES), payload.rayCone);
        TraceRay(topLevelAS, RAY_FLAG_NONE, CULL_PRIMARY,
                SBT_RADIANCE, SBT_STRIDE_BUCKET, MISS_GUIDE,
                makeRay(ro, next, rd, tmax), payload);
    }
}

// Auxiliary RR probes deliberately use ordinary TraceRay. They are one-off, incoherent rays whose
// result is consumed immediately, so paying a reorder barrier and carrying guide state across it only
// adds latency. The dedicated miss record also avoids the atmosphere march: guides need hit-vs-miss,
// not sky radiance.
public void traceGuide(uint cullMask, float3 ro, float tmin, float3 rd, float tmax,
                float rayConeWidth, float rayConeSpread) {
    payload = makeRadiancePayload(0u, packHalf2(float2(rayConeWidth, rayConeSpread)));
    if (!rayTraceable(ro, rd)) {
        return; // hitT stays negative: the same "nothing there" the guide miss reports
    }
    TraceRay(topLevelAS, RAY_FLAG_NONE, cullMask, SBT_RADIANCE, SBT_STRIDE_BUCKET,
            MISS_GUIDE, makeRay(ro, tmin, rd, tmax), payload);
}

// One sunray of the sun map (sunmap.slang), traced from the light's side. Terrain answers only with its distance
// and whether light goes on through it (PAYLOAD_SUN_MAP_RAY), so nothing is shaded for it.
public void traceSunRay(float3 ro, float tmin, float3 rd, float tmax, float width) {
    payload = makeRadiancePayload(PAYLOAD_SUN_MAP_RAY, packHalf2(float2(width, 0.0)));
    if (!rayTraceable(ro, rd)) {
        return;
    }
    RayDesc ray = makeRay(ro, tmin, rd, tmax);
#if defined(CAUSTICA_INLINE_RADIANCE)
    RayCandidate hit;
    float3 vertices[3];
    if (followInline(ray, CULL_SECONDARY, true, hit, vertices)) {
        payload.hitT = hit.t;
        payload.flags = unshadedMaterial(pc, hit);
    }
#else
    TraceRay(topLevelAS, RAY_FLAG_NONE, CULL_SECONDARY, SBT_RADIANCE, SBT_STRIDE_BUCKET,
            MISS_GUIDE, ray, payload);
#endif
}

// Above-blocks layer for the ray-traced first-person viewmodel, called on primary rays only.
//
// Vanilla's hand pass gets "always in front of the world" from a depth clear; a closest-hit shader has no
// such lever, so a block the arm is swinging through — or a wall the camera is pressed against, or the floor
// you look down at, which is most of gameplay — would win the hit and punch a hole in the hand. So every
// primary ray is re-run against viewmodel geometry only. A hit there replaces the world result unconditionally
// — the hand's shading, its motion vector and its material all come from the traced surface now — and a miss
// restores exactly what the world trace had written.
//
// Deliberately, the world hit's distance is not consulted. It cannot rank the two layers: the viewmodel is an
// overlay, so the hand wins even where the block in front of it is nearer, and a gate of the form "only
// re-trace when the world stopped far away" would do the exact inverse of the rule — it would show the hand
// against the sky and hide it behind every wall. What bounds the cost instead is direction: the capture
// publishes the cone that encloses the direction of every one of its vertices, and because a triangle's
// directions from the eye are positive combinations of its vertices' directions, a ray outside that cone
// cannot touch the hand at all and skips the trace. Inside it, the trace is bounded by tmax = the reach, so
// no BVH work happens beyond the near field, and the mask admits a single small instance.
//
// It ends in MISS_GUIDE rather than MISS_RADIANCE because the atmosphere march's result would be discarded on
// a miss anyway, and because the guide miss leaves the hitT sentinel negative — which is precisely how the
// restore below detects "no hand along this ray".
public void traceViewmodelOverlay(float3 ro, float3 rd) {
    float reach = worldPush.viewmodel.x;
    if (reach <= 0.0 || (payload.flags & PAYLOAD_VIEWMODEL) != 0u) {
        return;
    }
    float4 viewmodelCull = worldPush.viewmodelCull;
    // cos(halfAngle) <= -1 means the capture declined to bound itself (a degenerate or wrap-around pose, or
    // geometry around the eye), in which case every direction is a candidate. Scaled by |rd| so the test
    // compares angles rather than trusting the caller's normalisation.
    if (viewmodelCull.w > -1.0 && dot(rd, viewmodelCull.xyz) < viewmodelCull.w * length(rd)) {
        return;
    }
    if (!rayTraceable(ro, rd)) {
        return;
    }
    Payload worldHit = payload;
    uint rayCone = worldHit.rayCone;
    payload = makeRadiancePayload(0u, rayCone);
    TraceRay(topLevelAS, RAY_FLAG_NONE, CULL_VIEWMODEL, SBT_RADIANCE, SBT_STRIDE_BUCKET,
            MISS_GUIDE, makeRay(ro, 0.0, rd, reach), payload);
    if (payload.hitT < 0.0) {
        payload = worldHit;
    }
}

public Payload makeShadowPayload() {
    Payload shadowPayload;
    shadowPayload.albedo = half3(1.0h, 1.0h, 1.0h);
    shadowPayload.hitT = -1.0; // water-crossing sentinel, filled by the water any-hit
    shadowPayload.normal = half3(0.0h, 0.0h, 0.0h);
    shadowPayload.motionPrev = half3(0.0h, 0.0h, 0.0h);
    shadowPayload.f0 = half3(0.0h, 0.0h, 0.0h);
    // world_guide.rmiss clears this sentinel. An accepted opaque hit skips closest-hit and therefore
    // leaves it set, while ignored translucent/water hits continue until either a later opaque hit or miss.
    shadowPayload.flags = 1u;
    shadowPayload.roughMetal = 0u;
    shadowPayload.emissionSss = 0u;
    shadowPayload.iorTransmission = 0u;
    shadowPayload.rayCone = 0u;
    return shadowPayload;
}

bool shadowRayTraceable(float3 origin, float3 dir, float tmax) {
    return rayTraceable(origin, dir) && tmax >= RAY_TMIN;
}

// What a shadow ray that cannot be traced says. A light that cannot be aimed at contributes nothing. An interval that
// is merely empty (the light sits closer than tmin) has nothing in it to block the light, which is what the trace used
// to report. A NaN distance lands here too, and that one stays dark.
VisibilityResult untracedVisibility(float3 origin, float3 dir, float tmax) {
    VisibilityResult untraced;
    bool emptyInterval = rayTraceable(origin, dir) && tmax < RAY_TMIN;
    untraced.transmittance = emptyInterval ? float3(1.0, 1.0, 1.0) : float3(0.0, 0.0, 0.0);
    untraced.waterHitT = -1.0;
    return untraced;
}

// The instances a shadow ray from the surface being shaded can hit. The payload still describes that surface: shadow
// traces use their own local payload (see makeShadowPayload), so the caller's copy survives every occlusion query in
// this shading pass. That is what lets one line here cover the sun NEE, RIS emitters, the held-item light's
// occlusion, fog and the above-blocks shadow in both raygens: a viewmodel surface asks for the player-free mask,
// everything else keeps the ordinary one.
uint shadowCullMask() {
    return (payload.flags & PAYLOAD_VIEWMODEL) != 0u ? CULL_VIEWMODEL_SHADOW : gv_secondaryCull;
}

public VisibilityResult visibility(float3 origin, float3 dir, float tmax) {
    return visibilityCulled(origin, dir, tmax, shadowCullMask());
}

// visibility() for the rays nearly every pixel fires: a surface's, the fog's, and those of a light in the hand. The
// indirect raygen normally run (world.rgen) follows these in the shader itself, which costs a copy of the code at
// every place that calls this and is far quicker: 4.5 ms of a 25 ms frame on an RTX 4050 (F8, 2026-12-23).
public VisibilityResult frequentVisibility(float3 origin, float3 dir, float tmax) {
    return frequentVisibilityCulled(origin, dir, tmax, shadowCullMask());
}

// The same with the instances given that can stop the ray, as visibilityCulled().
public VisibilityResult frequentVisibilityCulled(float3 origin, float3 dir, float tmax, uint cullMask) {
#if defined(CAUSTICA_INLINE_SHADOWS)
    if (shadowRayTraceable(origin, dir, tmax)) {
        return visibilityInline(makeRay(origin, RAY_TMIN, dir, tmax), cullMask);
    }
    return untracedVisibility(origin, dir, tmax);
#else
    return visibilityCulled(origin, dir, tmax, cullMask);
#endif
}

// A lit surface's shadow ray toward the lamp it chose, which the F8 test can leave out.
public VisibilityResult lampVisibility(float3 origin, float3 dir, float tmax) {
    if (worldFeature(worldPush, FEATURE_PROBE_NO_SURFACE_LAMP_RAY)) {
        VisibilityResult lit;
        lit.transmittance = float3(1.0, 1.0, 1.0);
        lit.waterHitT = -1.0;
        return lit;
    }
    return frequentVisibility(origin, dir, tmax);
}

#if defined(CAUSTICA_INLINE_SHADOWS)
// The shadow ray of visibilityCulled() followed in this shader itself: what this invocation holds need not be written to
// memory for the ray and read back after it, and no shader is called for what it meets. alpha.slang answers for
// each triangle, as it does for the any-hit shaders.
VisibilityResult visibilityInline(RayDesc ray, uint cullMask) {
    RayQuery<RAY_FLAG_ACCEPT_FIRST_HIT_AND_END_SEARCH> query;
    query.TraceRayInline(topLevelAS, RAY_FLAG_NONE, cullMask, ray);
    VisibilityResult result;
    result.transmittance = float3(1.0, 1.0, 1.0);
    result.waterHitT = -1.0;
    while (query.Proceed()) {
        RayCandidate hit;
        hit.instance = query.CandidateInstanceID();
        hit.geometry = query.CandidateGeometryIndex();
        hit.primitive = query.CandidatePrimitiveIndex();
        hit.barycentrics = query.CandidateTriangleBarycentrics();
        hit.t = query.CandidateTriangleRayT();
        hit.origin = ray.Origin;
        hit.dir = ray.Direction;
        hit.shadow = true;
        hit.light = true;
        hit.tag = hitFaultTag(hit.instance, hit.geometry, 0u);
        RayAnswer answer = atTriangle(pc, hit);
        if (answer.tints) {
            result.transmittance *= float3(answer.tint);
            if (answer.water) {
                result.waterHitT = nearerWater(result.waterHitT, hit.t);
            }
        }
        if (answer.stops) {
            query.CommitNonOpaqueTriangleHit();
        }
    }
    if (query.CommittedStatus() != COMMITTED_NOTHING) {
        result.transmittance = float3(0.0, 0.0, 0.0);
    }
    return result;
}
#endif

// Explicit instance-cull variant of visibility(); the held-item light uses CULL_HAND_LIGHT so the
// first-person viewmodel cannot occlude the very light it carries (see the constant's comment).
public VisibilityResult visibilityCulled(float3 origin, float3 dir, float tmax, uint cullMask) {
    // Vulkan requires an identical payload structure for every stage reachable by this trace. The shadow
    // path uses only albedo as accumulated transmittance and hitT as the nearest-water crossing.
    if (!shadowRayTraceable(origin, dir, tmax)) {
        return untracedVisibility(origin, dir, tmax);
    }
    Payload shadowPayload = makeShadowPayload();
    // Shadow SBT records run any-hit only for cutout/translucent/water. Cutout alpha-tests; translucent
    // and water tint shadowPayload.albedo and pass through. Solid blocks terminate traversal. There is no
    // closest shader worth executing. The lightweight guide miss clears the flags sentinel so this path
    // needs only ordinary TraceRay and no invocation-reorder capability.
    TraceRay(topLevelAS,
            RAY_FLAG_ACCEPT_FIRST_HIT_AND_END_SEARCH | RAY_FLAG_SKIP_CLOSEST_HIT_SHADER,
            cullMask, SBT_SHADOW, SBT_STRIDE_BUCKET, MISS_GUIDE,
            makeRay(origin, RAY_TMIN, dir, tmax), shadowPayload);
    VisibilityResult result;
    result.transmittance = shadowPayload.flags == 0u
            ? shadowPayload.albedo : float3(0.0, 0.0, 0.0);
    result.waterHitT = shadowPayload.hitT;
    return result;
}

// `valid` is false when the point projects behind the previous camera, where the perspective divide
// would otherwise manufacture an arbitrarily large NDC. Mirror images reach that case easily: a virtual
// image sits as far behind the reflector as the source is in front, so a reflection seen at a grazing
