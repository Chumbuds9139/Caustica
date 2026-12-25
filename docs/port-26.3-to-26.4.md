# Porting Caustica from Minecraft 26.3 to 26.4

Minecraft 26.4 (released 2026-12-08, Java 25, official names) breaks the 26.3 build in three places: the
toolchain, the RenderPearl render API, and a handful of gameplay classes the renderer reads. This
document records what changed, how each item is handled, and what was and was not verified.

## Versions

| | 26.3 | 26.4 |
|---|---|---|
| Minecraft | 26.3 | **26.4** (`"minecraft": "26.4"` in `fabric.mod.json`; 26.4.1 is at rc) |
| Fabric Loader | 0.19.5 | **0.20.1** (Fabric API 0.169.x needs ≥ 0.20.0) |
| Fabric API | 0.161.0+26.3 | **0.169.3+26.4** |
| Loom | 1.18.2 | **1.19.7** (1.18.2 cannot parse the 26.4 version manifest) |
| Gradle | 9.7.0 | **9.8.2** (Loom 1.19 needs ≥ 9.8.0) |
| Sodium API | 0.9.3+mc26.3 | **0.9.4+mc26.4** |
| Mappings | none | none (still no-remap) |

The wrapper's `distributionSha256Sum` was computed from the downloaded `gradle-9.8.2-bin.zip`; the
published checksum file could not be fetched while porting, so compare it against
`https://services.gradle.org/distributions/gradle-9.8.2-bin.zip.sha256` once.

## API changes and how each is handled

