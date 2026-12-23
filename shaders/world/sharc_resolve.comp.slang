// SHaRC's resolve step, once per frame before the trace (see sharc.slang): turns the light that the last frame's paths
// brought into a mean, blends it into each entry's history and empties the sums for this frame.

import world_common;
import sharc;

// Filled by RtSharc.
struct ResolvePush {
    uint64_t buffer;
    uint slots;
    uint frame;
    float kept;    // the share of an entry's history that lives on for another frame
    uint lifetime; // frames without a visit before an entry is given up
};

[[vk::push_constant]] ResolvePush pc;

// An entry is blended with at least this many visits. The window counts frames, and for a surface that few rays reach
// eight frames are eight samples, which is little more than noise.
static const float FEWEST_VISITS = 32.0;

// More visits than this in one frame only make rays wait for each other; the next frame leaves the excess out.
static const uint WANTED_VISITS = 128u;

[shader("compute")]
[numthreads(64, 1, 1)]
void main(uint3 id : SV_DispatchThreadID) {
    uint slot = id.x;
    if (slot >= pc.slots) {
        return;
    }
    DevicePtr<uint> keys = sharcKeys(pc.buffer);
    uint key = keys[slot];
    if (key == 0u) {
        return;
    }
    uint thin = key & SHARC_THIN_MASK;
    DevicePtr<uint> seen = sharcSeen(pc.buffer, pc.slots);
    DevicePtr<float4> light = sharcLight(pc.buffer, pc.slots);
    DevicePtr<uint4> sums = DevicePtr<uint4>(sharcSums(pc.buffer, pc.slots));
    uint4 sum = sums[slot];
    uint nextThin;
    if (sum.w != 0u) {
        float visits = float(min(sum.w, SHARC_MOST_VISITS));
        float3 mean = float3(sum.xyz) / (SHARC_UNITS * visits);
        float4 entry = light[slot];
        float history = max(entry.w * pc.kept, min(entry.w, FEWEST_VISITS));
        light[slot] = float4(lerp(entry.xyz, mean, visits / (history + visits)), history + visits);
        sums[slot] = uint4(0u, 0u, 0u, 0u);
        seen[slot] = pc.frame;
        uint all = min(sum.w, 0xFFFFu) << thin;
        nextThin = all > WANTED_VISITS ? min(firstbithigh((all - 1u) / WANTED_VISITS) + 1u, SHARC_THIN_MASK) : 0u;
    } else if (pc.frame - seen[slot] > pc.lifetime) {
        keys[slot] = 0u;
        light[slot] = float4(0.0, 0.0, 0.0, 0.0);
        return;
    } else {
        nextThin = max(thin, 1u) - 1u; // nobody came: let more of them in
    }
    if (nextThin != thin) {
        keys[slot] = (key & ~SHARC_THIN_MASK) | nextThin;
    }
}
