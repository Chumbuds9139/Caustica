#version 460

// The mask only needs coverage + the entity's flat outline colour; edge extraction happens later, in
// entity_glow_composite.frag. Holes of the texture are holes of the shape, as in vanilla's rendertype_outline.
// The vertices come through name_tag.vert: no depth test, so like vanilla's the outline shows through walls.
layout(set = 0, binding = 0) uniform sampler2D albedo;

layout(location = 0) in vec2 uv;
layout(location = 1) in vec4 color;

layout(location = 0) out vec4 outColor;

void main() {
    if (textureLod(albedo, uv, 0.0).a == 0.0) {
        discard;
    }
    outColor = color;
}
