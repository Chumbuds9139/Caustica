// Closest-hit shader: writes what a ray sees at the triangle it stops at into the payload. Lighting is deferred to raygen.
//
// Terrain is shaded by surface.slang. Entities, items and particles are
// shaded here: InstanceID() names the entity geometry table entry, a BDA array reached from the push constants.
import world_common;
import math;
import alpha;
import surface;
#if defined(CAUSTICA_CHIT_ENTITY)
import portals;
#endif

[[vk::push_constant]] WorldPushConstants pc;

#if defined(CAUSTICA_CHIT_ENTITY)
// Vanilla's hurt/death red flash and creeper white flash (PRIM_OVERLAY_*): what they add to the surface's colour, in
// sRGB, and in w the share of its own colour the surface keeps. entity.fsh mixes the two before the lightmap.
float4 entityOverlay(uint flags) {
    // OverlayTexture's alpha bytes: 178 for the red rows, (int)((1 - u/15 * 0.75) * 255) for the white.
    if ((flags & PRIM_OVERLAY_RED) != 0u) {
        return float4(1.0 - 178.0 / 255.0, 0.0, 0.0, 178.0 / 255.0);
    }
    float white = float((flags >> PRIM_OVERLAY_WHITE_SHIFT) & 15u);
    float keep = floor((1.0 - white / 15.0 * 0.75) * 255.0) / 255.0;
    return float4(1.0 - keep, 1.0 - keep, 1.0 - keep, keep);
}

// ---- Light the display asks for ------------------------------------------------------------------
//
// Some of what vanilla draws on a mob or an item is there to be noticed, in a cave as at noon: the flash of a hurt
// mob, glow ink, the enchantment glint. Lit by the scene like everything else it drowns in the first shadow, and with a
// fixed light of its own it blinds in the dark, where the exposure is high. So these get light by what the display
// makes of it (WorldPush.glint.w = the light it shows as white). Only for rays the eye looks along.

// How bright glow ink is, of white.
static const float FULL_BRIGHT_LIGHT = 0.7;
// How much of its colour the flash of a hurt mob shows with no light on it: full light would outshine the scene.
static const float FLASH_LIGHT = 0.4;
// The most a glowing mob shows of its own light, of white, times its glow squared: an allay keeps its face in the dark
// (it was one white patch), a blaze still dazzles, and eyes shine. What it lights up around it gets all of its light.
static const float GLOW_SEEN = 17.0;

// ---- Enchantment glint --------------------------------------------------------------------------

// A smooth read through the sharp, repeating sampler of the entity textures.
float3 smoothTexel(Sampler2D t, float2 uv) {
    float2 size = texSizePx(t);
    float2 at = uv * size - 0.5;
    float2 blend = frac(at);
    float2 a = (floor(at) + 0.5) / size;
    float2 b = a + 1.0 / size;
    return lerp(lerp(t.SampleLevel(a, 0.0).rgb, t.SampleLevel(float2(b.x, a.y), 0.0).rgb, blend.x),
            lerp(t.SampleLevel(float2(a.x, b.y), 0.0).rgb, t.SampleLevel(b, 0.0).rgb, blend.x), blend.y);
}

// What vanilla's glint adds to the picture at one point of a surface, whatever the light there: the square of the
// texture's colour (BlendFunction.GLINT), in sRGB like the picture it is added to. The texture is scaled, turned by
// ten degrees and moved over the surface (TextureTransform.setupGlintTexturing). Here it starts at the corner of the
// surface's own sprite, so that all layers of a patterned shield show the same part of it.
float3 enchantmentGlint(Prim pr, MaterialHeader header, float2 uv, float4 glint) {
    uint size = pr.aux1 >> 16u;
    float2 p = (uv - header.albedoUv.xy) * (size == GLINT_ARMOUR ? 0.16 : size == GLINT_ENTITY ? 0.5 : 8.0);
    static const float COS_10 = 0.98480775, SIN_10 = 0.17364818;
    p = float2(COS_10 * p.x - SIN_10 * p.y, SIN_10 * p.x + COS_10 * p.y) + glint.xy;
    int slot = int(pr.aux1 & 0xffffu);
    float3 texel = smoothTexel(entityAlbedoTex[NonUniformResourceIndex(safeTextureSlot(slot, pc.debugViewPacked))], p)
            * glint.z;
    return texel * texel;
}

