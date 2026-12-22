// Any-hit alpha/tint handling. Radiance rays only invoke this for true alpha cutout. Shadow rays invoke it
// for cutout, translucent, and water buckets so those materials can pass/tint sunlight without closest-hit.
//  * terrain (per-section): InstanceID() indexes the section table → uv buffers, interpolate the atlas
//    UV, discard below the cutoff (leaves/grass/glass see-through).
//  * entity (ENTITY_BIT): InstanceID() (low bits) indexes the entity geometry table → interpolate the
//    entity UV, sample the per-prim bindless entity texture, discard transparent texels (so entity
//    cutout — hat/jacket overlays, eyes, capes, … — is see-through). Accepted hits fall through to the
//    closest-hit. Opaque entity geometry bypasses this shader; every alpha/transmissive material shares
//    one non-opaque geometry and routes here through its SBT record.
//
// Radiance and shadow rays share the exact Payload ABI, as Vulkan requires for every stage reachable by
// a trace. Shadow traversal uses albedo.rgb as accumulated transmittance and hitT as the nearest-water
// crossing; radiance cutout paths do not touch either field.
import world_common;
import math;

[[vk::push_constant]] WorldPushConstants pc;

[[vk::binding(2, 0)]] Sampler2D blockAlbedoAtlas;
[[vk::binding(0, 1)]] Sampler2D entityAlbedoTex[];

static const float ALPHA_CUTOFF = 0.5;        // terrain (matches the cutout block models)
// Entities: only discard near-fully-transparent texels. For enchantment glint this is exactly
// vanilla's own discard (rendertype glint shaders drop texels below 0.1) — glint texels above it are
// real, self-lit streak surfaces shaded by world.rchit's PRIM_GLINT branch.
static const float ENTITY_ALPHA_CUTOFF = 0.1;
// Faint baseline extinction added to every translucent hit regardless of its color, so perfectly clear
// glass/ice still dims a shadow ray a little instead of being fully invisible to it (real glass isn't a
// perfect transmitter either). Additive with the color-derived extinction below, not a floor/clamp — a
// tinted pane still absorbs its own color on top of this.
static const float TRANSLUCENT_NEUTRAL_EXTINCTION = 0.15;
static const float WATER_SHADOW_TINT = 0.5;

// Camera rays start on the near plane; a ray starting this close to the camera (blocks) counts as one below.
static const float ALPHA_DITHER_CAMERA_RADIUS = 0.25;

// Alpha threshold of this pixel for one stochastic layer (a translucent entity, particle, rain or glint
// triangle): the layer is kept where its coverage exceeds the threshold.
//
// The camera ray is traced twice: pass A writes the denoiser guides from it, pass B the radiance. Both must
// keep or skip a layer together, or the guides describe one surface and the colour another. Pass B's direction
// went through 16-bit packing, so its hit distance differs in the last bits and must not be hashed; the origin
// is handed over exactly.
//
// Within each 4x4 block of pixels the thresholds are the 16 ranks of an ordered pattern, so every block shows
// the right coverage in every frame and there is less grain than with white noise. Each block, layer and frame
// scrambles the pattern anew: two layers behind each other then line up differently from block to block,
// where one pattern for the whole layer would make their combined brightness flicker. This needs one hash per
// block, so the origin (different in every pixel) is left out for camera rays; bounce and shadow rays include
// it, which decorrelates them from the camera ray of the same pixel.
float alphaDitherThreshold(uint pid) {
    float3 origin = WorldRayOrigin();
    float3 fromCamera = origin - ConstPtr<WorldPush>(pc.worldPushAddr)[0].camOffset;
    uint3 o = dot(fromCamera, fromCamera) < ALPHA_DITHER_CAMERA_RADIUS * ALPHA_DITHER_CAMERA_RADIUS
            ? uint3(0u, 0u, 0u) : asuint(origin);
    uint2 pix = DispatchRaysIndex().xy;
    uint seed = pid * 1664525u
            ^ (InstanceID() & IDX_MASK) * 1013904223u
            ^ o.x * 73856093u ^ o.y * 19349663u ^ o.z * 83492791u
            ^ (pix.x >> 2u) * 1597334677u ^ (pix.y >> 2u) * 3812015801u
            ^ pc.frameIndex * 2654435761u;
    uint h = pcg(seed);
    // Bits 0-1 and 2-3 mirror the 4x4 ordered (Bayer) pattern, 4-7 rotate its ranks, 8-31 place the threshold
    // inside its rank.
    uint x = (pix.x ^ h) & 3u;
    uint y = (pix.y ^ (h >> 2u)) & 3u;
    uint z = x ^ y;
    uint rank = ((z & 1u) << 3u) | ((y & 1u) << 2u) | (z & 2u) | (y >> 1u);
    return (float((rank + (h >> 4u)) & 15u) + float(h >> 8u) * (1.0 / 16777216.0)) * (1.0 / 16.0);
}

