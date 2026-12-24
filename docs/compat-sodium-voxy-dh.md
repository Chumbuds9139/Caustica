# Sodium, Voxy and Distant Horizons

What Caustica does when these mods are installed, what was verified, and what the limits are.
Versions checked against: Sodium 0.9.2 / 0.9.3-beta.4 / 0.9.4, Voxy 0.2.20-beta / 0.2.21-beta, Distant Horizons 3.3.4 and
3.4.1, all for Minecraft 26.3, and Distant Horizons 3.4.1 for Minecraft 26.4.

None of the three is required. Nothing from them is bundled, and no class of theirs is referenced
unless the mod is present.

## GPU timeout ("5s timeout" / device loss)

Vanilla's `VulkanCommandEncoder.submit()` waits at most five seconds for the submission two frames
back and throws `5s timeout reached when waiting for VK semaphore`; `VulkanGpuSurface.acquireNextTexture()`
does the same for the swapchain (`GPU timeout attempting to acquire next frame`). Both end the game.

For a path tracer the GPU can be alive and simply slow for longer than that: video memory
oversubscription, a driver compiling a ray-tracing pipeline, a large BVH refresh, the window being
occluded. `RtGpuWatchdog` therefore repeats the same vanilla wait in five-second slices:

* each slice still runs the real Vulkan call, so `VK_ERROR_DEVICE_LOST` surfaces on the next slice
  through the normal crash path with the `VK_EXT_device_fault` report;
* every slice that expires logs what Caustica has in flight and the VMA heap budgets — a heap marked
  "over budget" means video memory is oversubscribed and the render scale, samples per pixel or LOD
  distance should come down;
* after `stability.gpu-timeout-seconds` (default 60, 5–600; 5 restores vanilla behaviour) the vanilla
  exception is thrown exactly as before.

This removes the crash for a slow-but-alive GPU. It cannot revive a device the driver or the OS has
actually reset (for example a Windows TDR); that case is still fatal, as in vanilla.

## TDR guard (GPU reset by Windows)

Windows resets a GPU it cannot get a response from for about two seconds. The game sees
`VK_ERROR_DEVICE_LOST` and cannot continue, so the only protection is to keep every frame far below
that. A path-traced frame costs roughly resolution x samples x bounces; settings the hardware cannot
afford, or exhausted video memory, are how frames get that long.

`RtLoadGovernor` owns the two cheapest cost levers, samples per pixel and maximum bounces, and treats
the configured values as an upper bound:

* **Slow start** - tracing begins at 1 sample / 2 bounces and climbs one step at a time, only while the
  measured frame time predicts the next step still fits. An unaffordable setting is never submitted
  at full cost, so the first frame after joining a world or raising a slider cannot be the fatal one.
* **Back-off** - a GPU-bound frame over the target sheds samples, then bounces; one over three times
  the target drops straight to the minimum.
* **CPU hitches are ignored** - only frames in which the render thread was actually blocked waiting
  for the GPU count, so chunk loading or a menu pause does not cost image quality.

Each reduction is logged ("TDR guard: ..."). Config, section `stability`:

| Key | Default | Meaning |
| --- | --- | --- |
| `tdr-guard` | `true` | Enable the guard. `false` always traces at the configured samples/bounces. |
| `tdr-guard-frame-ms` | `350` | GPU frame time to stay under, 100-1500. Raise it only if you deliberately run at very low frame rates. |
| `validate-tlas` | `true` | Before each frame's top-level acceleration structure is built, drop instances that point at a destroyed bottom-level structure or carry a non-finite transform. Either would be a lost device; a dropped instance is logged as `TLAS audit:`. |

What it does not cover: the guard limits the tracer's own cost. A reset caused by a driver fault,
overheating, an unstable overclock, or video memory exhausted by something it does not control can
still happen; the log line and the VMA heap budgets printed by the watchdog tell these cases apart.

## Destroyed textures (device loss with a READ_INVALID fault)

A crash log from a multiplayer session showed a different failure from an overloaded GPU: the
`VK_EXT_device_fault` report listed shader instruction faults and a `READ_INVALID` address that
belonged to no live Caustica buffer, one frame after a resource reload finished. Video memory was far
below its budget. That is a shader sampling an image that no longer exists.

