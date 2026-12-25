// Which lamps can be seen from where, learned from the shadow rays.
//
// A surface picks one of the lamps around it by the light each would bring if nothing were in the way. In a house full of
// lamps most are behind a wall, floor or ceiling. They were picked all the same, the shadow ray then found the wall, and
// the few pixels whose lamp could be seen had to be bright enough for all the others: grain so coarse that the denoiser
// left slowly moving patches of light. So every shadow ray writes down how it went, in two tables:
//
//   * SIGHT, for the cube the surface is in and the cube the lamp is in: how much of the light gets through. A lamp that
//     is hidden from a place is picked there less often.
//   * KNOWN LAMPS, for the cube the surface is in: lamps whose light has got there. Half of the lamps a surface looks at
//     are drawn from them. A lamp gets onto the list as often as it is picked and seen, so it is there several times if
//     it matters.
//
// No lamp is ever ruled out, and the odds a lamp was picked at are divided out of its light as always. What stands here
// can be wrong or out of date without making the picture darker or brighter: it only decides how much grain there is.
// That is why nothing guards the tables. Two rays may overwrite each other, two pairs of cubes may share an element,
// which then belongs to the one that wrote last, and a new light list gives the lamps other numbers.
//
// In a test house with a hundred lamps, few of them in sight, the light of a patch of 11 x 11 pixels over 16 frames
// strayed by 10 percent, and does so by 2 now.

import world_common;
import world_core;

// Edge of the cubes in blocks, for surfaces and for lamps.
static const uint LAMP_SIGHT_SURFACE_CUBE = 2u;
static const uint LAMP_SIGHT_LAMP_CUBE = 2u;

// SIGHT. An element: 16 bits for the share of the light that gets through, 4 for how many rays that is the mean of, and
// 12 of the pair's hash, which say whose element it is. 0 is nobody's.
static const uint LAMP_SIGHT_ELEMENTS = 1048576u;
static const uint LAMP_SIGHT_OWNER = 0xFFF00000u;
static const uint LAMP_SIGHT_MOST_RAYS = 15u;
// A lamp that was never seen from a place still counts for this much of its light.
static const float LAMP_SIGHT_LEAST = 0.1;

// KNOWN LAMPS, behind it. An element: 20 bits for a lamp's place in the light list, and 12 of the surface's hash.
static const uint KNOWN_LAMP_LISTS = 65536u;
static const uint KNOWN_LAMPS = 16u;
static const uint KNOWN_LAMP_NUMBER = 0xFFFFFu;
public static const uint LAMP_NONE = 0xFFFFFFFFu;

bool lampSightOn() {
    return worldPush.lampSightAddr != 0 && !worldFeature(worldPush, FEATURE_PROBE_HIDDEN_LAMPS);
}

uint lampSightMix(uint h) {
    h ^= h >> 16u;
    h *= 0x7FEB352Du;
    h ^= h >> 15u;
    h *= 0x846CA68Bu;
    return h ^ (h >> 16u);
}

// Whole blocks from the terrain's origin first, as in sharc.slang; the multiple keeps the sum positive.
uint lampSightCube(float3 p, uint size) {
    uint3 cube = (uint3(int3(floor(p)) + worldPush.sharcGridOrigin.xyz) + (size << 25u)) / size;
    return cube.x * 73856093u ^ cube.y * 19349663u ^ cube.z * 83492791u;
}

// The hash of a surface: its cube, and the way it faces.
public uint lampSightFrom(float3 hitPos, float3 n) {
    float3 facing = abs(n);
    uint axis = facing.y >= max(facing.x, facing.z) ? 1u : (facing.x >= facing.z ? 0u : 2u);
    uint side = 2u * axis + (n[axis] < 0.0 ? 1u : 0u);
    return lampSightMix(lampSightCube(hitPos + 0.25 * n, LAMP_SIGHT_SURFACE_CUBE) + side * 0x9E3779B9u);
}

// The hash of a surface and a point on a lamp, whose face lies on the border of its block. Its owner bits are never 0.
public uint lampSightPair(uint surface, float3 lampPoint, float3 lampNormal) {
    return max(lampSightMix(surface ^ lampSightCube(lampPoint - 0.05 * lampNormal, LAMP_SIGHT_LAMP_CUBE)),
            LAMP_SIGHT_ELEMENTS);
}

