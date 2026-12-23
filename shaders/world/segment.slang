// PathSegment — a resumable continuation — plus its packed 48-byte buffer form. This is the record
// the primary pass writes and the indirect pass reads. Depends on medium.


// Everything needed to resume tracing from a point in the scene. The path tracer takes one of these and
// may hand back another, which is how a dielectric's two Fresnel continuations are traced without
// instantiating the path tracer twice: the second branch is DATA, not a second inlined copy. `throughput`
// already carries the branch weight, so segments are simply summed.
//
// This is deliberately shaped like a record that could live in a buffer rather than a register: the
// planned split into a primary/guide pass and an indirect pass hands continuations between dispatches,
// and this is the payload it would write.

import world_common;
import world_core;
import medium;

public struct PathSegment {
    public float3 ro;
    public float3 rd;
    public float3 throughput;
    public MediumStack medium;
    public float rayConeWidth;
    public float rayConeSpread;
    public uint seed;
    public int bounce;          // interfaces already consumed, so RR start and the bounce cap stay global
    public bool showCelestial;
    // Fresnel probability of the camera-to-first-interface prefix. Pass A's throughput already contains
    // water transmittance, which can underflow on long grazing rays; keeping the branch weight in its own
    // lane lets Pass B restore the missing prefix in-scatter without dividing by a clamped transmittance.
    public float prefixScatterWeight;
    public uint cameraHit;      // CAMERA_HIT_*: what pass A already found along this segment
};

// Pass A traces the camera ray first, and what it found is what pass B's first step needs, so the ray is not
// traced again. A surface is handed over whole (storeCameraSurface); for the sky pass B only runs the miss shader.
public static const uint CAMERA_HIT_UNKNOWN = 0u; // not a camera ray, or not handed over: trace it
public static const uint CAMERA_HIT_SKY = 1u;
public static const uint CAMERA_HIT_SURFACE = 2u;

public PathSegment makePathSegment(float3 ro, float3 rd, float3 throughput, MediumStack medium,
                            float rayConeWidth, float rayConeSpread, uint seed,
                            int bounce, bool showCelestial) {
    PathSegment s;
    s.ro = ro;
    s.rd = rd;
    s.throughput = throughput;
    s.medium = medium;
    s.rayConeWidth = rayConeWidth;
    s.rayConeSpread = rayConeSpread;
    s.seed = seed;
    s.bounce = bounce;
    s.showCelestial = showCelestial;
    s.prefixScatterWeight = 0.0;
    s.cameraHit = CAMERA_HIT_UNKNOWN;
    return s;
}
// field is a uint, so Std430DataLayout gives this an exact 48-byte stride.
public struct PackedPathSegment {
    public float3 ro;
    public uint rd;
    public uint throughput;
    public PackedMediumStack medium;
    public uint rayCone;
    public uint seed;
    public uint pathFlags;
    public uint nextRecord;
};

public static const uint PATH_NO_NEXT = 0xffffffffu;

public float2 octEncode(float3 direction) {
    float3 n = direction / max(abs(direction.x) + abs(direction.y) + abs(direction.z), 1.0e-20);
    float2 signNotZero = float2(n.x >= 0.0 ? 1.0 : -1.0, n.y >= 0.0 ? 1.0 : -1.0);
    float2 oct = n.z >= 0.0 ? n.xy : (1.0 - abs(n.yx)) * signNotZero;
    return oct * 0.5 + 0.5;
}

public float3 octDecode(float2 encoded) {
    float2 oct = encoded * 2.0 - 1.0;
    float3 n = float3(oct, 1.0 - abs(oct.x) - abs(oct.y));
    if (n.z < 0.0) {
        float2 signNotZero = float2(n.x >= 0.0 ? 1.0 : -1.0, n.y >= 0.0 ? 1.0 : -1.0);
        n.xy = (1.0 - abs(n.yx)) * signNotZero;
    }
    return normalize(n);
}

public uint packUnorm16x2(float2 v) {
    uint2 q = uint2(round(clamp(v, 0.0, 1.0) * 65535.0));
    return q.x | (q.y << 16u);
}

public float2 unpackUnorm16x2(uint p) {
    return float2(p & 0xffffu, p >> 16u) / 65535.0;
}

// DXGI_FORMAT_R9G9B9E5_SHAREDEXP, implemented locally because Slang exposes no packing intrinsic.
public uint packRgb9e5(float3 value) {
    float3 v = clamp(value, 0.0, 65408.0);
    float maxChannel = max(v.x, max(v.y, v.z));
    uint exponent = maxChannel < exp2(-16.0)
            ? 0u : uint(floor(log2(maxChannel))) + 16u;
    exponent = min(exponent, 31u);
    float scale = exp2(float(int(exponent) - 24));
    uint maxMantissa = uint(floor(maxChannel / scale + 0.5));
    if (maxMantissa == 512u && exponent < 31u) {
        exponent++;
        scale *= 2.0;
    }
    uint3 mantissa = min(uint3(floor(v / scale + 0.5)), uint3(511u, 511u, 511u));
    return mantissa.x | (mantissa.y << 9u) | (mantissa.z << 18u) | (exponent << 27u);
}