Entity, item and particle textures are bound into a bindless array, and the slot for each was cached
by render type or by texture location. Minecraft destroys and re-creates textures while the game runs
(a player skin finishing its download, a server resource pack, a mod re-registering a dynamic texture,
the later stages of a reload), and the render type keeps its identity across that, so the array went
on describing the destroyed image. Two changes close this:

* every cached view is checked for liveness when used, and once per frame every slot whose texture has
  been closed is re-pointed at the block atlas before the trace, so neither freshly captured nor cached
  geometry can sample freed memory (`RtEntityTextures`, `RtBindlessSlotTable.retireDeadOwners`);
* after a resource reload, ray tracing now stays suspended until the reload has completed, not merely
  until the block atlas has changed.

## Sodium

Sodium replaces the vanilla Video Settings screen, which is where the "Ray Tracing Settings..." button
lives. Caustica registers a `sodium:config_api_user` entrypoint (`compat/sodium/CausticaSodiumConfig`),
so it shows up in Sodium's mod list with:

* **Ray Tracing Settings...** — opens the complete hub: every sub-screen, the per-page and global
  "Reset to Defaults", frame generation, SHaRC, and the Distant Horizons / Voxy tools.
* **Image & Upscaling / Display / World / Advanced** — native Sodium pages built from the same option
  rows the hub uses, so a change made there runs the same listener (config write, rebuild request).

Notes:

* Native pages follow Sodium's model: changes take effect when you press **Apply**.
* Sodium's "reset" restores the value the game started with. Factory defaults are the hub's
  "Reset to Defaults" buttons, which know each setting's real default and unit.
* Rows that depend on another choice (the per-upscaler quality rows, cloud coverage) are listed as
  they were when the game finished loading; use the hub for the screens that rearrange themselves.
* Sodium treats an exception during registration as fatal, so every row and page is built defensively
  and an unrepresentable row is skipped with a log line instead.

## Distant Horizons

DH's LOD vertex buffers are captured as they are built (`DistantHorizonsLodBufferMixin`) and turned
into BLASes by `RtDistantHorizonsTerrain`.

