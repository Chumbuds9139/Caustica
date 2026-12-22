"""Numpy transcription of the volumetric density function in shaders/world/clouds.slang.

Run from anywhere; the shader is located relative to this file. Requires numpy only.

Written against the shader source, line by line: same integer hash (uint32 wraparound included), same
lattice periods, same smoothstep conventions, same stage order. `density()` corresponds to
cloudVolumeDensity() for CLOUD_STYLE_VOLUMETRIC, `formation_thickness()` to cloudFormationThickness(),
`formation_base()` to cloudFormationBase(). The shader reads its noise from tables that RtCloudNoise.java
fills; `noise2()` works the 2D fields out on the spot, and `shape_volume()` builds the 3D table the same way.

Why this exists: the shader can only be *compiled* in this environment, not observed, so the properties
the feature is judged on (does a formation's generated extent match the sliders, does the volume close
inside its own bounds, is the field actually 3D) have to be measured on something. The transcription is
only as good as its fidelity to the shader, which is why it stays deliberately literal — no shortcuts,
no re-derived maths.

Constants are read from both sources at import time, so a constant that changes there changes here and a
measurement can never silently describe an older tuning.
"""
import re
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parents[2]
SRC = ROOT / "shaders" / "world" / "clouds.slang"
NOISE_SRC = ROOT / "src/main/java/dev/comfyfluffy/caustica/rt/RtCloudNoise.java"


def _constants(text):
    values = {}
    for m in re.finditer(r"public static const float\s+(\w+)\s*=\s*(-?[\d.]+)\s*;", text):
        values[m.group(1)] = float(m.group(2))
    for m in re.finditer(r"public static const int\s+(\w+)\s*=\s*(\d+)\s*;", text):
        values.setdefault(m.group(1), float(m.group(2)))
    for m in re.finditer(r"static final (?:int|double)\s+(\w+)\s*=\s*([\d.]+)\s*;", text):
        values[m.group(1)] = float(m.group(2))
    return values


C = _constants(SRC.read_text())
N = _constants(NOISE_SRC.read_text())
CELL = C["CLOUD_CELL_BLOCKS"]
MASK = int(C["CLOUD_PERIOD_CELLS"]) - 1  # CLOUD_CELL_MASK = PERIOD_CELLS - 1
U32 = np.uint32(0xFFFFFFFF)

CELL_MASK = C["CLOUD_EDGE_SOFTNESS"]
ISO_BASE = C["CLOUD_ISO_BASE"]
ISO_COVERAGE = C["CLOUD_ISO_COVERAGE"]
ISO_TOP = C["CLOUD_ISO_TOP"]
RIM_BAND = C["CLOUD_RIM_BAND"]
BULGE = C["CLOUD_BULGE"]
SOFTNESS = C["CLOUD_SHAPE_SOFTNESS"]
WARP_BLOCKS = C["CLOUD_WARP_BLOCKS"]
CROWN_START = C["CLOUD_CROWN_START"]
CROWN_VARIANCE = C["CLOUD_CROWN_VARIANCE"]
EROSION = C["CLOUD_EROSION"]
BASE_JITTER = C["CLOUD_BASE_JITTER_BLOCKS"]


def _mix(h):
    """(h ^ (h >> 13)) * 1274126177 ; h ^ (h >> 16), in uint32."""
    h = (h ^ (h >> np.uint32(13))) * np.uint32(1274126177)
    return h ^ (h >> np.uint32(16))


def hash2(ix, iz):
    c = (ix.astype(np.int64) & MASK).astype(np.uint32)
    d = (iz.astype(np.int64) & MASK).astype(np.uint32)
    h = c * np.uint32(374761393) + d * np.uint32(668265263)
    h = _mix(h)
    return (h & np.uint32(0x00FFFFFF)).astype(np.float64) * (1.0 / 16777216.0)


def _cells3(cells_xz, cells_y, salt):
    """Lattice.hashes: random bits for every cell of a lattice of the shape volume, as [z, y, x]."""
    z, y, x = np.meshgrid(np.arange(cells_xz), np.arange(cells_y), np.arange(cells_xz), indexing="ij")
    h = ((x + salt * 131).astype(np.uint32) * np.uint32(374761393)
         + (y + salt * 71).astype(np.uint32) * np.uint32(668265263)
         + (z + salt * 293).astype(np.uint32) * np.uint32(1442695041))
    return _mix(h)


def _frac(x):
    return x - np.floor(x)


def _lerp(a, b, t):
    return a + (b - a) * t


def noise2(x, z):
    ix = np.floor(x); iz = np.floor(z)
    fx = _frac(x); fz = _frac(z)
    ux = fx * fx * (3.0 - 2.0 * fx)
    uz = fz * fz * (3.0 - 2.0 * fz)
    return _lerp(_lerp(hash2(ix, iz), hash2(ix + 1, iz), ux),
                 _lerp(hash2(ix, iz + 1), hash2(ix + 1, iz + 1), ux), uz)