#endif

[shader("closesthit")]
void main(inout Payload payload, in BuiltInTriangleIntersectionAttributes attr) {
    // Taken before anything rewrites payload.flags, which `tag` reports with an index the tables refuse.
    RayCandidate hit;
    hit.instance = InstanceID();
    hit.geometry = GeometryIndex();
    hit.primitive = PrimitiveIndex();
    hit.barycentrics = attr.barycentrics;
    hit.t = RayTCurrent();
    hit.origin = WorldRayOrigin();
    hit.dir = WorldRayDirection();
    hit.shadow = false;
    hit.light = false;
    hit.tag = hitFaultTag(hit.instance, hit.geometry, payload.flags);

    // This source compiles to two closest-hit shaders. The SBT routes every instance by kind: terrain
    // sections and DH/Voxy LODs use hit records from 0 (world.rchit), entities, particles and the
    // viewmodel from SBT_ENTITY_OFFSET (world_entity.rchit, CAUSTICA_CHIT_ENTITY). Each variant keeps
    // only the branches its instances can reach, so neither pays the register cost of the other's
    // shading code; for any instance the code that runs is exactly what the single shader ran.
#if !defined(CAUSTICA_CHIT_ENTITY)
    // A sun map ray only wants to know how far the light gets. (Mobs and items shade as usual: few of these rays meet
    // them.)
    if ((payload.flags & PAYLOAD_SUN_MAP_RAY) != 0u) {
        payload.hitT = hit.t;
        payload.flags = unshadedTerrain(hit);
        return;
    }
    shadeTerrain(pc, hit, HitTriangleVertexPosition(0), HitTriangleVertexPosition(1), HitTriangleVertexPosition(2),
            payload);
#else
    float2 attribs = hit.barycentrics;
    uint rayCone = payload.rayCone;
    // Camera and mirror-chain rays carry PAYLOAD_SHOW_CELESTIAL; diffuse continuation rays do not. Read
    // before anything below rewrites payload.flags with the hit's material bits.
    bool cameraOrMirrorRay = (payload.flags & PAYLOAD_SHOW_CELESTIAL) != 0u;

    // Particle billboard: same geom-table/UV/bindless-atlas path as entities. Albedo is atlas texel *
    // per-particle colour; raygen treats material 2 as a primary-visible diffuse receiver with no
    // specular response; flames, sparks, fireflies and the like add their own light (RtParticleGlow). Reached only by the primary ray (instance mask 0x02). Cutout: rahit.
    if ((InstanceID() & PARTICLE_BIT) != 0u) {
        uint idx = InstanceID() & IDX_MASK;
        uint4 hitLimits = ConstPtr<WorldPush>(pc.worldPushAddr)[0].hitTableLimits;
        if (!hitIndexInRange(pc.worldPushAddr, HIT_FAULT_ENTITY_INSTANCE, idx, hitLimits.z, hit.tag)) {
            return; // payload untouched: raygen reads the miss sentinel
        }
        EntityGeom g = ConstPtr<EntityGeom>(pc.entityTableAddr)[idx];
        uint pid = PrimitiveIndex() + entityTriBase(pc.entityTableAddr, idx, GeometryIndex());
        if (!hitIndexInRange(pc.worldPushAddr, HIT_FAULT_ENTITY_PRIM, pid, g.triCount, hit.tag)) {
            return;
        }
        Prim pr = ConstPtr<Prim>(g.primAddr)[pid];
        ConstPtr<uint> ib = ConstPtr<uint>(g.idxAddr);
        ConstPtr<float2> uvb = ConstPtr<float2>(g.uvAddr);
        uint p0 = ib[3u * pid + 0u];
        uint p1 = ib[3u * pid + 1u];
        uint p2 = ib[3u * pid + 2u];
        float3 pbary = float3(1.0 - attribs.x - attribs.y, attribs.x, attribs.y);
        float2 puv = pbary.x * uvb[p0] + pbary.y * uvb[p1] + pbary.z * uvb[p2];
        int pslot = int(pr.tint.w + 0.5);
        float3x3 o2w = (float3x3)ObjectToWorld3x4();
        float3 pp0 = mul(o2w, HitTriangleVertexPosition(0));
        float3 pp1 = mul(o2w, HitTriangleVertexPosition(1));
        float3 pp2 = mul(o2w, HitTriangleVertexPosition(2));
        float particleLod = textureLod(rayConeTexelScale(rayCone, hit.t, texSizePx(entityAlbedoTex[NonUniformResourceIndex(safeTextureSlot(pslot, pc.debugViewPacked))]),
                pp0, pp1, pp2, uvb[p0], uvb[p1], uvb[p2]));
        float3 pn = normalize(pr.normal.xyz);
        if (dot(pn, WorldRayDirection()) > 0.0) {
            pn = -pn;
        }
        float4 particleTexel = entityAlbedoTex[NonUniformResourceIndex(safeTextureSlot(pslot, pc.debugViewPacked))].SampleLevel(puv, particleLod);
        bool weatherSheet = (pr.flags & PRIM_WEATHER) != 0u;
        bool snowSheet = (pr.flags & PRIM_WEATHER_SNOW) != 0u;
        // Rain columns and splash billboards are clear-water droplets, not blue paint: neutral near-white
        // albedo, with the sprite's alpha (times the capture coverage) acting as coverage. Snow is the
        // other kind of precipitation — a bright diffuse ice crystal — so it gets a near-white albedo too
        // and is shaded by the ordinary particle path rather than through the refractive droplet branch.
        payload.albedo = snowSheet
                ? half3(0.93h, 0.95h, 0.99h)
                : weatherSheet ? half3(0.90h, 0.94h, 0.97h)
                : half3(srgbToLinear(particleTexel.rgb) * pr.tint.rgb);
        float weatherCoverage = clamp(asfloat(pr.aux0) * particleTexel.a, 0.0, 1.0);
        payload.normal = half3(pn);
        payload.hitT = RayTCurrent();
        // Per-particle motion vector: interpolate the captured per-vertex displacement (uniform across
        // the billboard's verts) with the same indices/barycentrics as the UV. dispAddr == 0 falls back
        // to rigidDisp, which particles write as zero.
        if (g.dispAddr != 0) {
            ConstPtr<float4> pd = ConstPtr<float4>(g.dispAddr);
            payload.motionPrev = half3(pbary.x * pd[p0].xyz + pbary.y * pd[p1].xyz + pbary.z * pd[p2].xyz);
        } else {
            payload.motionPrev = half3(g.rigidDisp.xyz);
        }
        payload.f0 = half3(0.0h, 0.0h, 0.0h);
        // The particle roughness lane is otherwise unused. Weather carries the same alpha coverage the
        // any-hit gate applied, so raygen can make accepted hits faint and transmit the scene behind.
        float particleCoverage = weatherSheet ? weatherCoverage : 1.0;
        // A glowing particle fades out through its alpha, which is otherwise only a cutout here.
        float particleEmission = weatherSheet ? 0.0 : pr.normal.w * MATERIAL_DEFAULT_DYNAMIC_EMISSION_STRENGTH
                * clamp(asfloat(pr.aux0) * particleTexel.a, 0.0, 1.0);
        payloadSetPacked(payload, MATERIAL_PARTICLE, particleCoverage, 0.0, particleEmission, 0.0,
                1.0, 0.0, particleEmission > 0.0 ? EMISSION_SOURCE_UNIFORM : EMISSION_SOURCE_NONE);
        // Rain sheets are tagged at capture (RtWeatherCapture) and shaded as translucent refractive
        // droplets in raygen — the path tracer's light response was visibly breaking them. Snow shares
        // the capture and coverage rules but not the optics: it is a diffuse scatterer, so it carries
        // its own tag and raygen leaves the background behind the flake untouched.
        if (snowSheet) {
            payload.flags |= PAYLOAD_WEATHER_SNOW;
        } else if (weatherSheet) {
            payload.flags |= PAYLOAD_WEATHER;
        }
        return;
    }
    // Dynamic entities: instances with this custom-index flag bit carry real captured ModelPart
    // geometry; the low bits index the entity geometry table, not the section table.
    if ((InstanceID() & ENTITY_BIT) != 0u) {
        uint eidx = InstanceID() & ~ENTITY_BIT;
        uint4 hitLimits = ConstPtr<WorldPush>(pc.worldPushAddr)[0].hitTableLimits;
        if (!hitIndexInRange(pc.worldPushAddr, HIT_FAULT_ENTITY_INSTANCE, eidx, hitLimits.z, hit.tag)) {
            return; // payload untouched: raygen reads the miss sentinel
        }
        EntityGeom g = ConstPtr<EntityGeom>(pc.entityTableAddr)[eidx];
        uint pid = PrimitiveIndex() + entityTriBase(pc.entityTableAddr, eidx, GeometryIndex());
        if (!hitIndexInRange(pc.worldPushAddr, HIT_FAULT_ENTITY_PRIM, pid, g.triCount, hit.tag)) {
            return;
        }
        Prim pr = ConstPtr<Prim>(g.primAddr)[pid];
        // Rigid-reuse instances (still / spinning entities re-referencing a cached BLAS) carry a real
        // rotation in the instance transform; per-frame-built entities are identity. The cached prim
        // normal (and the TBN source positions below) are object-space — rotate them into world space.
        // Identity/translation instances make this a no-op.
        float3x3 entityO2w = (float3x3)ObjectToWorld3x4();
        // Orient the geometric normal toward the viewer first (so the _n TBN is built in the right
        // hemisphere — same fix as terrain).
        float3 vdir = -WorldRayDirection();
        float3 n = normalize(mul(entityO2w, pr.normal.xyz));
        bool entering = dot(WorldRayDirection(), n) < 0.0;
        if (dot(n, vdir) < 0.0) {
            n = -n;
        }
        // Interpolate the captured entity-texture UV (same scheme as terrain) and sample the bindless
        // per-type texture; tint.rgb is the model colour multiplier (white for most, tinted for sheep/…).
        ConstPtr<uint> eidxBuf = ConstPtr<uint>(g.idxAddr);
        ConstPtr<float2> euv = ConstPtr<float2>(g.uvAddr);
        uint e0 = eidxBuf[3u * pid + 0u];
        uint e1 = eidxBuf[3u * pid + 1u];
        uint e2 = eidxBuf[3u * pid + 2u];
        float3 ebary = float3(1.0 - attribs.x - attribs.y, attribs.x, attribs.y);
        float2 euvCoord = ebary.x * euv[e0] + ebary.y * euv[e1] + ebary.z * euv[e2];
        int texSlot = int(pr.tint.w + 0.5);
        float3 ep0 = mul(entityO2w, HitTriangleVertexPosition(0));
        float3 ep1 = mul(entityO2w, HitTriangleVertexPosition(1));
        float3 ep2 = mul(entityO2w, HitTriangleVertexPosition(2));
        float entityScale = rayConeTexelScale(rayCone, hit.t, texSizePx(entityAlbedoTex[NonUniformResourceIndex(safeTextureSlot(texSlot, pc.debugViewPacked))]),
                ep0, ep1, ep2, euv[e0], euv[e1], euv[e2]);
        float entityLod = textureLod(entityScale);
        MaterialHeader header = ConstPtr<MaterialHeader>(pc.materialTableAddr)[safeMaterialId(pr.materialId, pc.restirModePacked)];
        uint material = header.model;
        // The ray-traced first-person viewmodel (RtViewmodel) is tagged per geometry, not per instance kind,
        // so it inherits every entity material path above. Two things differ: a held glass/ice block or water
        // bucket stays opaque instead of refracting the world it is drawn over (and thereby reaches the POM
        // branch, which only runs on opaque geometry — parallax on the block in your hand is the point of the
        // whole feature), and the payload carries PAYLOAD_VIEWMODEL so raygen layers it above the blocks it
        // clips into and its own shadow rays ignore the player.
        bool viewmodelGeom = (g.flags & ENTITY_GEOM_VIEWMODEL) != 0u;
        if (viewmodelGeom && (material == MATERIAL_DIELECTRIC || material == MATERIAL_WATER)) {
            material = MATERIAL_OPAQUE;
        }
        // Portal surfaces captured through the entity/block-entity path (EndPortalRenderer's quad, or a
        // held/displayed nether portal block): the same dedicated procedural shading as terrain portals,
        // so the flat end_portal texture never shows. The collector stamps TERRAIN_PRIM_PORTAL_* into
        // the entity prim's flags lane and forces the opaque bucket.
        if ((pr.flags & (TERRAIN_PRIM_PORTAL_NETHER | TERRAIN_PRIM_PORTAL_END)) != 0u) {
            WorldPush worldPush = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
            float portalTime = worldPush.waterParams.w; // per-frame animation clock (seconds, wrapped)
            float3 portalColor;
            float portalEmission;
            if ((pr.flags & TERRAIN_PRIM_PORTAL_END) != 0u) {
                float3 nightSky = endPortalNightSky(WorldRayDirection(), portalTime,
                        worldPush.celestial);
                portalColor = nightSky * END_PORTAL_BRIGHTNESS;
                portalEmission = luminance(nightSky) * END_PORTAL_EMISSION;
            } else {
                // Nether swirl on entity-held portal blocks: same in-sprite scroll as terrain.
                float2 localUv = (euvCoord - header.albedoUv.xy) * header.albedoUv.zw;
                float2 scrolled = frac(localUv + float2(portalTime * NETHER_PORTAL_SCROLL_U,
                        portalTime * NETHER_PORTAL_SCROLL_V));
                float2 swirlUv = header.albedoUv.xy + scrolled / header.albedoUv.zw;
                float4 swirlTexel = entityAlbedoTex[NonUniformResourceIndex(safeTextureSlot(texSlot, pc.debugViewPacked))].SampleLevel(swirlUv, 0.0);
                float3 swirl = srgbToLinear(swirlTexel.rgb) * pr.tint.rgb * (0.35 + 0.65 * swirlTexel.a);
                portalColor = swirl;
                portalEmission = luminance(swirl) * NETHER_PORTAL_EMISSION;
            }
            payload.albedo = half3(portalColor);
            payload.normal = half3(n);
            payload.hitT = RayTCurrent();
            payload.motionPrev = half3(0.0h, 0.0h, 0.0h);
            payload.f0 = half3(0.04h, 0.04h, 0.04h);
            payloadSetPacked(payload, MATERIAL_OPAQUE, 0.6, 0.0, portalEmission, 0.0,
                    1.0, 0.0, EMISSION_SOURCE_UNIFORM);
            payloadSetDielectric(payload, MATERIAL_OPAQUE, entering);
            // The End portal is fully unlit (like the terrain portal): raygen adds only its own
            // emission and ends the path, and the zero F0 guarantees no specular response — a
            // nearby torch can neither glint on nor illuminate the starfield. The Nether portal
            // keeps the ordinary lit surface above.
            if ((pr.flags & TERRAIN_PRIM_PORTAL_END) != 0u) {
                payload.f0 = half3(0.0h, 0.0h, 0.0h);
                payload.flags |= PAYLOAD_UNLIT;
            }
            if (viewmodelGeom) {
                payload.flags |= PAYLOAD_VIEWMODEL;
            }
            return;
        }
        // POM on the opaque entity BLAS geometry only; cutout/translucent entities keep the exact UV
        // whose alpha the any-hit shader already validated (block-entity models like chests are opaque).
        // Entity textures are model atlases, so the height walk may not tile out of the sprite.
        ParallaxHit entityParallax = parallaxFlat(euvCoord, n);
        if (GeometryIndex() == 0u && material == MATERIAL_OPAQUE) {
            entityParallax = parallaxTrace(pc, hit, header, euvCoord, entityScale, n, ep0, ep1, ep2,
                    euv[e0], euv[e1], euv[e2], vdir, false, 0u);
            euvCoord = entityParallax.uv;
        }
        float4 entityTexel = entityAlbedoTex[NonUniformResourceIndex(safeTextureSlot(texSlot, pc.debugViewPacked))].SampleLevel(euvCoord, entityLod);
        bool added = (pr.flags & PRIM_ADDED) != 0u;
        if (added) {
            entityTexel.rgb /= max(1.0e-3, addedStrength(float4(entityTexel.rgb, 1.0)));
        }
        float3 entityRgb = srgbToLinear(entityTexel.rgb);
        float3 baseAlbedo = entityRgb * pr.tint.rgb;
        // The flash of a hurt mob and the glint are part of the surface's colour, for the light that falls on it, and
        // light of their own beside that, for the dark. Mixed in sRGB, so they read as vanilla's.
        bool seenByEye = material == MATERIAL_OPAQUE && cameraOrMirrorRay;
        float3 addedLight = float3(0.0, 0.0, 0.0); // of the light the display shows as white
        float4 overlay = entityOverlay(pr.flags);
        if (overlay.w < 1.0) {
            baseAlbedo = srgbToLinear(overlay.rgb + linearToSrgb(saturate(baseAlbedo)) * overlay.w);
            addedLight = srgbToLinear(overlay.rgb) * FLASH_LIGHT;
        }
        if ((pr.flags & PRIM_GLINT) != 0u && seenByEye) {
            float3 added = enchantmentGlint(pr, header, euvCoord, ConstPtr<WorldPush>(pc.worldPushAddr)[0].glint);
            baseAlbedo = srgbToLinear(min(linearToSrgb(baseAlbedo) + added, float3(1.0, 1.0, 1.0)));
            addedLight += srgbToLinear(added);
        }
        float3 albedo = material == MATERIAL_DIELECTRIC
                ? lerp(float3(1.0, 1.0, 1.0), baseAlbedo, entityTexel.a) : baseAlbedo;
        Surface surface = evaluateMaterial(pc, header, euvCoord, entityLod, albedo, n,
                ep0, ep1, ep2, euv[e0], euv[e1], euv[e2], vdir,
                header.params.x, header.params.y, pr.normal.w, material == MATERIAL_OPAQUE, entityRgb);
        if (seenByEye && added) {
            surface.emission = 0.0; // it comes with PRIM_FULL_BRIGHT
        } else if (seenByEye && (header.features & (MATERIAL_FEATURE_SPEC_EMISSION | MATERIAL_FEATURE_HEURISTIC_EMISSION)) == 0u) {
            surface.emission = min(surface.emission,
                    GLOW_SEEN * pr.normal.w * pr.normal.w * ConstPtr<WorldPush>(pc.worldPushAddr)[0].glint.w);
        }
        float3 faceNormal = n;
        // A column side wall is real geometry the normal map knows nothing about: it wins over the
        // mapped normal, which is authored for the face the column stands on.
        n = entityParallax.wall ? entityParallax.normal : surface.normal;

        payload.albedo = half3(albedo * surface.ao);
        uint cracks = g.flags >> ENTITY_CRACK_SHIFT;
        if (cracks != 0u) {
            payload.albedo = half3(underCracks(pc, cracks, frac(hit.origin + hit.dir * hit.t), faceNormal,
                    float3(payload.albedo), rayCone, hit.t));
        }
        payload.normal = half3(n);
        payload.hitT = RayTCurrent();
        // Per-vertex motion vector: interpolate the captured per-vertex displacement with the same
        // indices/barycentrics used for the UV above. Rotation and skeletal/lid animation use a
        // per-vertex buffer; pure whole-object translation is packed into rigidDisp with no buffer.
        if (g.dispAddr != 0) {
            ConstPtr<float4> dd = ConstPtr<float4>(g.dispAddr);
            payload.motionPrev = half3(ebary.x * dd[e0].xyz + ebary.y * dd[e1].xyz + ebary.z * dd[e2].xyz);
        } else {
            payload.motionPrev = half3(g.rigidDisp.xyz);
        }
        payload.f0 = half3(surface.f0);
        float emission = material == MATERIAL_OPAQUE ? surface.emission : 0.0;
        float sss = material == MATERIAL_OPAQUE ? surface.sss : 0.0;
        payloadSetPacked(payload, material, surface.roughness, surface.metalness,
                emission, sss, header.params.z, header.params.w,
                materialEmissionSource(header, emission));
        payload.flags |= PAYLOAD_DYNAMIC_ENTITY;
        bool fullBright = (pr.flags & PRIM_FULL_BRIGHT) != 0u;
        if (seenByEye && (fullBright || any(addedLight > 0.0))) {
            // Vanilla draws glow ink in its own colour whatever the light there, so nothing else lights it.
            float3 light = fullBright ? baseAlbedo * FULL_BRIGHT_LIGHT : addedLight;
            payload.iorTransmission = packRgb9e5(light * ConstPtr<WorldPush>(pc.worldPushAddr)[0].glint.w);
            payload.flags |= PAYLOAD_ADDED_LIGHT | (fullBright ? PAYLOAD_UNLIT : 0u);
        }
        payloadSetDielectric(payload, material, entering);
        if (viewmodelGeom) {
            payload.flags |= PAYLOAD_VIEWMODEL;
        }
        return;
    }
    // Unreachable: only entity, particle and viewmodel instances carry SBT_ENTITY_OFFSET.
    return;
#endif
}