// Exact per-section vanilla-terrain readiness test for the DH/Voxy hand-off. The mask is serialized
// per frame by RtTerrain.writeDistantReadyMask into the WorldPush BDA ring; a zero address (or a
// stale magic) suppresses nothing, so the LOD proxy stays visible until real terrain is published.
bool vanillaRtSectionReady(float3 hitPos) {
    uint64_t maskAddr = pc.dhReadyMaskAddr;
    if (maskAddr == 0) {
        return false;
    }
    ConstPtr<uint> mask = ConstPtr<uint>(maskAddr);
    if (mask[7] != 0x43535452u) { // "CSTR"
        return false;
    }
    int3 minBlock = int3(asint(mask[0]), asint(mask[1]), asint(mask[2]));
    uint3 size = uint3(mask[3], mask[4], mask[5]);
    // Probe just inside the surface along the ray. At a section boundary this selects the section
    // containing the solid represented by the LOD face rather than the empty section in front of it.
    int3 cell = int3(floor((hitPos + WorldRayDirection() * 0.01 - float3(minBlock)) / 16.0));
    if (any(cell < int3(0, 0, 0)) || any(cell >= int3(size))) {
        return false;
    }
    uint bit = (uint(cell.y) * size.z + uint(cell.z)) * size.x + uint(cell.x);
    uint word = bit >> 5;
    return word < mask[6] && (mask[8 + word] & (1u << (bit & 31u))) != 0u;
}