| 26.3 | 26.4 | Handling |
|---|---|---|
| `renderpearl.api.pipeline.RenderPipeline`, `api.vertex.VertexFormat` | `com.mojang.blaze3d.pipeline.RenderPipeline`, `blaze3d.vertex.VertexFormat` | Re-package |
| `RenderPipelines` constants (`CUTOUT_TERRAIN`, `pipeline/banner_pattern`, …) | `renderer.pipeline.RenderPipelines` builds pipelines from variant records; entity pipelines are named `pipeline/entity_<variant>` | The banner check matches `pipeline/entity_banner_pattern`; glint/end-portal/water-mask names still match |
| `RenderSetup.pipeline` | `RenderSetup.pipelineProvider` (one pipeline per OIT stage) | The entity collector reads `RenderType.nonOitPipeline`, the same pipeline 26.3 stored |
| `ColorTargetState(blend, format, mask)`; `createRenderPass(label, view, …)` | Formats live in a `RenderPassLayout`; passes take a layout; `getCompiledPipeline(pipeline, subpass)` | UI overlay composite uses `RenderPassLayouts.COLOR_ONLY` and `core/screentriangle` (`screenquad` is gone) |
| `createRenderPass(label, color, clear, depth, clearDepth)` in the hand / screen-effect passes | `createRenderPass(label, COLOR_DEPTH, color, depth...)` | `GameRendererMixin` redirects argument 2 (colour) and the depth inside the varargs array |
| `LevelRenderer.render(…, terrainFog, fogColor, shouldRenderSky, consistentDepth)` | `render(…, fogBuffer, consistentDepth)` | `LevelRendererMixin` handler re-targeted (still `order = 2000`) |
| `VulkanBackend.createDevice(GpuDebugOptions)`, `VulkanInstance(int, boolean, boolean)` | `createDevice(String, int, GpuDebugOptions)`, `VulkanInstance(String, int, int, boolean, boolean)` | `VulkanBackendMixin`, `VulkanInstanceMixin`, `MinecraftVoxyBackendMixin` re-targeted |
| `AbstractTexture` / `DynamicTexture`; `getTexture(id).getTextureView()` | `TextureHandle` (`textureView()`, `sampler()`); `TextureResources` + `ExternalTextureProvider` | The RT white texture is uploaded with `TextureResources.from2dImage` and registered as a provider |
| `FluidRenderer.Output.getBuilder(layer)` | `Output.put(layer, x, y, z, BakedQuad, tint, brightness, light)` | `RtFluidMesher` never shared vanilla's output, so it now writes straight into its `VertexConsumer`; the emitted geometry is unchanged |
| Source and flowing fluids (`WATER`/`FLOWING_WATER`), `Fluid.isSame` | One fluid per type with a `SOURCE` property; `isSame` removed | Identity comparison (`==`), equivalent now |
| `SoundType` on block states | Data-driven `BlockSoundSet` keys (`BlockSoundSets.METAL`, …) | Metal/glass classification compares keys. Ice, packed ice, blue ice and frosted ice moved from the glass sound to their own sets, so the ice sets now also map to the glass profile (see below) |
| `Mth.clamp` | removed | `Math.clamp` |
| `UVPair.pack` puts u in the upper half | v in the upper half; same names and types, so nothing fails to compile | Only `UVPair` packs and unpacks. Before, every block showed the picture at the mirrored place of the atlas |
| `TextureManager.getTexture(LOCATION_BLOCKS)` is the `TextureAtlas` | It is a plain `TextureHandle`; the atlas comes from `AtlasManager.getAtlasOrThrow(AtlasIds.BLOCKS)` | `RtBlockMaterials.blockSprites()`. Before, a `ClassCastException` stopped ray tracing at the start |
| The game asks for `VK_KHR_dynamic_rendering` and `VK_KHR_push_descriptor` | It draws with `VkRenderPass` and asks for neither | `RtDeviceBringup` asks for dynamic rendering (the world overlay draws with it); push descriptors were asked for already, for DLSS |
| `Level.isDebug()`, debug-world block synthesis in `SectionCopy` | removed (the debug world's chunks hold real blocks) | The snapshot's debug branch is removed, as in vanilla |
| Fabric `submitItem(…, MeshView, …)` | `submitItem(…, Mesh, …)` | Override signature updated |

New in 26.4 and worth knowing: an experimental **"Prefer DXGI present"** video option. When it is on,
Minecraft presents through a `D3D12GpuSurface`, so `VulkanGpuSurfaceMixin` (HDR swapchain, DLSS-FG
swapchain sizing, Reflex markers) does not apply.

Also behaviour-relevant: vanilla 26.4 clears the main colour/depth inside the world render instead of
in `GameRenderer.render`. When Caustica cancels the vanilla world, the RT composite still overwrites the
whole colour target and the main depth is cleared after the world as before.

## New blocks, items and entities in 26.4

Found by bootstrapping both versions' registries and diffing them. Caustica's materials are mostly
derived, not listed per block: the render layer (solid, cutout, translucent) comes from the baked
quads, emission comes from any block state with block light (albedo-luminance mask), and the
roughness/metalness profile comes from the sound set plus a short list of smooth blocks.

| New in 26.4 | Vanilla properties | Caustica |
|---|---|---|
| Brittle ice (4 crack stages) | translucent, `brittle_ice` sound | Glass profile; refracts at ice IOR (1.309): its sprites were added to `RtDielectrics` |
| Ice crystal | cutout cross model, block light 4, `ice_crystal` sound | Glass profile; emissive automatically. Even after the per-quad light-level scaling (4/15), its pale texture made the albedo mask about 2.3x as bright as an amethyst cluster (light 5) and 3.5x a large amethyst bud (light 4), so `caustica/materials/ice_crystal.json` scales its emission by 0.3, which lands it at about a large amethyst bud |
| Icicle | cutout, `icicle` sound | Glass profile |
| Packed ice bricks (+ slab, stairs, wall), chiseled packed ice | solid, `packed_ice` sound | Glass profile, like packed ice |
| Polished calcite (+ slab, stairs, wall) | solid, `calcite` sound | Smooth profile, like the other polished stones |
| Calcite pillar/slab/stairs/wall, polished calcite bricks (+ slab, stairs, wall) | solid, `calcite` sound | Default, like calcite and polished blackstone bricks |
| Snow bricks (+ slab, stairs, wall) | solid, `snow` sound | Default, like the snow block |
| Chiseled soulshale | solid, no light | Default |
| Items: ice ball, frostbite spawn egg, music disc "Flurry", and the block items above | item models | Generic item path. Held block items use the block profile |
| Entities: frostbite (zombie model + cutout outer layer), ice ball (`ThrownItemRenderer`) | standard entity render types | Generic entity capture. No new render type or pipeline |
| Particle: `freezing` | quad particle | Generic particle capture |

Two of these are untested tuning calls: the 0.3 ice crystal multiplier, and the glass profile on ice
crystals and icicles, which are thin crossed quads. If those look like flat mirrors in game, remove
`ICE_CRYSTAL` and `ICICLE` from `RtMaterials.GLASS_SOUNDS`.

The ice regression this fixes: with the 26.4 sound sets, ice, packed ice, blue ice and frosted ice
would have dropped from the glass profile (smoothness 0.90) to the default one (0.10). With the
registries of both versions bootstrapped, every one of the 1,286 blocks that exists in both resolved to
the same profile as on 26.3. Since then, one deliberate change: the slabs, stairs and walls of the smooth
blocks (quartz, smooth stone, the polished stones, prismarine) take their full block's smooth profile
instead of the default one, so a polished floor and its steps match. That is an untested look too: if
they look wrong, remove the slab, stair and wall entries from `RtMaterials.Smooth.BLOCKS`. No block entities were added, and
no existing block's light level changed.

## Verification

Done without a GPU, in a Linux container:

- `compileJava` against the resolved 26.4 client and Fabric API 0.169.3.
- Unit tests: 314 tests, all passing (285 before the Distant Horizons 3.4 work, 307 before the far
  beacon search).
- `verifyMinecraftAbi` against `docs/minecraft-26.4-abi.tsv` (169 member signatures plus the terrain and
  entity hook call-site contracts), `-p buildSrc test`, `build check verifyModJar`.
- A static Mixin sweep against the 26.4 bytecode: every injector's method selector, every
  `INVOKE`/`FIELD`/`NEW` target inside the selected methods, `@Inject` handler parameter lists,
  `@Accessor`, `@Invoker` and `@Shadow` members. It reported 0 problems on the 26.3 mixins against 26.3
  (no false positives) and 0 on the ported mixins against 26.4. The other injectors (`@ModifyArg(s)`,
  `@WrapOperation`, `@Redirect`, `@ModifyExpressionValue`, `@ModifyReturnValue`) and the `@Local`
  captures were checked by hand against the 26.4 descriptors, static-ness and local variables.
- The full CI run (Windows and Linux shims, bundled JAR) passes. The Windows job needed an `unzip`
  shim: the 2026-12 windows-2022 image dropped unzip, which `setup-vulkan-sdk` uses.
- Fabric API 0.169.3's `LevelRenderer.render` HEAD hook still only calls `LevelRenderContextImpl.prepare`,
  so running it before Caustica's cancel is harmless.
- Every mixin of the required config applied at runtime (`./gradlew verifyMixinsApply`, now a CI step).
  A check mod run by Fabric Loader 0.20.1 loads each mixin's target class through the game class loader
  without initialising it, which makes Mixin apply the mixins exactly as at game start (with
  `defaultRequire: 1`, an injector that matches nothing fails the load; renaming one injector's target
  method made the task fail). All 29 mixins that target Minecraft applied, and the 27 transformed classes, exported
  with `-Dmixin.debug.export`, carry Caustica's members. The two Voxy mixins were not loaded: Voxy has no
  26.4 build. With Sodium 0.9.4+mc26.4 and Xaero's Minimap 26.6.4 installed as well, all 29 still
  applied, alongside both mods' own: 10 of the target classes also carry Sodium's mixins (`LevelRenderer`,
  `GameRenderer`, `Minecraft`, `RenderSystem`, ...) and 8 carry Xaero's.

The sweep skips mixins whose target is in another mod: `DistantHorizonsLodBufferMixin`,
`VoxyClientMixin` and `VoxyConfigMixin`. Voxy has no 26.4 build. Distant Horizons was checked by hand
against DH 3.4.1-26.4, see below. Caustica has no mixins or reflection into Sodium (it only uses Sodium's
config API, compiled against 0.9.4) or Xaero's Minimap.

In the real 26.4 client on a CPU Vulkan driver (no DLSS, XeSS or NRD there), pictures of ray tracing beside
vanilla's found the last three rows of the API table above. Checked that way since: terrain, water, glass, the new blocks,
items, frostbite and particle of 26.4, held items, item frames, signs, glow outlines, name tags, block outline, world
border, cracks, Nether and End, resource reload, switching ray tracing off and on, and leaving and joining a world; no
Vulkan validation errors of Caustica's.

Not covered, because it needs a ray-tracing GPU: DLSS/FSR/XeSS/NRD and frame generation, HDR, speed, and how the 26.4 builds of Sodium and
Xaero's Minimap behave in game; only their mixins were checked against Caustica's (Voxy has no 26.4
build yet).

## Distant Horizons 3.4

DH 3.4.1 is the only DH build for 26.4. DH 3.4.0 and 3.4.1 for 26.3 changed the same things, so both
the 26.3 and 26.4 builds need this. DH 3.3.x keeps working.

What changed in DH 3.4 and how Caustica handles it:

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
  (`useAmbientOcclusion()`); in vanilla 26.4 those are cross-shaped plants, crops, torches, rails,
  redstone dust, ladders, vines, glow lichen, lily pads and flower pots. Their shapes are cut out of
  DH's texture atlas, which the ray-traced proxy does not have, so they would become opaque sheets.
  For the same reason, a quad that DH marks as part of a flat model hugging a face (one plane, less
  than a sixteenth of a block from it) is skipped in the other two lists; in vanilla that is only pale
  moss carpet's hanging sides.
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

Dropping two-sided planes is an untested tuning call, like the ice crystal multiplier above. DH rounds
model corners to 1/256 of a block, so the 0.002 to 0.01 pixel thin shells of azalea bushes, big dripleaf
leaves and the scaffolding top also count as planes. (Powder snow and mangrove roots have such shells too,
but DH draws full blocks as boxes, not models.) In the nearest ring this removes seagrass, chains, pointed
dripstone, spore blossoms, azalea bushes, big dripleaf, scaffolding tops, campfire flames and lantern
handles. Colliding ones such as chains and dripstone may still show as boxes in DH's coarser rings, which
draw no models. If the gaps look worse than opaque sheets, pass `false` instead of `!transparentPass` to
`DhQuadLayout.cleanCoincidentCutouts` in `RtDistantHorizonsTerrain.appendDhSlices` and
`decodePassForTest`.

Verified without a GPU:

- Fabric Loader 0.20.1 applied the mixin set with DH 3.4.1-26.4 installed, and again with DH 3.3.4
  (its Minecraft dependency relaxed for the test). In each, the upload method calls
  the matching handler, the other handler binds to nothing, and no Mixin warning or error mentions
  Caustica. The upload-method check accepts both, and the vertex size read from DH 3.4.1's real format
  enum is 16 and 24. Every DH class, field and method `DistantHorizonsCompat` reflects on resolved in
  both, with the types it relies on.
- Unit tests write vertices the way DH does (a transcription of DH's `putVertex`, `putQuad` and
  `putModelQuad`) and check positions, flags, light, the grass overlay merge and the decoded proxy.
- On 16-byte input the decoder writes the same proxy as before, apart from emitter brightness and the
  sign of zero normal components (the face normal now comes from the quad's diagonals).

Not verified: anything in game, such as whether LODs appear, how the new shapes look, and performance.