public float3 unpackRgb9e5(uint p) {
    float scale = exp2(float(int(p >> 27u) - 24));
    return float3(p & 0x1ffu, (p >> 9u) & 0x1ffu, (p >> 18u) & 0x1ffu) * scale;
}

public PackedPathSegment packPathSegment(PathSegment seg, uint nextRecord) {
    PackedPathSegment p;
    p.ro = seg.ro;
    p.rd = packUnorm16x2(octEncode(seg.rd));
    p.throughput = packRgb9e5(seg.throughput);
    p.medium = packMediumStack(seg.medium);
    p.rayCone = packHalf2(float2(seg.rayConeWidth, seg.rayConeSpread));
    p.seed = seg.seed;
    p.pathFlags = (uint(seg.bounce) & 15u)
            | (seg.showCelestial ? 1u << 8u : 0u)
            | (seg.cameraHit << 9u)
            // Bits 11..26 carry the 16-bit UNORM prefix-scatter Fresnel weight.
            | ((uint(round(saturate(seg.prefixScatterWeight) * 65535.0)) & 0xffffu) << 11u);
    p.nextRecord = nextRecord;
    return p;
}

public PathSegment unpackPathSegment(PackedPathSegment p) {
    float2 cone = unpackHalf2(p.rayCone);
    PathSegment seg = makePathSegment(p.ro, octDecode(unpackUnorm16x2(p.rd)),
            unpackRgb9e5(p.throughput), unpackMediumStack(p.medium), cone.x, cone.y, p.seed,
            int(p.pathFlags & 15u), (p.pathFlags & (1u << 8u)) != 0u);
    seg.prefixScatterWeight = float((p.pathFlags >> 11u) & 0xffffu) / 65535.0;
    seg.cameraHit = (p.pathFlags >> 9u) & 3u;
    return seg;
}

public PathSegment loadPathSegment(uint recordIndex) {
    return unpackPathSegment(ConstPtr<PackedPathSegment>(pc.pathQueueAddr)[recordIndex]);
}

// The queue holds two records per pixel: the segment itself, then this one for the second branch of a split.
public uint secondRecordIndex() {
    uint2 dimensions = DispatchRaysDimensions().xy;
    uint2 pix = DispatchRaysIndex().xy;
    return (dimensions.y + pix.y) * dimensions.x + pix.x;
}

// The surface a camera ray ended on (the module-level payload), kept in the pixel's second record, which only a
// split uses otherwise. Same size as a segment, field for field, so nothing is lost on the way.
struct PackedSurface {
    uint4 a;
    uint4 b;
    uint4 c;
};

public void storeCameraSurface() {
    PackedSurface s;
    s.a = uint4(packHalf2(float2(payload.albedo.xy)), packHalf2(float2(payload.albedo.z, payload.normal.x)),
                packHalf2(float2(payload.normal.yz)), asuint(payload.hitT));
    s.b = uint4(packHalf2(float2(payload.motionPrev.xy)), packHalf2(float2(payload.motionPrev.z, payload.f0.x)),
                packHalf2(float2(payload.f0.yz)), payload.flags);
    s.c = uint4(payload.roughMetal, payload.emissionSss, payload.iorTransmission, payload.rayCone);
    DevicePtr<PackedSurface>(pc.pathQueueAddr)[secondRecordIndex()] = s;
}

public void loadCameraSurface() {
    PackedSurface s = ConstPtr<PackedSurface>(pc.pathQueueAddr)[secondRecordIndex()];
    half2 split = half2(unpackHalf2(s.a.y));
    payload.albedo = half3(half2(unpackHalf2(s.a.x)), split.x);
    payload.normal = half3(split.y, half2(unpackHalf2(s.a.z)));
    payload.hitT = asfloat(s.a.w);
    split = half2(unpackHalf2(s.b.y));
    payload.motionPrev = half3(half2(unpackHalf2(s.b.x)), split.x);
    payload.f0 = half3(split.y, half2(unpackHalf2(s.b.z)));
    payload.flags = s.b.w;
    payload.roughMetal = s.c.x;
    payload.emissionSss = s.c.y;
    payload.iorTransmission = s.c.z;
    payload.rayCone = s.c.w;
}

// ---- What a path keeps while its rays are under way.
//
// The GPU cannot hold registers during a trace. Whatever a raygen still needs afterwards is written to memory
// before the ray and read back after it, for every pixel and every ray, so each value a path carries from one
// bounce to the next costs time on all of them. The types below keep that set small: yes/no state shares one
// word, the media travel packed the way the queue record packs them, and light goes straight into the pixel's
// sums. When the bounce loop needs something new, prefer re-reading or recomputing it after the trace over
// carrying it across.

