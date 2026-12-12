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
| Polished calcite | solid, `calcite` sound | Smooth profile, like the other polished stones |
| Calcite pillar/slab/stairs/wall, polished calcite slab/stairs/wall, polished calcite bricks (+ slab, stairs, wall) | solid, `calcite` sound | Default. Like the existing polished stones, only the full polished block is in the smooth list |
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
registries of both versions bootstrapped, every one of the 1,286 blocks that exists in both now
resolves to the same profile as on 26.3. No block entities were added, and no existing block's light
level changed.

## Verification

Done without a GPU, in a Linux container:

- `compileJava` against the resolved 26.4 client and Fabric API 0.169.3.
- Unit tests: 285 tests, all passing.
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

The sweep skips mixins whose target is in another mod: `DistantHorizonsLodBufferMixin`,
`VoxyClientMixin` and `VoxyConfigMixin`. Voxy has no 26.4 build. Distant Horizons was checked by hand
against DH 3.4.1-26.4, see below. Caustica has no mixins or reflection into Sodium (it only uses Sodium's
config API, compiled against 0.9.4) or Xaero's Minimap.

Not covered, because it needs a ray-tracing GPU and a real client: whether the Mixins apply at runtime,
whether the hooks run at the right moment, everything visual, DLSS/FSR/XeSS/NRD and frame generation,
and compatibility with the 26.4 builds of Sodium and Xaero's Minimap (Voxy has no 26.4 build yet).

## Distant Horizons 3.4: known break, not fixed here

DH 3.4.1 is the only DH build for 26.4. DH 3.4.0 and 3.4.1 for 26.3 have the same changes, so this
also affects the 26.3 release with DH 3.4.

- `LodBufferContainer.tryMakeAndUploadBuffersAsync` is now
  `(long, IClientLevelWrapper, ArrayList opaque, ArrayList transparent, ArrayList withoutSsao,
  EDhApiTerrainVertexFormat)`. `DistantHorizonsLodBufferMixin`'s handler still takes the old four
  arguments. Mixin rejects an `@Inject` handler whose argument count differs (`require = 0` does not
  cover that, and the config is `required`), so expect an error, likely a crash, once DH loads the
  class to build its first LODs. Not confirmed in game.
- The Blaze (Vulkan) render definition returns `POS_META_COLOR_MATERIAL_NORMAL_TEXTURE_OFFSET`:
  24 bytes per vertex, the old 16 bytes plus sub-block offset, flags, UV and a packed normal. In that
  format DH also moves vertices (`vertexY - 1` plus `subY` for dropped tops) and emits block-model
  quads. Caustica's LOD capture assumes 16 bytes per vertex.
- Model quads without ambient occlusion go to the new third list (`withoutSsao`).
- `core.render.RenderParams` is now `core.render.RenderParam` (same fields), which
  `DistantHorizonsCompat` looks up by name.

Supporting DH 3.4 means decoding the 24-byte format (or converting it) and capturing the third list,
and needs testing on a GPU. Adding the two missing handler parameters alone would turn the error into
wrong geometry.