[shader("anyhit")]
void main(inout Payload payload, in BuiltInTriangleIntersectionAttributes attr) {
    // Captured before anything rewrites payload.flags: what a refused index reports about this hit.
    uint guardTag = hitFaultTag(InstanceID(), GeometryIndex(), payload.flags);
    uint pid = PrimitiveIndex();
    float2 attribs = attr.barycentrics;
    float3 bary = float3(1.0 - attribs.x - attribs.y, attribs.x, attribs.y);

    uint instanceKind = InstanceID() & (ENTITY_BIT | PARTICLE_BIT);
    // Compiled twice like world.rchit: world.rahit for terrain/LOD hit records, world_entity.rahit
    // (CAUSTICA_AHIT_ENTITY) for the entity records from SBT_ENTITY_OFFSET. Each keeps only the branch
    // its instances reach; what runs for any instance is unchanged.
#if !defined(CAUSTICA_AHIT_ENTITY)
    if (instanceKind == DH_INSTANCE_KIND) {
        float3 hitPos = WorldRayOrigin() + WorldRayDirection() * RayTCurrent();
        if (vanillaRtSectionReady(hitPos)) {
            // Suppress this exact LOD section only after its real RT replacement is published, so the
            // transition ring never shows a hole or double geometry.
            IgnoreHit();
            return;
        }

        uint4 hitLimits = ConstPtr<WorldPush>(pc.worldPushAddr)[0].hitTableLimits;
        if (!hitIndexInRange(pc.worldPushAddr, HIT_FAULT_LOD_INSTANCE, InstanceID() & IDX_MASK,
                             hitLimits.y, guardTag)) {
            IgnoreHit();
            return;
        }
        Section sec = ConstPtr<Section>(pc.dhTableAddr)[InstanceID() & IDX_MASK];
        uint tri = pid + sec.triBase[GeometryIndex() & 3u];
        if (!hitIndexInRange(pc.worldPushAddr, HIT_FAULT_LOD_PRIM, tri, sec.primCount, guardTag)) {
            IgnoreHit();
            return;
        }
        TerrainPrim pr = ConstPtr<TerrainPrim>(sec.primAddr)[tri];
        bool shadowRay = (RayFlags() & RAY_FLAG_SKIP_CLOSEST_HIT_SHADER) != 0u;
        uint dhSurface = uint(pr.tint.w + 0.5);
        if (dhSurface == DH_SURFACE_WATER && shadowRay) {
            payload.albedo *= half3(lerp(float3(1.0, 1.0, 1.0), pr.tint.rgb, WATER_SHADOW_TINT));
            payload.hitT = payload.hitT < 0.0 ? RayTCurrent() : min(payload.hitT, RayTCurrent());
            IgnoreHit();
            return;
        }
        if ((dhSurface == DH_SURFACE_GLASS || dhSurface == DH_SURFACE_EMISSIVE_GLASS) && shadowRay) {
            float opticalAlpha = clamp(asfloat(dhSurface == DH_SURFACE_EMISSIVE_GLASS
                    ? pr.aux1 : pr.aux0), 0.04, 0.80);
            payload.albedo *= half3(glassTransmissionFilter(pr.tint.rgb, opticalAlpha) * 0.94);
            IgnoreHit();
            return;
        }
        return;
    }
#endif
#if defined(CAUSTICA_AHIT_ENTITY)
    if (instanceKind != 0u) {
        uint4 hitLimits = ConstPtr<WorldPush>(pc.worldPushAddr)[0].hitTableLimits;
        if (!hitIndexInRange(pc.worldPushAddr, HIT_FAULT_ENTITY_INSTANCE, InstanceID() & IDX_MASK,
                             hitLimits.z, guardTag)) {
            IgnoreHit();
            return;
        }
        EntityGeom g = ConstPtr<EntityGeom>(pc.entityTableAddr)[InstanceID() & IDX_MASK];
        pid += g.triBase[GeometryIndex() & 1u];
        if (!hitIndexInRange(pc.worldPushAddr, HIT_FAULT_ENTITY_PRIM, pid, g.triCount, guardTag)) {
            IgnoreHit();
            return;
        }
        ConstPtr<uint> indices = ConstPtr<uint>(g.idxAddr);
        ConstPtr<float2> uvs = ConstPtr<float2>(g.uvAddr);
        uint i0 = indices[3u * pid + 0u];
        uint i1 = indices[3u * pid + 1u];
        uint i2 = indices[3u * pid + 2u];
        float2 uv = bary.x * uvs[i0] + bary.y * uvs[i1] + bary.z * uvs[i2];
        Prim epr = ConstPtr<Prim>(g.primAddr)[pid];
        int texSlot = int(epr.tint.w + 0.5);
        // Zero-initialised: only ENTITY_BIT instances carry a material record, and every read below is
        // gated on that kind. An explicit value keeps the SPIR-V free of OpUndef and satisfies Slang's
        // definite-assignment check (E41035), which newer compilers report under -warnings-as-errors.
        MaterialHeader materialHeader = (MaterialHeader)0;
        bool stochasticAlpha = false;
        if (instanceKind == ENTITY_BIT) {
            materialHeader = ConstPtr<MaterialHeader>(pc.materialTableAddr)[safeMaterialId(epr.materialId, pc.restirModePacked)];
            stochasticAlpha = (materialHeader.features & MATERIAL_FEATURE_STOCHASTIC_ALPHA) != 0u;
        }
        // Enchantment glint (PRIM_GLINT): the whole streak pattern scrolls with time — vanilla's
        // per-frame TextureMat. Sample the SAME scrolled UV world.rchit shades with (glintScrolledUv),
        // so the coverage gate and the shading agree on the moving pattern; a static mask over a
        // scrolling colour would freeze the streak shapes and kill the animation.
        float2 sampleUv = uv;
        if (instanceKind == ENTITY_BIT && (epr.flags & PRIM_GLINT) != 0u) {
            WorldPush worldPush = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
            float glintTime = worldPush.waterParams.w; // per-frame animation clock (same as portals)
            sampleUv = glintScrolledUv(materialHeader, uv, glintTime);
        }
        float4 texel = entityAlbedoTex[NonUniformResourceIndex(safeTextureSlot(texSlot, pc.debugViewPacked))].SampleLevel(sampleUv, 0.0);
        // aux0 stores a float coverage multiplier written by RtEntityCapture. For enchantment glint
        // this is 1.0 — the glint is special-captured (PRIM_GLINT) and its coverage is derived below
        // from the texel's BRIGHTNESS (26.x glint textures have no alpha channel; see the glint branch
        // in the gate), so the armour/body shows through where the texture is dark.
        //
        // How a zero in this lane is read depends on the instance kind, because the two kinds disagree
        // about what a zero MEANS:
        //
        //  * Model geometry (ENTITY_BIT) inherits its alpha byte from whatever vertex colour the model
        //    supplied, and some submit paths use 0 as a "no tint" sentinel rather than as transparency
        //    (the FRAPI block-model path averages the quad's vertex colours through unchanged). Reading
        //    that literally would make solid geometry — a falling block, a moving piston — vanish, so
        //    the historical "0 means opaque" reading is kept here.
        //
        //  * Particles and weather sheets (PARTICLE_BIT) get their alpha from vanilla's own per-particle
        //    /per-column blend weight, which is a real, authoritative coverage. Zero means invisible.
        //
        // Conflating the two is what blanked the screen when a storm began. Rain coverage is
        // columnAlpha * visualIntensity * rainDensity, and vanilla's rain level ramps over ~5 seconds,
        // so the product starts every storm in the range where the 8-bit alpha byte still rounds to
        // zero. Every column in that window took the "0 means opaque" branch and drew at FULL strength:
        // roughly the first second of the ramp was a downpour at maximum density, which then vanished
        // into the correct light rain the moment the byte reached 1. Symmetrically, the storm ending
        // walked back down into the same window and flashed the full sheet again before clearing.
        //
        // Note the flash was independent of the density option — at rainDensity 0.2 the product just
        // takes slightly longer to leave the dead zone, so the burst lasted marginally longer while
        // looking exactly as heavy. That is the giveaway that the option was never being ignored: the
        // flash is this branch overriding it with 1.0, not the multiplier failing to apply.
        bool particleKind = instanceKind == PARTICLE_BIT;
        bool weatherSheet = particleKind && (epr.flags & PRIM_WEATHER) != 0u;
        float primCoverage = clamp(asfloat(epr.aux0), 0.0, 1.0);
        if (!particleKind && epr.aux0 == 0u) {
            primCoverage = 1.0;
        }
        bool glint = instanceKind == ENTITY_BIT && (epr.flags & PRIM_GLINT) != 0u;
        if (glint) {
            // 26.x glint textures carry NO alpha channel (the armour glint is a plain grayscale map,
            // so texel.a is 1.0 everywhere and vanilla's "discard alpha < 0.1" never fires). The
            // overlay look comes from the pipeline's additive blend (BlendFunction.GLINT = SRC_COLOR,
            // ONE → dst + src^2): the pattern lives in the texture's BRIGHTNESS, not its alpha.
            // Reproduce that as per-texel stochastic coverage — the texel's own brightness decides how
            // often a ray shades the shimmer instead of falling through to the armour: dark texels
            // stay mostly transparent, bright texels show the streak. (Packs that DO supply an alpha
            // mask are handled too: alpha multiplies the brightness, so transparent texels stay
            // transparent.)
            //
            // Vanilla additionally gates the glint to the ARMOUR SURFACE with an EQUAL depth test:
            // the armour pass wrote depth only where the armour texture is opaque, so the glint never
            // draws over the bare body/legs. Reproduce that here — the collector records the armour
            // texture slot in aux1 (the armour layer's submission immediately precedes its glint):
            // wherever that armour texture is transparent (alpha < 0.1, the same cutoff the armour
            // cutout uses), discard the glint and let the ray fall through to the body beneath.
            // `uv` is the unscrolled model UV, which is exactly the armour texture's UV (both passes
            // render the same model geometry).
            bool armourOpaque = true;
            if (epr.aux1 != 0u) {
                int armourSlot = asint(epr.aux1);
                float4 armourTexel = entityAlbedoTex[NonUniformResourceIndex(safeTextureSlot(armourSlot, pc.debugViewPacked))].SampleLevel(uv, 0.0);
                armourOpaque = armourTexel.a >= 0.1;
            }
            if (armourOpaque) {
                float glintCoverage = clamp(texel.a * max(max(texel.r, texel.g), texel.b), 0.0, 1.0);
                if (alphaDitherThreshold(pid) >= glintCoverage) {
                    IgnoreHit();
                }
            } else {
                IgnoreHit();
            }
        } else if (weatherSheet) {
            // Weather alpha is a blend weight, not a binary cutout. Always dither it even when a
            // resource pack's rain sprite did not advertise stochastic alpha: rejected samples see the
            // scene behind the streak, accepted samples get a tiny refractive droplet highlight in
            // raygen, so rain reads as translucent water instead of opaque blue bars.
            if (alphaDitherThreshold(pid) >= clamp(texel.a * primCoverage, 0.0, 1.0)) {
                IgnoreHit();
            }
        } else if (stochasticAlpha) {
            if (alphaDitherThreshold(pid) >= clamp(texel.a * primCoverage, 0.0, 1.0)) {
                IgnoreHit();
            }
        } else if (texel.a * primCoverage < ENTITY_ALPHA_CUTOFF) {
            IgnoreHit();
        }

        // Radiance rays accept the surface and continue to closest-hit. Shadow rays use the same material
        // model here so entity dielectrics transmit instead of becoming opaque shadow blockers.
        bool shadowRay = (RayFlags() & RAY_FLAG_SKIP_CLOSEST_HIT_SHADER) != 0u;
        if (instanceKind == ENTITY_BIT && shadowRay && materialHeader.model == MATERIAL_DIELECTRIC) {
            float3 tint = lerp(float3(1.0, 1.0, 1.0),
                    srgbToLinear(texel.rgb) * epr.tint.rgb, texel.a);
            payload.albedo *= half3(tint * clamp(materialHeader.params.w, 0.0, 1.0));
            IgnoreHit();
        }
        if (instanceKind == ENTITY_BIT && shadowRay && materialHeader.model == MATERIAL_WATER) {
            float3 tint = srgbToLinear(texel.rgb) * epr.tint.rgb;
            payload.albedo *= half3(lerp(float3(1.0, 1.0, 1.0), tint, WATER_SHADOW_TINT)
                    * clamp(materialHeader.params.w, 0.0, 1.0));
            payload.hitT = payload.hitT < 0.0 ? RayTCurrent() : min(payload.hitT, RayTCurrent());
            IgnoreHit();
        }
        return;
    }
    // Unreachable: only entity, particle and viewmodel instances carry SBT_ENTITY_OFFSET.
    return;
#else

    uint4 hitLimits = ConstPtr<WorldPush>(pc.worldPushAddr)[0].hitTableLimits;
    if (!hitIndexInRange(pc.worldPushAddr, HIT_FAULT_TERRAIN_INSTANCE, InstanceID(), hitLimits.x, guardTag)) {
        IgnoreHit();
        return;
    }
    Section sec = ConstPtr<Section>(pc.tableAddr)[InstanceID()];
    uint bucket = GeometryIndex() & 3u;
    uint tri = pid + sec.triBase[bucket];
    if (!hitIndexInRange(pc.worldPushAddr, HIT_FAULT_TERRAIN_PRIM, tri, sec.primCount, guardTag)) {
        IgnoreHit();
        return;
    }

    // Water radiance rays use a closest-hit-only SBT record. Shadow rays run this record: tint sunlight by
    // the biome water color, then keep walking so submerged terrain is lit by colored transmission.
    if (bucket == BUCKET_WATER) {
        // Loaded-chunk water radiance rays now reach any-hit too (the SBT enables it so the DH/Voxy
        // branch above can run its hand-off mask); accept them unchanged for closest-hit shading.
        if ((RayFlags() & RAY_FLAG_SKIP_CLOSEST_HIT_SHADER) == 0u) {
            return;
        }
        TerrainPrim pr = ConstPtr<TerrainPrim>(sec.primAddr)[tri];
        payload.albedo *= half3(lerp(float3(1.0, 1.0, 1.0), pr.tint.rgb, WATER_SHADOW_TINT));
        // Record the NEAREST water crossing (any-hit order is arbitrary) in the shadow payload's hitT
        // lane. For an underwater shading point this is the exit point of its sun shadow ray, where
        // world.rgen evaluates the wave-refraction caustic. visibility() seeds the -1 sentinel.
        payload.hitT = payload.hitT < 0.0 ? RayTCurrent() : min(payload.hitT, RayTCurrent());
        IgnoreHit();
    }

    // Translucent radiance rays use a closest-hit-only SBT record; shadow rays tint and pass through here.
    // This doesn't touch the atlas at all: a shadow ray only needs the pane's overall tint/opacity, so
    // MaterialHeader carries a precomputed whole-sprite average {r,g,b,a}; per-primitive biome tint is
    // applied here. The average is compiled once per resource epoch rather than copied per triangle.
    //
    // Modeled as Beer-Lambert absorption (matching the water medium in world.rgen): a per-channel
    // extinction derived from how dark the average is, scaled by the average alpha (how much of the
    // sprite is glass-colorant vs. see-through frame), so saturated panes darken transmitted light
    // non-linearly. Multiplying into payload.albedo compounds correctly across stacked panes.
    if (bucket == BUCKET_TRANSLUCENT) {
        TerrainPrim pr = ConstPtr<TerrainPrim>(sec.primAddr)[tri];
        MaterialHeader materialHeader = ConstPtr<MaterialHeader>(pc.materialTableAddr)[safeMaterialId(pr.materialId, pc.restirModePacked)];
        float3 avgColor = max(materialHeader.average.rgb * pr.tint.rgb,
                float3(1.0e-3, 1.0e-3, 1.0e-3));
        float3 colorExtinction = max(-log(avgColor), float3(0.0, 0.0, 0.0));
        // The neutral floor is a flat per-hit dimming, NOT scaled by alpha: vanilla clear glass has a low
        // natural alpha, so folding it into the alpha-scaled term crushed it to near-zero for exactly the
        // white/clear-glass case it's meant to cover.
        payload.albedo *= half3(exp(-colorExtinction * materialHeader.average.a - TRANSLUCENT_NEUTRAL_EXTINCTION));
        IgnoreHit();
    }

    // Cutout geometry: alpha from the atlas. PrimitiveIndex() restarts at 0 per geometry, so re-add this
    // bucket's triangle base to index the section's packed corner-UV array (3 UVs per triangle).
    ConstPtr<float2> uvs = ConstPtr<float2>(sec.uvAddr);
    float2 uv = bary.x * uvs[3u * tri + 0u] + bary.y * uvs[3u * tri + 1u] + bary.z * uvs[3u * tri + 2u];
    if (blockAlbedoAtlas.SampleLevel(uv, 0.0).a < ALPHA_CUTOFF) {
        IgnoreHit();
    }
#endif
}
