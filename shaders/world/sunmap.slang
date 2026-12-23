// The sun map: what the sun (or the moon) shines on around the camera.
//
// Sunrays all run in the same direction, so whether light reaches a point depends only on the one ray through
// it: bright down to whatever stops it, dark from there on. The map holds that height for a grid of rays around
// the camera. Pass A traces them from the light's side at the start of every frame, so the map is never out of
// date, and pass B looks up as many points as it likes where it used to fire a shadow ray for each. Two things
// read it:
//   - the fog, which has to know the lit stretches of every path through it (fogSunlit in fog.slang), and
//   - surfaces the player only sees by the light they pass on (sunOnSurface in world.rgen).
//
// There are SUN_MAP_LEVELS grids of the same size around the camera, each coarser and wider than the one before:
// shafts are sharp where they are near, and the widest grid still covers the whole reach of the fog.

import world_common;
import world_core;
import trace;
import clouds;

// Rays along each side of a grid. RtComposite.SUN_MAP_BYTES follows from this and the number of grids.
public static const uint SUN_MAP_SIZE = 256u;
public static const uint SUN_MAP_LEVELS = 3u;
public static const uint SUN_MAP_TEXELS = SUN_MAP_SIZE * SUN_MAP_SIZE * SUN_MAP_LEVELS;
// Blocks between two neighbouring rays of the finest grid.
static const float SUN_MAP_TEXEL_BLOCKS = 0.125;
// Half the width of the widest grid, in fog distances. Beyond 1 it covers paths that start at a mirror or a lake.
static const float SUN_MAP_REACH = 1.25;
// Heights are kept this many times as far up and down as the widest grid reaches sideways.
static const float SUN_MAP_HEIGHT_REACH = 2.0;
// The rays start this far toward the light: what stands farther away casts no shadow into the map.
static const float SUN_MAP_START_BLOCKS = 4096.0;
// The grids are laid out from a corner of this raster, not from the camera, so that walking does not shift the
// rays and make the light under leaves flicker. Nor from the world's origin: the grids turn with the sun, and
// far from the point they turn around, the rays would sweep across the scene.
static const int SUN_MAP_ANCHOR_BLOCKS = 64;
// Panes of glass and water faces one ray follows the light through before it counts as stopped.
static const int SUN_MAP_MAX_PANES = 8;
// How far above itself a surface asks for its sunlight, in texels: a neighbouring ray must not find a sloping
// surface in its own shadow.
static const float SUN_MAP_SURFACE_LIFT = 0.75;

public bool sunMapActive(WorldPush push) {
    return push.sunMapAddr != 0u && push.fogParams.x > 0.0
            && max(push.lightRadiance.x, max(push.lightRadiance.y, push.lightRadiance.z)) > 0.0;
}

// One of the grids: its number (SUN_MAP_LEVELS = beyond the widest) and the width of its cells in blocks.
struct SunMapGrid {
    uint level;
    float texel;
};

// The map's own coordinates: x and y across the light, z along it, up toward the sun.
struct SunMap {
    float3 anchor;
    float3 u;
    float3 v;
    float3 light;
    float3 eye;         // the camera
    float levelScale;   // how much wider each grid is than the one before
    float heightReach;

    float3 turned(float3 direction) {
        return float3(dot(direction, u), dot(direction, v), dot(direction, light));
    }

    float3 toMap(float3 blockPos) {
        return turned(blockPos - anchor);
    }

    // The grid cell in the first corner of a grid whose cells are `texel` blocks wide.
    int2 firstCell(float texel) {
        return int2(floor(eye.xy / texel)) - int(SUN_MAP_SIZE / 2u);
    }

    // 1..65535 from the lowest height the map keeps to the highest; 0 is left for "nothing there".
    float heightCode(float z) {
        return 1.0 + 65534.0 * saturate((z - eye.z) / heightReach * 0.5 + 0.5);
    }

