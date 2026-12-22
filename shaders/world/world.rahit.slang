// Any-hit alpha/tint handling (alpha.slang decides). Radiance rays only invoke this for true alpha cutout and for
// water; shadow rays for cutout, translucent and water, so those can pass and tint sunlight without closest-hit.
// Accepted hits fall through to the closest-hit. Opaque entity geometry bypasses this shader; every
// alpha/transmissive material shares one non-opaque geometry and routes here through its SBT record.
//
// Radiance and shadow rays share the exact Payload ABI, as Vulkan requires for every stage reachable by
// a trace. Shadow traversal uses albedo.rgb as accumulated transmittance and hitT as the nearest-water
// crossing; radiance cutout paths do not touch either field.
import world_common;
import alpha;

[[vk::push_constant]] WorldPushConstants pc;

[shader("anyhit")]
void main(inout Payload payload, in BuiltInTriangleIntersectionAttributes attr) {
    RayCandidate hit;
    hit.instance = InstanceID();
    hit.geometry = GeometryIndex();
    hit.primitive = PrimitiveIndex();
    hit.barycentrics = attr.barycentrics;
    hit.t = RayTCurrent();
    hit.origin = WorldRayOrigin();
    hit.dir = WorldRayDirection();
    hit.shadow = (RayFlags() & RAY_FLAG_SKIP_CLOSEST_HIT_SHADER) != 0u;
    hit.light = hit.shadow || (payload.flags & PAYLOAD_SUN_MAP_RAY) != 0u;
    hit.tag = hitFaultTag(hit.instance, hit.geometry, payload.flags);

    // Compiled twice like world.rchit: world.rahit for terrain/LOD hit records, world_entity.rahit
    // (CAUSTICA_AHIT_ENTITY) for the entity records from SBT_ENTITY_OFFSET. Each keeps only the branch
    // its instances reach.
#if defined(CAUSTICA_AHIT_ENTITY)
    RayAnswer answer = atEntity(pc, hit);
#else
    RayAnswer answer = (hit.instance & (ENTITY_BIT | PARTICLE_BIT)) == DH_INSTANCE_KIND
            ? atDistantTerrain(pc, hit) : atTerrain(pc, hit);
#endif
    if (answer.tints) {
        payload.albedo *= answer.tint;
        if (answer.water) {
            payload.hitT = nearerWater(payload.hitT, hit.t);
        }
    }
    if (!answer.stops) {
        IgnoreHit();
    }
}
