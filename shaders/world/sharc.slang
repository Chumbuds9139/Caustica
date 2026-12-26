// A cache of bounced light in the world, after NVIDIA's SHaRC (Spatially Hashed Radiance Cache,
// https://github.com/NVIDIA-RTX/SHARC).
//
// The world is divided into cubes of sharcParams.x blocks. For each of the six ways a surface can face, a cube has an
// entry with the light that leaves such surfaces, to all sides alike: what they make of lamps, sun and sky, and of all
// that comes to them over further bounces. A frame works on it in three steps:
//
//   * RESOLVE (sharc_resolve.comp, before the trace): the light that the last frame's paths brought becomes a mean and
//     is blended into the entry's history. Entries that got none for a while are given up.
//   * QUERY (world.rgen, from the start bounce on): a path that comes to a surface with an entry takes its light and
//     ends. It is the light that leaves the surface, so it stands for all of its shading and everything behind it:
//     L += throughput * light, with no albedo and no 1/pi.
//   * UPDATE (world.rgen, a share of the paths): every surface such a path shades adds the light it has just worked out
//     to its own entry, and the surfaces after it and the sky add theirs to it as well, weighted by what the path lost
//     on the way. That is what makes the entries hold many bounces and not only the first.
//
// Updates are atomic additions to sums that nothing reads before the next resolve. Hundreds of rays reach the same
// entry at the same time. When each of them read it, blended its light in and wrote it back, most overwrote each other:
// some light got lost, some counted several times, and the entries flickered.
//
// An entry sits in one of the four slots of the bucket its key is hashed to. A query that finds no entry, or one with
// too few samples, is a miss and the path goes on; a wrong entry can never turn a surface black.

import world_common;

// The buffer is four arrays, one behind the other, with an element per slot (RtSharc.SLOT_BYTES together):
//   uint   key    whose slot this is, 0 for nobody's. Its lowest bits say how many of the visits are left out: all but
//                 one in 2^thin, for an entry that half the screen looks at.
//   uint   seen   the last frame that brought light
//   float4 light  xyz = the light that leaves the surfaces, w = the number of visits it is the mean of
//   uint4  sum    this frame's visits: xyz = their light in units of 1 / SHARC_UNITS, w = how many there were
public static const uint SHARC_BUCKET = 4u;
public static const uint SHARC_THIN_MASK = 15u;
public static const uint SHARC_NO_SLOT = 0xFFFFFFFFu;

// No sum can overflow: each of the SHARC_MOST_VISITS adds its own light and that of a handful of later surfaces, and
// none of those is more than SHARC_BRIGHTEST.
public static const uint  SHARC_MOST_VISITS = 256u;
public static const float SHARC_BRIGHTEST = 256.0;
public static const float SHARC_UNITS = 8192.0;

public DevicePtr<uint> sharcKeys(uint64_t buffer) { return DevicePtr<uint>(buffer); }
public DevicePtr<uint> sharcSeen(uint64_t buffer, uint slots) { return DevicePtr<uint>(buffer + 4ull * slots); }
public DevicePtr<float4> sharcLight(uint64_t buffer, uint slots) { return DevicePtr<float4>(buffer + 8ull * slots); }
public DevicePtr<uint> sharcSums(uint64_t buffer, uint slots) { return DevicePtr<uint>(buffer + 24ull * slots); }

// Debug overlay id (RtVideoOptions' debug view list). Pass A skips this id so pass B — the pass
// that actually queries the cache — owns the output; see world.rgen's main().
public static const uint SHARC_DEBUG_VIEW_ID = 13u;

// Per-pixel SHaRC debug state, aggregated across SPP samples and split leaves by max/any. One word, because it
// lives across every trace of the pixel (see PathFlags): the low half is the sample count of the best hit
// (warmth of the entry), then a bit each for "a query was attempted" and "a query succeeded".
public static uint gv_sharcDbg = 0u;
public static const uint SHARC_DBG_COUNT_MASK = 0xFFFFu;
public static const uint SHARC_DBG_QUERIED = 0x10000u;
public static const uint SHARC_DBG_HIT = 0x20000u;

public void sharcDebugHit(float visits) {
    uint count = max(gv_sharcDbg & SHARC_DBG_COUNT_MASK, min(uint(visits), SHARC_DBG_COUNT_MASK));
    gv_sharcDbg = (gv_sharcDbg & ~SHARC_DBG_COUNT_MASK) | count | SHARC_DBG_HIT;
}

// A query closer than this many cubes to the surface before it would show how coarse the cubes are. Behind a second
// blurring bounce nothing of that is left.
public static const float SHARC_NEAR = 1.7320508;

