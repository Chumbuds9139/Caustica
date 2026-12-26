// Which lamps can be seen from where, learned from the shadow rays.
//
// A surface picks one of the lamps around it by the light each would bring if nothing were in the way. In a house full of
// lamps most are behind a wall, floor or ceiling. They were picked all the same, the shadow ray then found the wall, and
// the few pixels whose lamp could be seen had to be bright enough for all the others: grain so coarse that the denoiser
// left slowly moving patches of light. So every shadow ray writes down how it went, in two tables:
//
//   * SIGHT, for the cube the surface is in and the cube the lamp is in: how much of the light gets through. A lamp that
//     is hidden from a place is picked there less often.
//   * KNOWN LAMPS, for the cube the surface is in: lamps whose light has got there, and how often. Half of the lamps a
//     surface looks at are drawn from them, by that number.
//
// No lamp is ever ruled out, and the odds a lamp was picked at are divided out of its light as always. What stands here
// can be wrong or out of date without making the picture darker or brighter: it only decides how much grain there is.
// That is why nothing guards the tables. Two rays may overwrite each other, two pairs of cubes may share an element,
// which then belongs to the one that wrote last, and a new light list gives the lamps other numbers.
//
// In a test house with a hundred lamps, few of them in sight, the light of a patch of 11 x 11 pixels over 16 frames
// strayed by 10 percent, and does so by 2 now.
//
// What stands here must not change much while a frame is made, though. Pixels side by side read it at almost the same time,
// and if a lamp is missing just then, all of them do without it: a dark patch, elsewhere in every frame, and to a denoiser
// that is not grain but light. The list once held the last 16 lamps seen, and did just that.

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

// KNOWN LAMPS, behind it. An element: 20 bits for a lamp's place in the light list, 6 for how often it was seen and 6 of
// the surface's hash. An element whose lamp was never seen is free.
static const uint KNOWN_LAMP_LISTS = 65536u;
static const uint KNOWN_LAMPS = 16u;
static const uint KNOWN_LAMP_NUMBER = 0xFFFFFu;
static const uint KNOWN_LAMP_ONCE = 0x100000u;
static const uint KNOWN_LAMP_TIMES = 0x3F00000u;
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

// The bits that say whose an element is.
uint knownLampOwner(uint surface) {
    return surface & ~(KNOWN_LAMP_TIMES | KNOWN_LAMP_NUMBER);
}

uint4 knownLampRow(uint surface, uint row) {
    return ConstPtr<uint4>(knownLampsAt(surface))[row];
}

// The lamps a surface knows, as they stood when it asked: the odds below only hold for one and the same list.
public struct KnownLamps {
    public uint4 lamps[KNOWN_LAMPS / 4u]; // number and times as in the table, 0 for what is not this surface's
    public uint count;                    // all the times

    // One of them, by a random number from 0 to 1. There must be one.
    public uint pick(float random) {
        uint before = min(uint(random * float(count)), count - 1u);
        for (uint i = 0u; i < KNOWN_LAMPS; i++) {
            uint lamp = lamps[i >> 2u][i & 3u];
            uint times = lamp >> 20u;
            if (before < times) {
                return lamp & KNOWN_LAMP_NUMBER;
            }
            before -= times;
        }
        return 0u;
    }

    // How likely pick() is to give this lamp.
    public float chance(uint lamp) {
        uint4 found = uint4(0u, 0u, 0u, 0u);
        for (uint i = 0u; i < KNOWN_LAMPS / 4u; i++) {
            found += (lamps[i] >> 20u) * uint4((lamps[i] & KNOWN_LAMP_NUMBER) == uint4(lamp, lamp, lamp, lamp));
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
        // The surface's own elements lose the bits that say so, others have some left or are emptied here.
        uint4 row = on ? knownLampRow(surface, i) ^ uint4(owner, owner, owner, owner) : uint4(0u, 0u, 0u, 0u);
        // A list from before may hold numbers the light list no longer has.
        uint4 mine = uint4(row <= uint4(KNOWN_LAMP_TIMES | KNOWN_LAMP_NUMBER))
                * uint4((row & KNOWN_LAMP_NUMBER) < uint4(worldPush.lightCount));
        known.lamps[i] = row * mine;
        found += known.lamps[i] >> 20u;
    }
    known.count = found.x + found.y + found.z + found.w;
    return known;
}

// Count a lamp whose light has got to the surface. One that is new takes a free element. If there is none, another lamp
// loses one of its times, so what is seen often stays and what is seldom seen makes room. Once a lamp has been counted as
// often as fits, all the numbers are halved.
void knowLamp(uint surface, uint lamp, uint random) {
    DevicePtr<uint> list = DevicePtr<uint>(knownLampsAt(surface));
    uint4 rows[KNOWN_LAMPS / 4u];
    for (uint r = 0u; r < KNOWN_LAMPS / 4u; r++) {
        rows[r] = knownLampRow(surface, r);
    }
    uint wanted = knownLampOwner(surface) | lamp;
    uint free = KNOWN_LAMPS;
    for (uint i = 0u; i < KNOWN_LAMPS; i++) {
        uint element = rows[i >> 2u][i & 3u];
        if ((element & KNOWN_LAMP_TIMES) == 0u) {
            free = i;
        } else if ((element & ~KNOWN_LAMP_TIMES) == wanted) {
            if ((element & KNOWN_LAMP_TIMES) != KNOWN_LAMP_TIMES) {
                list[i] = element + KNOWN_LAMP_ONCE;
                return;
            }
            for (uint r = 0u; r < KNOWN_LAMPS / 4u; r++) {
                DevicePtr<uint4>(knownLampsAt(surface))[r] = (rows[r] & ~KNOWN_LAMP_TIMES)
                        | ((rows[r] & KNOWN_LAMP_TIMES) >> 1u & KNOWN_LAMP_TIMES);
            }
            return;
        }
    }
    if (free < KNOWN_LAMPS) {
        list[free] = wanted | KNOWN_LAMP_ONCE;
        return;
    }
    uint i = random % KNOWN_LAMPS; // no element is free, so it has been seen once at least
    list[i] = rows[i >> 2u][i & 3u] - KNOWN_LAMP_ONCE;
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
        knowLamp(surface, lamp, h);
    }
}