// What to multiply the light of a lamp by when picking one. The root, because a pick that is right only now and then
// brings that much more light when it is, and the grain goes by the square of that.
public float lampSight(uint pair) {
    if (!lampSightOn()) {
        return 1.0;
    }
    uint element = ConstPtr<uint>(worldPush.lampSightAddr)[pair % LAMP_SIGHT_ELEMENTS];
    if (((element ^ pair) & LAMP_SIGHT_OWNER) != 0u) {
        return 1.0; // nobody has looked yet
    }
    return max(sqrt(float(element & 0xFFFFu) / 65535.0), LAMP_SIGHT_LEAST);
}

uint64_t knownLampsAt(uint surface) {
    return worldPush.lampSightAddr + 4ull * (LAMP_SIGHT_ELEMENTS + (surface % KNOWN_LAMP_LISTS) * KNOWN_LAMPS);
}

uint knownLampOwner(uint surface) {
    return max(surface >> 20u, 1u);
}

// The lamps a surface knows, as they stood when it asked: the odds below only hold for one and the same list.
public struct KnownLamps {
    public uint4 lamps[KNOWN_LAMPS / 4u]; // LAMP_NONE in empty places
    public uint count;

    // One of them, by a random number from 0 to 1. There must be one.
    public uint pick(float random) {
        uint before = min(uint(random * float(count)), count - 1u);
        for (uint i = 0u; i < KNOWN_LAMPS; i++) {
            uint lamp = lamps[i >> 2u][i & 3u];
            if (lamp != LAMP_NONE) {
                if (before == 0u) {
                    return lamp;
                }
                before--;
            }
        }
        return 0u;
    }

    // How likely pick() is to give this lamp.
    public float chance(uint lamp) {
        uint4 found = uint4(0u, 0u, 0u, 0u);
        for (uint i = 0u; i < KNOWN_LAMPS / 4u; i++) {
            found += uint4(lamps[i] == uint4(lamp, lamp, lamp, lamp));
        }
        return count == 0u ? 0.0 : float(found.x + found.y + found.z + found.w) / float(count);
    }
};

public KnownLamps knownLamps(uint surface) {
    KnownLamps known;
    bool on = lampSightOn();
    uint owner = knownLampOwner(surface);
    uint4 found = uint4(0u, 0u, 0u, 0u);
    for (uint i = 0u; i < KNOWN_LAMPS / 4u; i++) {
        uint4 row = on ? ConstPtr<uint4>(knownLampsAt(surface))[i] : uint4(0u, 0u, 0u, 0u);
        uint4 lamp = row & KNOWN_LAMP_NUMBER;
        // A list from before may hold numbers the light list no longer has.
        uint4 mine = uint4((row >> 20u) == uint4(owner, owner, owner, owner))
                * uint4(lamp < uint4(worldPush.lightCount, worldPush.lightCount, worldPush.lightCount,
                        worldPush.lightCount));
        known.lamps[i] = lamp | (mine - 1u);
        found += mine;
    }
    known.count = found.x + found.y + found.z + found.w;
    return known;
}

// A shadow ray from a surface let this share of a lamp's light through. `lamp` is its place in the light list or
// LAMP_NONE, `random` any number that differs from ray to ray.
public void lampSightLearn(uint surface, uint pair, uint lamp, float share, uint random) {
    if (pair == 0u || !lampSightOn()) {
        return;
    }
    DevicePtr<uint> table = DevicePtr<uint>(worldPush.lampSightAddr);
    uint element = table[pair % LAMP_SIGHT_ELEMENTS];
    bool mine = ((element ^ pair) & LAMP_SIGHT_OWNER) == 0u;
    // A new pair starts as if one ray had got through.
    float rays = mine ? float((element >> 16u) & 15u) : 1.0;
    float mean = mine ? float(element & 0xFFFFu) / 65535.0 : 1.0;
    mean = lerp(mean, saturate(share), 1.0 / (rays + 1.0));
    table[pair % LAMP_SIGHT_ELEMENTS] = (pair & LAMP_SIGHT_OWNER)
            | (min(uint(rays) + 1u, LAMP_SIGHT_MOST_RAYS) << 16u) | uint(mean * 65535.0 + 0.5);

    uint h = lampSightMix(random);
    if (lamp < KNOWN_LAMP_NUMBER && float(h >> 8u) < share * 16777216.0) {
        DevicePtr<uint>(knownLampsAt(surface))[h % KNOWN_LAMPS] = (knownLampOwner(surface) << 20u) | lamp;
    }
}