    // The finest grid with a point in it.
    SunMapGrid gridAt(float3 p) {
        float2 aside = abs(p.xy - eye.xy);
        float distance = max(aside.x, aside.y);
        // Not up to the very edge: the dither and SUN_MAP_SURFACE_LIFT reach up to two cells further.
        const float usable = float(SUN_MAP_SIZE / 2u) - 3.0;
        SunMapGrid grid;
        grid.level = 0u;
        grid.texel = SUN_MAP_TEXEL_BLOCKS;
        while (grid.level < SUN_MAP_LEVELS && distance > grid.texel * usable) {
            grid.texel *= levelScale;
            grid.level++;
        }
        return grid;
    }

    // The share of the sunlight that reaches a point inside `grid`, per colour. `dither` picks one of the four
    // rays around the point, each as often as its nearness deserves, so that the average of a few answers
    // blends between them.
    float3 sunlight(WorldPush push, SunMapGrid grid, float3 p, bool underClouds, float2 dither) {
        int2 cell = int2(floor(p.xy / grid.texel + dither - 0.5)) - firstCell(grid.texel);
        uint2 data = ConstPtr<uint2>(push.sunMapAddr)[
                (grid.level * SUN_MAP_SIZE + uint(cell.y)) * SUN_MAP_SIZE + uint(cell.x)];
        // Sloping ground is not flat across a texel either. Half a texel of grace keeps the air just above it lit.
        float height = heightCode(p.z + grid.texel * 0.5);
        if (height < float(data.x & 0xffffu)) {
            return float3(0.0, 0.0, 0.0);
        }
        float4 filtered = unpackUnorm4x8ToFloat(data.y);
        float3 passed = height < float(data.x >> 16u) ? filtered.rgb : float3(1.0, 1.0, 1.0);
        return underClouds ? passed * filtered.a : passed;
    }
};

SunMap sunMapNow(WorldPush push) {
    SunMap map;
    int3 origin = push.sharcGridOrigin.xyz;
    int3 corner = (int3(floor(push.camOffset)) + origin) & ~(SUN_MAP_ANCHOR_BLOCKS - 1);
    map.anchor = float3(corner - origin);
    map.light = push.lightDir.xyz;
    // The sun crosses the sky from east to west and never comes near the z axis.
    map.u = normalize(cross(float3(0.0, 0.0, 1.0), map.light));
    map.v = cross(map.light, map.u);
    map.eye = map.toMap(push.camOffset);
    float innerReach = SUN_MAP_TEXEL_BLOCKS * float(SUN_MAP_SIZE / 2u);
    float outerReach = max(push.fogParams.z * SUN_MAP_REACH, innerReach);
    map.levelScale = pow(outerReach / innerReach, 1.0 / float(SUN_MAP_LEVELS - 1u));
    map.heightReach = outerReach * SUN_MAP_HEIGHT_REACH;
    return map;
}

/**
 * Pass A: follows one sunray down and writes its texel: x = the heights where it was stopped (low half) and where
 * it met its first pane of glass or water (high half), y = what the panes let through (rgb) and the clouds (a).
 */