def _value_lattice(cell_xz, cell_y, salt, x, y, z):
    """ValueLattice.at"""
    cells_xz = int(N["VOLUME_XZ_BLOCKS"] / cell_xz); cells_y = int(N["VOLUME_Y_BLOCKS"] / cell_y)
    values = (_cells3(cells_xz, cells_y, salt) & np.uint32(0xFFFFFF)) / 16777216.0
    px = x / cell_xz; py = y / cell_y; pz = z / cell_xz
    ix = np.floor(px).astype(int); iy = np.floor(py).astype(int); iz = np.floor(pz).astype(int)
    fx = px - ix; fy = py - iy; fz = pz - iz
    ux = fx * fx * (3.0 - 2.0 * fx)
    uy = fy * fy * (3.0 - 2.0 * fy)
    uz = fz * fz * (3.0 - 2.0 * fz)
    c = lambda dx, dy, dz: values[(iz + dz) % cells_xz, (iy + dy) % cells_y, (ix + dx) % cells_xz]  # noqa: E731
    near = _lerp(_lerp(c(0, 0, 0), c(1, 0, 0), ux), _lerp(c(0, 1, 0), c(1, 1, 0), ux), uy)
    far = _lerp(_lerp(c(0, 0, 1), c(1, 0, 1), ux), _lerp(c(0, 1, 1), c(1, 1, 1), ux), uy)
    return _lerp(near, far, uz)


def _point_lattice(cell_xz, cell_y, salt, x, y, z):
    """PointLattice.nearest: distance to the nearest point among the 27 cells around, at most 1."""
    cells_xz = int(N["VOLUME_XZ_BLOCKS"] / cell_xz); cells_y = int(N["VOLUME_Y_BLOCKS"] / cell_y)
    h = _cells3(cells_xz, cells_y, salt)
    ox = (h & np.uint32(255)) / 255.0
    oy = ((h >> np.uint32(8)) & np.uint32(255)) / 255.0
    oz = ((h >> np.uint32(16)) & np.uint32(255)) / 255.0
    px = x / cell_xz; py = y / cell_y; pz = z / cell_xz
    ix = np.floor(px).astype(int); iy = np.floor(py).astype(int); iz = np.floor(pz).astype(int)
    best = np.ones(np.broadcast(px, py, pz).shape)
    for dz in (-1, 0, 1):
        for dy in (-1, 0, 1):
            for dx in (-1, 0, 1):
                at = ((iz + dz) % cells_xz, (iy + dy) % cells_y, (ix + dx) % cells_xz)
                best = np.minimum(best, (ix + dx + ox[at] - px) ** 2 + (iy + dy + oy[at] - py) ** 2
                                  + (iz + dz + oz[at] - pz) ** 2)
    return np.sqrt(best)


def shape_volume():
    """RtCloudNoise.volume: the shape and the distance the erosion carves with, as [z, y, x] texels."""
    nx = int(N["VOLUME_XZ"]); ny = int(N["VOLUME_Y"])
    x = ((np.arange(nx) + 0.5) * N["VOLUME_XZ_BLOCKS"] / nx)[None, None, :]
    y = ((np.arange(ny) + 0.5) * N["VOLUME_Y_BLOCKS"] / ny)[None, :, None]
    z = ((np.arange(nx) + 0.5) * N["VOLUME_XZ_BLOCKS"] / nx)[:, None, None]
    b2 = N["BROAD_SECOND_OCTAVE"]; l2 = N["LOBE_SECOND_OCTAVE"]
    silhouette = (_value_lattice(N["BROAD_XZ"], N["BROAD_Y"], 0, x, y, z)
                  + _value_lattice(N["BROAD_XZ"] / 2, N["BROAD_Y"] / 2, 1, x, y, z) * b2) / (1.0 + b2)
    billows = 1.0 - (_point_lattice(N["LOBE_XZ"], N["LOBE_Y"], 2, x, y, z)
                     + _point_lattice(N["LOBE_XZ"] / 2, N["LOBE_Y"] / 2, 3, x, y, z) * l2) / (1.0 + l2)
    carve = _point_lattice(N["DETAIL_XZ"], N["DETAIL_Y"], 4, x, y, z)
    return _lerp(silhouette, billows, N["LOBE_MIX"]), carve


VOLUME = shape_volume()


def sample_volume(px, py, pz):
    """cloudShapeVolume.SampleLevel at a place in blocks: linear between texel centres, repeating."""
    nz, ny, nx = VOLUME[0].shape
    x = px / N["VOLUME_XZ_BLOCKS"] * nx - 0.5
    y = py / N["VOLUME_Y_BLOCKS"] * ny - 0.5
    z = pz / N["VOLUME_XZ_BLOCKS"] * nz - 0.5
    ix = np.floor(x).astype(int); iy = np.floor(y).astype(int); iz = np.floor(z).astype(int)
    fx = x - ix; fy = y - iy; fz = z - iz
    out = []
    for table in VOLUME:
        c = lambda dx, dy, dz: table[(iz + dz) % nz, (iy + dy) % ny, (ix + dx) % nx]  # noqa: E731
        near = _lerp(_lerp(c(0, 0, 0), c(1, 0, 0), fx), _lerp(c(0, 1, 0), c(1, 1, 0), fx), fy)
        far = _lerp(_lerp(c(0, 0, 1), c(1, 0, 1), fx), _lerp(c(0, 1, 1), c(1, 1, 1), fx), fy)
        out.append(_lerp(near, far, fz))
    return out