uint sharcSlots(WorldPush push) { return uint(push.sharcGridOrigin.w); }

public bool sharcReady(WorldPush push) {
    return push.sharcCacheAddr != 0 && sharcSlots(push) >= SHARC_BUCKET;
}

// The entry for a surface: its key, and the bucket it is in if it has a slot.
struct SharcPlace {
    uint key;
    uint bucket;
};

SharcPlace sharcPlace(WorldPush push, float3 pos, float3 n) {
    float3 facing = abs(n);
    uint side = facing.y >= max(facing.x, facing.z) ? (n.y < 0.0 ? 3u : 2u)
            : facing.x >= facing.z ? (n.x < 0.0 ? 1u : 0u) : (n.z < 0.0 ? 5u : 4u);
    // Whole blocks from the terrain's origin first: far out in the world a float cannot tell one block from the next.
    // Surfaces lie on the border between two blocks, so the one in front of them counts. The large multiple keeps
    // the sum positive, for the division.
    uint size = uint(max(push.sharcParams.x + 0.5, 1.0));
    int3 block = int3(floor(pos + 0.25 * n)) + push.sharcGridOrigin.xyz;
    uint3 cube = (uint3(block) + (size << 25u)) / size;
    // pcg4d (Jarzynski and Olano, "Hash Functions for GPU Rendering"): the key and the bucket have to be unrelated.
    uint4 h = uint4(cube, side) * 1664525u + 1013904223u;
    h.x += h.y * h.w;
    h.y += h.z * h.x;
    h.z += h.x * h.y;
    h.w += h.y * h.z;
    h ^= h >> 16u;
    h.x += h.y * h.w;
    h.y += h.z * h.x;
    h.z += h.x * h.y;
    h.w += h.y * h.z;
    SharcPlace place;
    place.key = max(h.x & ~SHARC_THIN_MASK, SHARC_THIN_MASK + 1u);
    place.bucket = h.y % (sharcSlots(push) / SHARC_BUCKET);
    return place;
}

// Which of a bucket's keys is the one looked for; SHARC_BUCKET for none.
uint sharcFind(uint4 keys, uint key) {
    bool4 mine = (keys & ~SHARC_THIN_MASK) == key;
    return mine.x ? 0u : mine.y ? 1u : mine.z ? 2u : mine.w ? 3u : SHARC_BUCKET;
}

// Looks up the light that leaves the surface at `pos`. False when there is no entry or it holds too few visits yet:
// the caller then shades the surface as usual.
public bool sharcQuery(WorldPush push, float3 pos, float3 n, out float3 light, out float visits) {
    light = float3(0.0, 0.0, 0.0);
    visits = 0.0;
    if (!sharcReady(push)) {
        return false;
    }
    SharcPlace place = sharcPlace(push, pos, n);
    uint at = sharcFind(ConstPtr<uint4>(push.sharcCacheAddr)[place.bucket], place.key);
    if (at == SHARC_BUCKET) {
        return false;
    }
    float4 entry = sharcLight(push.sharcCacheAddr, sharcSlots(push))[place.bucket * SHARC_BUCKET + at];
    if (entry.w < max(push.sharcParams3.x, 1.0)) {
        return false;
    }
    light = entry.xyz;
    visits = entry.w;
    return true;
}

// Whether a path is one of those that update the cache. It is decided once for the whole path, because an entry needs
// the light of everything behind a surface as well as that of the surface itself.
public bool sharcPathSelected(WorldPush push, uint pathSeed) {
    float coverage = clamp(push.sharcParams2.y, 0.0, 1.0);
    if (coverage <= 0.001) {
        return false;
    }
    if (coverage >= 0.999) {
        return true;
    }
    uint h = pathSeed ^ (push.frameIndex * 2654435761u);
    h ^= h >> 16u;
    h *= 0x7FEB352Du;
    h ^= h >> 15u;
    return (h % 1000u) < uint(coverage * 1000.0);
}

// A surface that has counted a visit, to which later surfaces of the path add their light. It lives across every later
// trace (see PathFlags), so the throughput, which only feeds a ratio, is kept in halves.
public struct SharcVertex {
    public uint slot; // SHARC_NO_SLOT for none
    public uint throughputRg;
    public uint throughputB;
};

public struct SharcPathState {
    public SharcVertex last;
    public SharcVertex beforeLast;
};

public SharcPathState sharcInitPath() {
    SharcVertex none;
    none.slot = SHARC_NO_SLOT;
    none.throughputRg = 0u;
    none.throughputB = 0u;
    SharcPathState state;
    state.last = none;
    state.beforeLast = none;
    return state;
}

