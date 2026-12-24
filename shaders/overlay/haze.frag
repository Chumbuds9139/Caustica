#version 460
#extension GL_EXT_ray_query : require

// What takes the sight away close to the eyes: lava, powder snow, blindness, the darkness of a warden. Vanilla does
// it with its fog; the ray-traced picture has no counterpart, so this lays the fog's colour over the finished one,
// as thick as vanilla's at the distance of what the pixel shows. See RtHazeFeature.

layout(push_constant) uniform Push {
    mat4 invViewProj; // of the camera-relative view
    vec3 camOffset;
    float dim;        // 0..1, darkness over everything
    vec4 color;       // the fog's; w is not used
    float start;      // distances the fog begins and is complete at
    float end;
    vec2 pixel;       // 2 over the picture's size
} pc;

layout(set = 0, binding = 0) uniform accelerationStructureEXT tlas;

layout(location = 0) out vec4 outColor;

const uint CULL_PRIMARY = 0x02u; // see block_outline.frag

vec3 unproject(float depth) {
    vec4 at = pc.invViewProj * vec4(gl_FragCoord.xy * pc.pixel - 1.0, depth, 1.0);
    return at.xyz / at.w;
}

void main() {
    float fog = 0.0;
    if (pc.end > pc.start) {
        // Two points on the pixel's ray; view bobbing moves the eye itself, so it does not start at the origin.
        vec3 near = unproject(1.0);
        vec3 dir = normalize(unproject(0.5) - near);
        rayQueryEXT rq;
        rayQueryInitializeEXT(rq, tlas, gl_RayFlagsOpaqueEXT, CULL_PRIMARY, pc.camOffset + near, 0.0, dir, pc.end);
        while (rayQueryProceedEXT(rq)) {
        }
        float dist = rayQueryGetIntersectionTypeEXT(rq, true) == gl_RayQueryCommittedIntersectionNoneEXT
                ? pc.end : length(near + dir * rayQueryGetIntersectionTEXT(rq, true));
        fog = clamp((dist - pc.start) / (pc.end - pc.start), 0.0, 1.0);
    }
    // The fog over the dimmed picture.
    outColor = vec4(pc.color.rgb * fog, 1.0 - (1.0 - fog) * (1.0 - pc.dim));
}