public void traceSunMapTexel(uint index) {
    SunMap map = sunMapNow(worldPush);
    float texel = SUN_MAP_TEXEL_BLOCKS;
    for (uint level = index / (SUN_MAP_SIZE * SUN_MAP_SIZE); level > 0u; level--) {
        texel *= map.levelScale;
    }
    int2 cell = map.firstCell(texel) + int2(index % SUN_MAP_SIZE, index / SUN_MAP_SIZE % SUN_MAP_SIZE);
    float2 across = (float2(cell) + 0.5) * texel;
    float3 besideEye = map.anchor + map.u * across.x + map.v * across.y + map.light * map.eye.z;
    float3 start = besideEye + map.light * SUN_MAP_START_BLOCKS;
    float end = SUN_MAP_START_BLOCKS + map.heightReach;

    // From surface to surface: light goes on through glass and water, and stops at anything else.
    float firstPane = -1.0;
    float stopped = -1.0;
    float from = 0.0;
    for (int i = 0; i < SUN_MAP_MAX_PANES; i++) {
        traceSunRay(start, from, -map.light, end, texel);
        stopped = payload.hitT;
        uint material = payloadMaterial();
        if (stopped < 0.0 || (material != MATERIAL_WATER && material != MATERIAL_DIELECTRIC)) {
            break;
        }
        firstPane = firstPane < 0.0 ? stopped : firstPane;
        from = stopped + 4.0e-3;
    }

    // An ordinary shadow ray up from the end of the lit stretch knows best how much the panes swallow.
    float3 passed = float3(1.0, 1.0, 1.0);
    if (firstPane >= 0.0) {
        float bottom = (stopped < 0.0 ? end : stopped) - 1.0e-2;
        passed = frequentVisibility(start - map.light * bottom, map.light, bottom).transmittance;
    }
    // Every point of the ray below the clouds lies in the same cloud shadow.
    float3 fromCamera = besideEye - worldPush.camOffset;
    float toDeck = (worldPush.clouds.w - fromCamera.y) / max(map.light.y, 1.0e-4);
    float cloud = cloudSunShadow(worldPush, fromCamera + map.light * (toDeck - 1.0), map.light);

    float top = map.eye.z + SUN_MAP_START_BLOCKS;
    uint solidCode = stopped < 0.0 ? 0u : uint(map.heightCode(top - stopped) + 0.5);
    uint paneCode = firstPane < 0.0 ? 0u : uint(map.heightCode(top - firstPane) + 0.5);
    DevicePtr<uint2>(worldPush.sunMapAddr)[index] =
            uint2(solidCode | (paneCode << 16u), packUnorm4x8(float4(passed, cloud)));
}

/** A straight path through the map: ask at(t) for the sunlight at distance t. */
public struct SunMapPath {
    SunMap map;
    float3 start;
    float3 direction;
    float cloudsAt;  // height of the cloud deck over the path's start...
    float climb;     // ...and how much higher the path is per block

    // The share of the sunlight that arrives there, per colour (see SunMap.sunlight). Beyond the map: all of it.
    public float3 at(WorldPush push, float t, float2 dither) {
        float3 p = start + direction * t;
        SunMapGrid grid = map.gridAt(p);
        if (grid.level == SUN_MAP_LEVELS) {
            return float3(1.0, 1.0, 1.0);
        }
        return map.sunlight(push, grid, p, climb * t < cloudsAt, dither);
    }
};

public SunMapPath sunMapPath(WorldPush push, float3 originBlock, float3 dir) {
    SunMapPath path;
    path.map = sunMapNow(push);
    path.start = path.map.toMap(originBlock);
    path.direction = path.map.turned(dir);
    path.cloudsAt = push.clouds.w - (originBlock.y - push.camOffset.y);
    path.climb = dir.y;
    return path;
}

/**
 * The share of the sunlight that falls on one side of a surface (`side` is its normal there), with shadow edges as
 * soft as the grid is coarse. False where the map does not reach: `light` then says nothing.
 */
public bool sunMapOnSurface(WorldPush push, float3 blockPos, float3 side, float2 dither, out float3 light) {
    light = float3(0.0, 0.0, 0.0);
    SunMap map = sunMapNow(push);
    float3 p = map.toMap(blockPos);
    SunMapGrid grid = map.gridAt(p);
    if (grid.level == SUN_MAP_LEVELS || abs(p.z - map.eye.z) > map.heightReach) {
        return false;
    }
    p += map.turned(side) * (grid.texel * SUN_MAP_SURFACE_LIFT);
    light = map.sunlight(push, grid, p, blockPos.y - push.camOffset.y < push.clouds.w, dither);
    return true;
}