void sharcAdd(WorldPush push, uint slot, float3 light) {
    // The slot has been carried through the path loop, and with Shader Execution Reordering through a thread reorder.
    // It addresses a raw device pointer, so its range is checked here and not trusted.
    if (slot >= sharcSlots(push) || any(isnan(light)) || any(isinf(light))) {
        return;
    }
    uint3 units = uint3(clamp(light, 0.0, SHARC_BRIGHTEST) * SHARC_UNITS + 0.5);
    DevicePtr<uint> sums = sharcSums(push.sharcCacheAddr, sharcSlots(push));
    if (units.x != 0u) {
        InterlockedAdd(sums[4u * slot], units.x);
    }
    if (units.y != 0u) {
        InterlockedAdd(sums[4u * slot + 1u], units.y);
    }
    if (units.z != 0u) {
        InterlockedAdd(sums[4u * slot + 2u], units.z);
    }
}

// Throughput below this in any channel measures nothing useful in that channel: the ratio between two such
// values is noise, or 0/0. Paths that carry it neither count visits nor bring light to earlier ones.
static const float SHARC_MIN_THROUGHPUT = 1.0e-4;

// Counts a visit to the surface at `pos`, with the light it gives off by itself (free of throughput), and has the rest
// of the path add to it. `random` decides about entries with more visits than they need. False if it did not count.
public bool sharcVisit(WorldPush push, inout SharcPathState state, float3 pos, float3 n, float3 ownLight,
                       float3 throughput, uint random) {
    if (!sharcReady(push) || min(throughput.r, min(throughput.g, throughput.b)) <= SHARC_MIN_THROUGHPUT) {
        return false;
    }
    SharcPlace place = sharcPlace(push, pos, n);
    uint4 keys = ConstPtr<uint4>(push.sharcCacheAddr)[place.bucket];
    uint at = sharcFind(keys, place.key);
    if (at < SHARC_BUCKET) {
        uint thin = keys[at] & SHARC_THIN_MASK;
        if ((random & ((1u << thin) - 1u)) != 0u) {
            return false;
        }
    } else {
        // A new entry takes the first free slot. Another ray may be faster: with the same key, then they share the
        // slot, or with another one, then the next slot is tried.
        DevicePtr<uint> slots = sharcKeys(push.sharcCacheAddr);
        for (uint i = 0u; i < SHARC_BUCKET && at == SHARC_BUCKET; i++) {
            if (keys[i] == 0u) {
                uint before;
                InterlockedCompareExchange(slots[place.bucket * SHARC_BUCKET + i], 0u, place.key, before);
                if (before == 0u || before == place.key) {
                    at = i;
                }
            }
        }
        if (at == SHARC_BUCKET) {
            return false;
        }
    }
    uint slot = place.bucket * SHARC_BUCKET + at;
    uint before;
    InterlockedAdd(sharcSums(push.sharcCacheAddr, sharcSlots(push))[4u * slot + 3u], 1u, before);
    if (before >= SHARC_MOST_VISITS) {
        return false;
    }
    sharcAdd(push, slot, ownLight);
    state.beforeLast = state.last;
    state.last.slot = slot;
    state.last.throughputRg = packHalf2(throughput.rg);
    state.last.throughputB = packHalf2(float2(throughput.b, 0.0));
    return true;
}

// The last visit counts, but gets nothing from the rest of the path.
public void sharcForgetLast(inout SharcPathState state) {
    state.last = state.beforeLast;
    state.beforeLast.slot = SHARC_NO_SLOT;
}

void sharcBringToVertex(WorldPush push, SharcVertex vertex, float3 light, float3 throughput) {
    if (vertex.slot == SHARC_NO_SLOT) {
        return;
    }
    // What the path lost since the vertex. Real chains stay well below the limit, but a channel that is nearly zero
    // turns the ratio into a spike.
    float3 then = float3(unpackHalf2(vertex.throughputRg), unpackHalf2(vertex.throughputB).x);
    sharcAdd(push, vertex.slot, light * clamp(throughput / then, 0.0, 16.0));
}

// Brings light the path has met (free of throughput) back to the last two surfaces that counted a visit: what the next
// surface gives off, the sky, or an entry that ended the path.
public void sharcBringBack(WorldPush push, SharcPathState state, float3 light, float3 throughput) {
    if (!sharcReady(push) || all(light <= 0.0)) {
        return;
    }
    sharcBringToVertex(push, state.last, light, throughput);
    sharcBringToVertex(push, state.beforeLast, light, throughput);
}