def smoothstep(a, b, x):
    t = np.clip((x - a) / (b - a), 0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)


def coverage_field(sx, sz):
    p = sx / (CELL * C["CLOUD_WEATHER_DIV"]); q = sz / (CELL * C["CLOUD_WEATHER_DIV"])
    return (noise2(p, q) * 0.60
            + noise2(p * 2.0 + 11.0, q * 2.0 + 11.0) * 0.28
            + noise2(p * 4.0 + 29.0, q * 4.0 + 29.0) * 0.12)


# The formation fields and the warp share the cells of the weather field's second octave (96 blocks) and third
# (48 blocks).
FORMATION_BLOCKS = CELL * C["CLOUD_WEATHER_DIV"] / 2.0


def formation_thickness(sx, sz, min_t, max_t):
    p = sx / FORMATION_BLOCKS; q = sz / FORMATION_BLOCKS
    n = noise2(p + 53.0, q + 97.0) * 0.65 + noise2(p * 2.0 + 7.0, q * 2.0 + 31.0) * 0.35
    t = np.clip((n - 0.28) * 2.5, 0.0, 1.0)
    t = t * t * (3.0 - 2.0 * t)
    return min_t + (max_t - min_t) * t


def formation_base(sx, sz):
    p = sx / FORMATION_BLOCKS; q = sz / FORMATION_BLOCKS
    n = noise2(p * 2.0 + 17.0, q * 2.0 + 41.0)
    return BASE_JITTER * smoothstep(0.22, 0.78, n)


def density(sx, y, sz, cov=0.55, min_t=16.0, max_t=22.0, morph=0.0, detail=True,
            iso_top=None):
    """cloudVolumeDensity for the volumetric style. y is height above the deck's base plane."""
    iso_top = ISO_TOP if iso_top is None else iso_top
    sx = np.asarray(sx, float); y = np.asarray(y, float); sz = np.asarray(sz, float)
    sx, y, sz = np.broadcast_arrays(sx, y, sz)
    out = np.zeros(sx.shape)

    weather = coverage_field(sx, sz)
    threshold = 1.0 - cov
    mask = smoothstep(threshold, threshold + CELL_MASK, weather)
    if not (mask > 0).any():
        return out
    core = np.clip((weather - threshold) / max(1.0 - threshold, 1.0e-3), 0.0, 1.0)
    rim = smoothstep(threshold, threshold + RIM_BAND, weather)

    thickness = formation_thickness(sx, sz, min_t, max_t)
    base = formation_base(sx, sz)
    rel = y - base
    act = (mask > 0) & (rel > 0) & (rel < thickness)
    if not act.any():
        return out
    sx, sz, mask, core, rim = sx[act], sz[act], mask[act], core[act], rim[act]
    rel, thickness = rel[act], thickness[act]
    hf = rel / thickness

    px, py, pz = sx, rel + morph, sz
    wu = sx / FORMATION_BLOCKS; wv = sz / FORMATION_BLOCKS
    wx = noise2(wu, wv) - 0.5
    wz = noise2(wu + 41.0, wv + 17.0) - 0.5
    amp = WARP_BLOCKS * (0.45 + 1.1 * hf)
    px = px + wx * amp
    pz = pz + wz * amp

    shape, carve = sample_volume(px, py, pz)

    crown_noise = noise2(sx / CELL + 29.0, sz / CELL + 13.0)
    crown = CROWN_START + CROWN_VARIANCE * (crown_noise - 0.5)
    envelope = smoothstep(0.0, 0.12, hf) * (1.0 - smoothstep(crown, 1.0, hf)) * rim

    belly = np.clip(1.0 - np.abs(hf - 0.34) * 2.0, 0.0, 1.0)
    iso_core = ISO_BASE - ISO_COVERAGE * np.sqrt(core) * mask - BULGE * belly
    iso = iso_core + (iso_top - iso_core) * (1.0 - envelope)
    d = smoothstep(iso, iso + SOFTNESS, shape)

    if detail:
        erosion = carve * EROSION * (1.0 - d)
        d = np.clip((d - erosion) / np.maximum(1.0 - erosion, 1.0e-4), 0.0, 1.0)

    out[act] = d
    return out


def light_transmittance(tau):
    factors = (1.0, 0.45, 0.18)
    weights = (0.55, 0.30, 0.15)
    return sum(w * np.exp(-tau * f) for w, f in zip(weights, factors))
