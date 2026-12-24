#version 460
#extension GL_EXT_ray_query : require

// The world border: vanilla's forcefield.png (stripes of one block, four of eight texels filled), drawn over the
// ray-traced picture and hidden by whatever a ray from the camera meets first, like the block outline.

layout(push_constant) uniform Push {
    mat4 curViewProj;
    vec3 camOffset;
    float seeThrough; // unused, as in block_outline.vert
    vec4 color;       // tint and strength
    float shift;      // 0..1, how far the stripes have moved
} pc;

layout(set = 0, binding = 0) uniform accelerationStructureEXT tlas;

layout(location = 0) in vec3 vCamRel;

layout(location = 0) out vec4 outColor;

const uint CULL_PRIMARY = 0x02u; // see block_outline.frag
const vec4 STRIPE_ALPHA = vec4(171.0, 156.0, 126.0, 60.0) / 255.0;
const vec4 STRIPE_GREY = vec4(201.0, 174.0, 179.0, 153.0) / 255.0;

void main() {
    // The terrain's origin is moved by whole blocks only, so these are as good as world coordinates here. One of the
    // two horizontal ones does not change along a wall.
    vec3 pos = vCamRel + pc.camOffset;
    float along = pos.x + pos.z - pos.y;
    float width = fwidth(along);
    int texel = int(fract(along + 4.0 * pc.shift) * 8.0);
    float alpha = texel < 4 ? STRIPE_ALPHA[texel] : 0.0;
    float grey = texel < 4 ? STRIPE_GREY[texel] : 0.7;
    float far = clamp(width * 3.0 - 0.5, 0.0, 1.0); // stripes too thin for the screen become their average
    alpha = mix(alpha, dot(STRIPE_ALPHA, vec4(0.125)), far) * pc.color.a;
    grey = mix(grey, 0.7, far);
    if (alpha < 1.0 / 255.0) {
        discard;
    }

    float dist = length(vCamRel);
    rayQueryEXT rq;
    rayQueryInitializeEXT(rq, tlas, gl_RayFlagsOpaqueEXT | gl_RayFlagsTerminateOnFirstHitEXT,
            CULL_PRIMARY, pc.camOffset, 0.001, vCamRel / max(dist, 1.0e-4), max(dist - 0.01, 0.002));
    while (rayQueryProceedEXT(rq)) {
    }
    if (rayQueryGetIntersectionTypeEXT(rq, true) != gl_RayQueryCommittedIntersectionNoneEXT) {
        discard;
    }
    outColor = vec4(pc.color.rgb * grey * alpha, alpha);
}