// The lobe a path's light belongs to, for NRD's two signals. The first surface that picks a direction decides it.
public static const uint LOBE_OPEN = 0u; // nothing has picked yet; such light counts as diffuse
public static const uint LOBE_DIFFUSE = 1u;
public static const uint LOBE_SPECULAR = 2u;

public struct PathFlags {
    public uint bits;

    bool has(uint bit) { return (bits & bit) != 0u; }
    [mutating] void put(uint bit, bool on) { bits = on ? (bits | bit) : (bits & ~bit); }

    // The next ray is one the eye looks along: a camera ray, or one off a specular surface (see tracePath).
    public property bool showCelestial { get { return has(1u); } set { put(1u, newValue); } }
    // A shadow ray has brought an earlier vertex its sunlight, so nothing further on may show it the sun's disc.
    public property bool sunSampled { get { return has(64u); } set { put(64u, newValue); } }
    // Lamp sampling at the previous vertex already covered the listed emitters this ray can hit.
    public property bool emittersSampled { get { return has(2u); } set { put(2u, newValue); } }
    // A diffuse or rough lobe has blurred what the path sees from here on.
    public property bool scatteredRough { get { return has(4u); } set { put(4u, newValue); } }
    // The path still owes its first lamp-lit surface the ReSTIR estimate.
    public property bool restirPending { get { return has(8u); } set { put(8u, newValue); } }
    // One of the paths that warm the SHaRC cache.
    public property bool updatesSharc { get { return has(16u); } set { put(16u, newValue); } }
    // The next hit's distance is the one NRD wants for this path's lobe.
    public property bool awaitsHitDistance { get { return has(32u); } set { put(32u, newValue); } }
    public property uint lobe {
        get { return (bits >> 8u) & 3u; }
        set { bits = (bits & ~(3u << 8u)) | (newValue << 8u); }
    }
    // Faces of glass and water the eye has looked through that were not counted as bounces.
    public property uint freeLayers {
        get { return (bits >> 10u) & 15u; }
        set { bits = (bits & ~(15u << 10u)) | (newValue << 10u); }
    }
    public property int firstBounce {
        get { return int((bits >> 16u) & 15u); }
        set { bits = (bits & ~(15u << 16u)) | ((uint(newValue) & 15u) << 16u); }
    }
    public property uint cameraHit { // CAMERA_HIT_*
        get { return (bits >> 20u) & 3u; }
        set { bits = (bits & ~(3u << 20u)) | (newValue << 20u); }
    }
};

// MediumStack in three words, exactly as PackedPathSegment stores it. An index of refraction is never negative,
// so its sign says whether that medium is water.
public struct PackedMediumStack {
    public uint currentExtinction;
    public uint outerExtinction;
    public uint iors;

    public bool inWater() { return (iors & 0x8000u) != 0u; }
};

public PackedMediumStack packMediumStack(MediumStack stack) {
    PackedMediumStack p;
    p.currentExtinction = packRgb9e5(stack.current.extinction);
    p.outerExtinction = packRgb9e5(stack.outer.extinction);
    p.iors = packHalf2(float2(stack.current.ior, stack.outer.ior))
            | (stack.current.water ? 0x8000u : 0u) | (stack.outer.water ? 0x80000000u : 0u);
    return p;
}

public MediumStack unpackMediumStack(PackedMediumStack p) {
    float2 iors = abs(unpackHalf2(p.iors));
    MediumStack stack;
    stack.current.ior = iors.x;
    stack.current.extinction = unpackRgb9e5(p.currentExtinction);
    stack.current.water = p.inWater();
    stack.outer.ior = iors.y;
    stack.outer.extinction = unpackRgb9e5(p.outerExtinction);
    stack.outer.water = (p.iors & 0x80000000u) != 0u;
    return stack;
}

// Light gathered by all paths of one pixel, summed per lobe because NRD filters the two apart. The picture is
// their total, so no third sum is carried for it.
public struct PixelLight {
    public float3 diffuse;
    public float3 specular;
    public uint hitDistances; // packHalf2: nearest first-bounce hit of each lobe, 0 = no data (REBLUR's convention)

    [mutating] public void add(float3 radiance, uint lobe) {
        if (lobe == LOBE_SPECULAR) {
            specular += radiance;
        } else {
            diffuse += radiance;
        }
    }

    // For a surface that has not picked the path's lobe yet: each part goes to its own sum.
    [mutating] public void add(float3 diffusePart, float3 specularPart, uint lobe) {
        if (lobe == LOBE_OPEN) {
            diffuse += diffusePart;
            specular += specularPart;
        } else {
            add(diffusePart + specularPart, lobe);
        }
    }

    [mutating] public void addHitDistance(float hitT, uint lobe) {
        if (hitT <= 0.0) {
            return;
        }
        float2 nearest = unpackHalf2(hitDistances);
        if (lobe == LOBE_SPECULAR) {
            nearest.y = nearest.y > 0.0 ? min(nearest.y, hitT) : hitT;
        } else {
            nearest.x = nearest.x > 0.0 ? min(nearest.x, hitT) : hitT;
        }
        hitDistances = packHalf2(nearest);
    }
};