DH 3.3 uploads 16-byte vertices. DH 3.4 adds a third buffer list and a 24-byte format with sub-block
offsets, which its Vulkan renderer uses. The mixin has one handler for each release's upload method, and
`DhQuadLayout` converts both formats into one layout while capturing. What DH 3.4 changed and how each
part is handled is [below](#distant-horizons-34).

DH drains its render-thread task queue (buffer creation, upload, disposal) from a hook inside
`LevelRenderer`'s frame graph. While the path tracer owns the image that frame graph is cancelled, so
the queue was only serviced by DH's once-per-second fallback timer with a half-second budget: LOD
streaming crawled and every tick was a visible hitch. Caustica now calls
`RenderThreadTaskHandler.runRenderThreadTasks()` itself on every frame in which the vanilla world
pass is skipped.

### Distant Horizons 3.4

DH 3.4.0 and 3.4.1 changed how DH hands over its LODs; DH 3.3.x keeps working.

- `LodBufferContainer.tryMakeAndUploadBuffersAsync` is now `(long, IClientLevelWrapper, ArrayList opaque,
  ArrayList transparent, ArrayList withoutSsao, EDhApiTerrainVertexFormat)`.
  `DistantHorizonsLodBufferMixin` has one handler per DH line, each selecting its exact descriptor
  (`DistantHorizonsCompat.UPLOAD_SELECTOR_DH33` / `_DH34`). Selecting by name alone would match both
  methods, and Mixin rejects a handler whose argument count differs from its target even with
  `require = 0`.
- The mixin moved to its own non-required config, `caustica.compat.mixins.json`. If a future DH breaks
  it, Mixin logs a warning instead of stopping the game. `DistantHorizonsCompat` also logs once when the
  upload method matches neither selector, since that would otherwise only show as missing LODs.
- The Blaze (Vulkan) renderer uploads `POS_META_COLOR_MATERIAL_NORMAL_TEXTURE_OFFSET`: 24 bytes per
  vertex, the 16-byte layout plus a sub-block offset, flags, UV and a packed normal. `DhQuadLayout`
  converts both formats into one 16-byte layout while capturing, so captured meshes use the same memory
  as before and the Voxy mesher's output is unchanged. The size comes from the format's
  `bytesPerVertex`; an unknown size is logged once and not captured.
- With the 24-byte format DH places vertices between blocks: lowered fluid tops (`vertexY - 1` plus
  `subY`) in every ring and, in the nearest ring, block-model quads (slabs, stairs, fences, lanterns,
  ...) with signed positions. The decoder adds the sub-block offset and reads signed positions.
- The third list is not captured. It holds the quads of models that turn off ambient occlusion
  (`useAmbientOcclusion()`); in vanilla those are cross-shaped plants, crops, torches, rails, redstone
  dust, ladders, vines, glow lichen, lily pads and flower pots. Their shapes are cut out of DH's texture
  atlas, which the ray-traced proxy does not have, so they would become opaque sheets. For the same
  reason, a quad that DH marks as part of a flat model hugging a face (one plane, less than a sixteenth
  of a block from it) is skipped in the other two lists; in vanilla that is only pale moss carpet's
  hanging sides.
- DH draws the grass overlay on a grass block's side as a second quad on the same corners. Coincident
  cut-out quads facing the same way are merged into one with the average colour, because two opaque
  quads in one plane flicker against each other in a BLAS.
- Models that keep ambient occlusion on can still hold zero-thickness planes, whose two faces arrive as
  two quads on the same corners winding opposite ways: seagrass, chains, campfire flames, lantern
  handles, pointed dripstone, candle wicks and more. In the opaque pass such a set is dropped, since an
  opaque sheet would wall off its cell. Solid shapes produce such a pair only where two faces press
  together, which cannot be seen either. One-sided planes, such as a shelf front or a mushroom block's
  faces, stay, and the glass pass keeps both faces.
- `core.render.RenderParams` is now `core.render.RenderParam`, with the same fields.
  `DistantHorizonsCompat` takes the type from the `ClientApi.RENDER_PARAMS` field, whose name did not
  change.
- Not new in 3.4, found while reading the format: byte 6 of each vertex holds sky light and block light,
  but Caustica read bytes 13 and 14 (normal index and texture tile) as light. Distant DH emitters now
  take their brightness from block light, the brightest of the quad's four vertices, as Voxy's LODs do.
  Distant lava and glowstone are brighter than before.

Dropping two-sided planes is an untested tuning call. DH rounds model corners to 1/256 of a block, so
the 0.002 to 0.01 pixel thin shells of azalea bushes, big dripleaf leaves and the scaffolding top also
count as planes. (Powder snow and mangrove roots have such shells too, but DH draws full blocks as boxes,
not models.) In the nearest ring this removes seagrass, chains, pointed dripstone, spore blossoms, azalea
bushes, big dripleaf, scaffolding tops, campfire flames and lantern handles. Colliding ones such as
chains and dripstone may still show as boxes in DH's coarser rings, which draw no models. If the gaps
look worse than opaque sheets, pass `false` instead of `!transparentPass` to
`DhQuadLayout.cleanCoincidentCutouts` in `RtDistantHorizonsTerrain.appendDhSlices` and
`decodePassForTest`.

Unit tests write vertices the way DH does (a transcription of DH's `putVertex`, `putQuad` and
`putModelQuad`) and check positions, flags, light, the grass overlay merge and the decoded proxy. On
16-byte input the decoder writes the same proxy as before, apart from emitter brightness and the sign of
zero normal components (the face normal now comes from the quad's diagonals).

## Voxy

Unmodified Voxy cannot run next to a Vulkan renderer for two reasons, both handled:

1. It wraps `GpuBackend.createDevice` and throws `Voxy does not presently support vulkan`, which makes
   Minecraft fall back to OpenGL — where Caustica is inactive. `MinecraftVoxyBackendMixin` wraps the same
   call from outside and, for the Vulkan backend only, calls the backend directly.
2. Its client initialisation and its renderer are OpenGL. On Vulkan, `VoxyClientMixin` replaces the
   initialisation with the one step the data engine needs (registering the instance factory) and
   `VoxyConfigMixin` answers `isRenderingEnabled()` with `false`, so Voxy's render system is never
   constructed. Voxy's saved settings are not modified.

Voxy's storage and ingest engine keeps working: loaded chunks are voxelised and persisted as usual.
`VoxyNativeBridge` reads that data (reflection only), selects a gap-free quadtree of cells around the
camera — 1-block voxels out to 256 blocks, one level coarser per doubling of distance — meshes each
cell on a worker thread with `VoxyLodMesher`, and hands the result to the same LOD proxy DH uses.

`VoxyPalette` looks up what a block shows on each side in its model: sprite, material, tint source and
light. Tints are the game's own, worked out per biome. A quad names its look by an id (`LodLooks`,
`DhQuadLayout.FLAG_LOOK`), and the proxy turns that into a record like those of the terrain nearby, so that
the same shader code (`shadeTerrain` in `surface.slang`) shades both. Water is a dielectric with its surface
a ninth of a block below the top of its cell; a coarse cell that holds the sea level ends there. When the
resource packs change, all of this is made anew.

Voxy stores daylit air where it has not seen the world. A column of nothing but air beside ground that
goes down to the bottom of the world counts as missing: the sea gets no wall there, and the wall of the
ground is plain rock below its top 8 cells, which keeps it to a few large quads.

Config (`config/caustica.toml`, section `stability`):

| Key | Default | Meaning |
| --- | --- | --- |
| `voxy-vulkan-bridge` | `true` | Keep the Vulkan backend when Voxy is installed. `false` restores Voxy's veto (the game then runs on OpenGL without ray tracing). Needs a restart. |
| `voxy-lods` | `true` | Ray trace Voxy LODs (the "Voxy LODs" toggle in the RT settings). |
| `voxy-lod-distance-chunks` | `96` | LOD distance for ray tracing, 32–512. Separate from Voxy's own render distance on purpose. |
| `voxy-lod-seal-caves` | `true` | Fill air that cannot be reached from the sky before meshing a LOD cell (overworld-like dimensions only). Sealed caves cost triangles and BLAS memory and are never seen at LOD distance. Flooded caves are filled too, from 4 blocks beyond the open water. |

Limits:

* Voxy's own image features (its fog, SSAO, Iris integration) belong to its OpenGL renderer and are not
  used; the LODs are lit by the path tracer instead.
* Blocks that do not fill most of a cell (plants, torches, fences, panes) are omitted. Snow layers and
  carpets colour the top of the block below them.
* A coarse cell shows one block of the eight it stands for, with its texture at the usual size.
* The random rotation and the model variants of the terrain nearby are not repeated.
* When both Voxy and Distant Horizons are installed, Voxy is preferred while it has data and DH is the
  fallback, as before.
* A Voxy build that exposes the older `CausticaBridge` class keeps using that path unchanged.

## What has and has not been verified

Verified without a GPU: the mod compiles against 26.3 and passes its test suite and ABI contract; the
Sodium registration sequence was executed against Sodium 0.9.3's real implementation classes; the Voxy
bridge was run against a real Voxy 0.2.20 `WorldEngine` (API resolution, voxel layout, block
classification, section reference counting, change notifications); and the whole mixin set was applied
by Fabric's Knot loader with Sodium 0.9.3-beta.4, Voxy 0.2.20 and Distant Horizons 3.3.4 installed
together, confirming every injection lands and that Caustica's `createDevice` wrapper sits outside
Voxy's. On Minecraft 26.3, Fabric Loader 0.19.5 also applied the mixin set with Distant Horizons 3.4.1
and, separately, 3.3.4. In each, DH's upload method calls the handler for its release, the other handler
binds to nothing, and no Mixin warning mentions Caustica. The upload-method check accepts both, the
vertex sizes read from DH 3.4.1's format enum are 16 and 24, and every DH class, field and method
`DistantHorizonsCompat` reflects on resolved in both. On Minecraft 26.4, Fabric Loader 0.20.1 gave the
same results with Distant Horizons 3.4.1 and with a 3.3.4 whose Minecraft dependency was relaxed for
the test.

Not verified: anything that needs a running game on ray-tracing hardware — the image, frame pacing,
memory use at large LOD distances, and behaviour with other mods installed alongside.

## Reading a device-loss report

When the GPU is lost Caustica logs the `VK_EXT_device_fault` report and resolves each fault address:

- `'<label>' range=...` - the address is inside a live Caustica buffer.
- `USE AFTER FREE of '<label>' ... destroyed N ms before this report` - the address belonged to a buffer
  Caustica destroyed recently (the last 262144 frees are remembered; the report says how many seconds that covers). This names the buffer whose lifetime
  is wrong.
- `unresolved, not a live or recently destroyed Caustica buffer` - the address is not Caustica buffer
  memory at all: an out-of-range index in a shader, an image, or the driver's own memory.

Entity meshes are also scrubbed of non-finite vertex positions before upload (`RT entities: replaced ...`),
because a NaN appearing during an acceleration-structure refit is undefined behaviour in Vulkan.
