# Changelog

## Unreleased

### New

- **Minecraft 26.4.** Caustica now runs on Minecraft 26.4, with Fabric Loader 0.20.1 and Fabric API
  0.169.3. Details are in [docs/port-26.3-to-26.4.md](docs/port-26.3-to-26.4.md).
  - The new blocks get ray-traced materials. Brittle ice refracts like ice. Icicles, ice crystals,
    packed ice bricks and chiseled packed ice get ice's glassy surface. Ice crystals glow about as much
    as a large amethyst bud. Polished calcite is smooth like the other polished stones.
  - Leave 26.4's new experimental **Prefer DXGI present** video option off. With it on, Minecraft skips
    the swapchain setup Caustica uses for HDR, frame generation and Reflex.

### Changes

- **Polished slabs, stairs and walls are as glossy as their blocks.** Those of quartz, smooth stone, the
  polished stones (granite, diorite, andesite, deepslate, blackstone, calcite) and prismarine now get the
  full block's smooth surface, so a polished floor and its steps match.

### Fixes

- **The hand and what it holds are lit right.** They had the light of an item in the inventory, which comes from another
  side: an arm in daylight was about half as bright as in vanilla. Fog of water, lava and blindness reaches them too.
- **Powder snow and barriers in Voxy's terrain.** Distant powder snow was a pit in the mountain side, and invisible barrier
  blocks were walls.
- **Switching ray tracing off shows the world.** Vanilla drew the sky and nothing else, also when ray tracing had stopped
  because of an error. And once F3+A had brought ray tracing back after an error, vanilla went on
  drawing the world under it, which cost a lot of speed.
- **A notice when ray tracing stops because of an error.** The picture changed to vanilla's without a word; now a message in
  the corner says so, and that F3+A tries again.
- **Graphics cards with a single queue.** Minecraft and Caustica could hand it work at the same moment, which can crash the
  driver.
- **Light of the End.** The beam of an end crystal was black instead of fading to white, and the rays of light that break out
  of a dying dragon were missing.
- **Sand that lands, blocks that pistons move.** They vanished for a moment when they came to rest, until the terrain around
  them was ready.
- **Blocks appear and vanish sooner.** What was placed or broken was first looked at in the next game tick, 50 ms later.
- **Items fly to whoever picks them up** instead of vanishing on the spot, and the ghost of an elder guardian appears.
- **Name tags look like vanilla's.** They were faint, and are white now; behind blocks they shimmer through, except for
  players who sneak; and the line that servers show below a name (health, for example) is there.
- **The world border** can be seen.
- **No coloured noise over the picture after the size of the window changed.** The layer with block outlines, name
  tags and the like could go on reading an image that no longer existed, because the driver gives new images the
  handles of old ones. The display, exposure and depth of field stages had the same flaw.
- **Block outlines and name tags do not vanish for the rest of the session** after many different characters were
  shown in name tags (Chinese names, for example) or resource packs were reloaded several times.
- **Ray tracing comes back after a resource pack that fails to load.** Minecraft then loads again without the packs,
  and the picture stayed vanilla's until the next reload.
- **The lit torches on repeaters and comparators glow**, like a redstone torch. They were black with a red rim.
- **The bits of a broken block look like the block again.** They were drawn as drops of rain, clear and colourless,
  because the name of their class, TerrainParticle, contains "RainParticle".
- **The HUD behind an open menu is blurred with the world**, as in vanilla. It stayed sharp, and so did name tags.
- **Which entities are drawn follows vanilla in the odd cases**: a spectator looking through a mob's eyes is not in the
  way any more, you see yourself lying in bed, falling blocks do not burn, and players move smoothly while
  `/tick freeze` holds the rest of the world.
- **The ray-traced hand (off by default) stays sharp while you walk.** Its motion vectors had the way of the eye with
  the wrong sign, so the denoiser and DLSS looked for the hand in the wrong place. Enchanted things in it have their
  glint again.
- **The outline of glowing things has their shape.** Dropped items, display entities and falling blocks had none at all,
  nor had mobs that are invisible besides. A sword in the hand, armour and the like stood in a plain box, and flames
  were framed with the mob that burned.
- **Cracks on chests, shulker boxes, skulls, banners, bells and the like while you break them.** They had none. And
  the cracks of all blocks have bright edges, as in vanilla, where they were only dark.
- **Mobs in colourful noise after a long time.** Each texture that the game or a mod made anew took one of 4096 places until
  the next reload of the resource packs. The places of textures that are gone are used again now.
- **No black clouds in dimensions without clouds.** Dimensions of data packs and mods that define no clouds had black ones.
- **The grey sky over pale gardens.** It was as blue as everywhere else. Biomes of other mods and data packs that have a sky
  of another colour get it as well.
- **Second Nethers and Ends, and other dimensions without a sky,** as servers and data packs have them, look like what
  they are. Under any name but the original's they had the Overworld's sun, sky and clouds.
- **A slip in `config/caustica.toml`** no longer keeps the game from starting (a value of the wrong type) or resets every
  setting (a missing bracket): what cannot be read gets its default, and a copy of a broken file is kept as
  `caustica.toml.broken`.
- **No daylight left on the ground after the time of day jumps** (sleeping, `/time set`): the denoisers start afresh, as
  after a teleport. With the built-in one it took seconds to fade.
- **The charge around a creeper or wither** glows over the mob and runs along it, as does a breeze's wind. It was a
  shell of still, partly dark patches with a shadow.
- **A dying ender dragon breaks up** into holes that grow. It stayed whole until it was gone.
- **No water inside boats.** The surface of a lake went on through the boat.
- **Real lightning lights up the world.** When a bolt of a thunderstorm struck, the sky and the ground stayed dark. And
  Minecraft's "Hide Sky Flashes" now also switches off the flashes of the lightning that Caustica adds.
- **No remains of the old place after a teleport.** DLSS Ray Reconstruction never heard that the picture had changed
  altogether, and nothing that remembers earlier frames noticed a change of dimension or world near the same coordinates.
- **Fog directionality below 0** makes fog glow on the side away from the light. It only made it darker.
- **Screenshots with HDR** have the HUD, and a new world gets its picture in the list of worlds.
- **HDR sliders.** Paper white and peak brightness went up to twice what the setting takes; the upper half did nothing.
- **Depth of field works like a lens.** It took the depth buffer's values for distances: everything beyond a few
  blocks was blurred, near things were not, and a larger f-number blurred more. Now the aperture, focal length and
  focal distance do what they say, the blur is round and does not bleed over what is in focus, and automatic focus
  glides from one distance to the next.
- **The outline of a glowing mob no longer stays on the screen** after ray tracing is switched on while one is in
  view.
- **The accessibility option for a high-contrast block outline works** while ray tracing.
- **New worlds get their picture in the list of worlds.** They stayed without one if ray tracing was on.
- **Blindness and darkness** (warden, sculk shrieker) take the sight away as they do in vanilla, and so do lava and
  powder snow around the head. They had no effect on the ray-traced picture. The gloom of a wither is back as well.
- **Hitboxes and chunk borders (F3+B, F3+G)** are drawn. Until now they were not, and as long as they were on, they filled the
  memory.
- **Memory.** With ray tracing switched off in the settings, Caustica went on noting down every block that changed, and
  terrain of Distant Horizons far behind the player was never let go.
- **Ray tracing comes back when resource packs were changed while it was off.** Switched on again, it did not start for
  the rest of the session.
- **3D Skin Layers and Entity Model Features.** The raised outer layers of players' skins were flat with ray tracing, and
  parts of a resource pack's models that have a texture of their own had the mob's.
- **EntityCulling and MoreCulling.** With EntityCulling, chests, signs, banners and the like that were behind you or behind
  a wall had no shadow and no reflection. With MoreCulling, item frames were missing and only their items hung there.
- **The view of a creeper, spider or enderman** (spectator mode) also filters name tags and glow outlines, which floated
  beside the mobs. With HDR on, the filters did nothing at all.
- **The crosshair of the debug screen (F3)** was missing with HDR.
- **Dark specks and streaks on lakes and seas**: seen from close to the water, waves mirrored the floor of the lake
  instead of the sky, all along the horizon. Shallow running water no longer has black patches, and running water mirrors
  as it slopes. Under water, the white and black dashes far off below the surface are gone.
- **Black patches at the foot of waterfalls**, where water runs down a slope, are gone.
- **No false shadows after a quick turn or F5.** Part of the picture kept the light of what was there before the turn, up
  to a straight line, and faded to the right one within a second or so.
- **Fewer bright specks along lava and at the foot of lamps.** Where a surface is very close to a glowing block, single
  pixels flashed up; the light there is worked out evenly now.
- **No black rectangle under your feet.** Looking straight down in first person showed the ground the feet stand on in
  complete darkness, though the feet themselves are not to be seen. Your shadow now simply begins there.
- **No white spot of the sun on wet ground in rain**, when the sky is closed and no sun is to be seen in it.
- **Lamps that go on or out change the light at once, without DLSS too.** The built-in denoiser faded from the old light to
  the new one over a second or two.
- **Glowing textures of resource packs (Continuity)** on dropped, held and displayed blocks no longer cover the whole
  block, and they glow.
- **Things vanilla keeps out of sight** are no longer drawn: the firework rocket that pushes a gliding player, a snowball or
  pearl right in front of the thrower's eyes, a falling block that has landed, displays beyond the range set for them.
- **Freecam**: the player is seen from the free camera, and the camera itself has no body in mirrors and shadows.
- **First-person Model**: your own body and hands are there. Before, the mod took the usual hand away and nothing took its
  place.
- **Glowing textures of Entity Texture Features** (`_e` files of resource packs) were missing on mobs. They glow now, and
  light what is around them.
- **Frame generation comes back after an error.** One error, for example when DLSS was set up anew for another quality mode,
  switched it off for the rest of the session without a word, and half the frames were gone. Now it is tried again, and the
  F8 test says when it has stopped.

### Changes

- **Lamp light is much steadier in houses full of lamps.** Surfaces also tried the lamps behind walls and floors, whose light
  never gets there, and what the denoiser made of the resulting grain was patches of light that slowly wandered over the
  blocks. Each surface now learns which lamps reach it and picks those far more often. As bright as before. Samples that
  pixels take over from the last frame are also shuffled among neighbours, as NVIDIA advises for DLSS Ray Reconstruction.
- **Rails have thickness.** They were a picture that lies above the ground, as in vanilla. The metal now stands above the
  sleepers, cut out of the texture that the resource pack gives them, also in bends and on slopes. **Solid Rails** in the
  video settings switches it off.
- **Fewer shadow rays toward lamps.** Those of bounced light that hardly adds to a pixel are drawn by lot now, and each one
  fired counts for those that were not: the same picture with less work, most of all in rooms with many lamps.
- **Halls and corridors of glass are faster again.** A change in 0.5.0 that should have saved work there made them slower,
  and is undone.
- **RIS Light Candidates defaults to 4 (was 8).** Since surfaces know which lamps reach them, four do as well as eight, and
  are faster among many lamps. A config file that still has the old default takes up the new one, once.
- **Less grain where many lamps are hidden.** ReSTIR forgets a lamp that turned out to be behind something, as NVIDIA's own
  does, instead of trying it again in the next frame.
- **ReSTIR Neighbours defaults to 2 (was 4)**, which looks the same and is less work. As above, a config file that
  still has the old default takes up the new one, once.
- **Less work for every shadow ray that passes glass, leaves or mobs**, and a main shader that keeps fewer things at a time.
- **Walking past many lamps takes no new graphics memory every time** the list of lamps is made anew, which held up frames.
- **Caustica's own frame generation makes much better pictures.** It is what GeForce RTX 20 and 30 cards use, which have no
  DLSS Frame Generation. The sky moves with the turn of the head in generated pictures too (it stood still in them and
  shook), nothing is stretched at the edges of the picture any more, thin things such as fences keep their shape, and the
  pictures are sharper.
- **"Apply Recommended Settings" suits GeForce RTX 20 and 30 cards.** It turns Caustica's own frame generation on, picks the
  newest DLSS model there too, and estimates the speed of both generations from published path tracing results instead of
  a guess. At 1080p it now goes down to DLSS Ultra Performance when a card measures far too slow for Performance.
- **The F8 test lists what Caustica's own frame generation costs**, and how much the light wandered over resting surfaces
  in each of its rows.

## 0.5.0 — 2026-12-24

### New

- **Distant Horizons 3.4.** DH 3.4.x is now supported; before, it did not work with Caustica.
  - Water and lava surfaces in the LODs sit near their real height instead of at the top of the block.
  - The nearest LOD ring keeps the shapes of slabs, stairs, fences and other blocks.
  - If a later DH release changes how it hands over its LODs, Caustica logs a warning and keeps running
    without them instead of crashing.
- **Frame generation shows its pictures at an even pace.** The generated picture went to the screen right before the rendered
  one, so any screen faster than the output showed it for a moment and the rendered one for the rest of the frame: twice the
  pictures, but hardly smoother motion. Now each stays for the same time. On a screen that can show every picture, motion
  should look clearly smoother. New option: Even Frame Pacing (on by default), under Frame Generation.
- **Glass that touches is one window.** Blocks and panes of the same glass share one frame around the outside, and what is
  inside is clear: no lines between the blocks, and none of the dots that the texture has. No resource pack is needed. New
  option: Glass Frames (Connected, Hidden or Vanilla), under Effects.
- **Voxy's terrain looks like the terrain nearby.** It was a landscape of plain colours, and its water was solid and dull, so
  one could see where the loaded chunks end. Distant blocks now have their real textures, materials and biome colours, and
  distant water is water: with waves and reflections, and one can see the bottom.

### Changes

- **Grass, leaves, redstone and dyed things have their real colours.** Everything that Minecraft colours itself was pale and
  too bright: meadows and forests were greyish, dyed leather, sheep and banners looked washed out, powered redstone was orange.
  They now match vanilla, and the Distant Horizons and Voxy LODs behind them.
- **Light sources in Distant Horizons LODs are brighter.** Distant lava, glowstone and other emitters now
  take their brightness from DH's block light, like Voxy's LODs do. Before, Caustica read the wrong
  bytes for it.
- **PBR Neutral, ACES, Linear and Psychov tonemapping are brighter.** They were shown without the sRGB
  encoding the screen expects, so they came out far too dark. If you raised Tonemap Gamma to make up for
  it, set it back to 1.00. AgX (the default) and Filmic look the same as before.
- **Volumetric clouds take less work to draw.** They look their shape up in a table that is computed once while the
  game starts. They stay where they were, with the same height and cover; only the smallest lobes differ.
- **Rays do less work per pixel.** The camera's ray is traced once instead of twice, fog and bounced sunlight ask a map of
  sunrays instead of firing shadow rays of their own, and what every ray reads is kept in video memory. Shafts of sunlight
  in fog are less grainy.
- **Shadow rays are much cheaper.** They are followed where the light is worked out instead of in shaders of their own. On a
  laptop RTX 4050 at 1080p that takes 4.5 ms off a frame of 25 ms.
- **Glass takes less work.** What is behind a window and what it mirrors was looked for twice in every frame, through every
  pane on the way, and is now looked for once. With SHaRC on, a mirror image too faint to be seen beside what is behind the
  glass comes from the light cache. Water gains a little too.
- **Fog traces fewer shadow rays toward lamps.** Where a lamp's glow in the fog is too faint to see, its ray
  is only traced some of the time, which keeps the average brightness the same.
- **Every JAR says which build it is.** File names and the in-game mod version now carry the Minecraft version,
  and test builds also their build number and commit. The F8 report names the build it ran on, the weather and the time of day.
- **Torches, lanterns, redstone lamps and other weak lamps light their surroundings properly.** Their light came only from
  the size and brightness of their glowing pixels: a placed torch gave a tenth of what the same torch gives in the hand.
  They now cast at least the light their light level stands for, not counting what their own block keeps in: campfires,
  candles and sea pickles too. The flame itself looks the same. New option: Boost Weak Lamps (on by default). If lamps are too
  bright for you outdoors at night, lower Emissive Block Intensity.
- **The Nether has the colours of its biomes.** The air glowed in the same orange everywhere. It is now teal in a soul sand
  valley, purple in a warped forest and grey in the basalt deltas, and with Volumetric Fog on distant terrain fades into it.
- **The End's sky flashes.** The flashes of light that Minecraft shows there every half minute were missing. They also light
  the ground, unless the accessibility option Hide Sky Flashes is on.
- **Lava is orange and flames have their colours.** Light that is too bright for the screen turned white with the AgX tone
  mapper: a sea of lava looked like sand, a torch had a white patch for a flame. It now keeps most of its colour. New option:
  Color of Bright Lights (80 % by default), under RT Tonemapping.
- **More blocks give light.** Ender chests, conduits, end portals and end gateways cast light, and nether portals light the
  area around them. Crying obsidian, dark candles, glowing redstone ore and other lamps with dark textures now glow.
- **Items glow like their block.** Torchflowers and unlit redstone lamps no longer glow in the hand or on the ground, a
  redstone torch glows at its own level, and copper torches and lanterns cast green light when held.
- **New option: Simple Clouds in Reflections** (off by default). It makes rain cheaper, because the wet ground reflects the
  whole cloud deck. Reflected clouds look slightly brighter with it.
- **F8 also says why the game stuttered.** The report of the performance test lists the slow moments of the last 15 minutes
  and what took longer than usual in each: the graphics card, the screen, new terrain, mobs, packets or garbage collection.
  For the graphics card it names the part of the frame that took longer, the terrain it prepared meanwhile and what new video
  memory was for. Below them it says what the game was doing while those frames were late. The report also names the screen,
  frame generation and the video memory in use.
- **PBR packs need less video memory.** Their normal and specular maps no longer fill the game's own texture atlases as
  well, which a pack could make four times as large.
- **Relief stops where it is too small to see.** Beyond about 8 blocks it fades into the normal map, which costs less.
- **Smooth gradients no longer show bands.** Sky, fog and dark caves are dithered before they are rounded
  to 8 bits.

### Fixes

- **No more stutter at every chunk border.** Whoever walked from one chunk into the next made the game work out how far each
  of several hundred new 16x16x16 sections is from the rain, sections of nothing but air too, and the picture waited for it.
  Other threads do that now, and air is skipped.
- **New terrain asks the driver for less.** Every 16x16x16 section with plants or torches took several small pieces of memory
  from the graphics driver and gave them back a moment later, hundreds of them at a chunk border, and the picture had to wait
  whenever it needed the driver too. Those pieces are now cut from memory that stays.
- **No green line at the foot of grass blocks.** With a PBR pack, the relief at the lower border of a block went on with the
  upper border of the same texture. On the side of a grass block that is its green edge: a thin green line above whatever
  comes below, and bright green specks beside the hanging grass. The relief now goes on into the next block only where that
  is the same one.
- **Smoke, flames and rain show behind windows.** Behind glass or water they were missing or just a faint trace. Behind two or
  more panes the picture was full of black and red dots, and the Nether's haze began anew after every pane.
- **Stained glass colours what is behind it.** Through a block of it things had only a hint of its colour, through a pane next
  to none. Both now colour the view as strongly as in vanilla. Tinted glass, ice, slime and honey are a little stronger too.
- **Steady edges and clean lava without DLSS.** With the built-in denoiser and no upscaler, edges and textures trembled even
  when nothing moved, and blocks that lie in lava had a pale rim.
- **Less stutter on the way into rooms full of signs, chests and heads.** Each of them was worked out anew about a dozen times
  when it came into view. Now twice is enough, and where there are many the work is spread over more frames.
- **Distant terrain interrupts the game less.** With Distant Horizons or Voxy, taking over new LODs kept the picture waiting
  while they were packed for the graphics card. Another thread does that now.
- **Damaged terrain repairs itself.** It has happened that the graphics card had a triangle of the terrain stored wrongly: a
  slanted piece of a block with a hole beside it, until the resource packs were reloaded. When a ray meets such a triangle
  now, its section is built again at once, and the log and the F8 report say what was wrong with it. What damages them is
  not known yet.
- **Reset to Defaults reaches the terrain.** Boost Weak Lamps and a few others kept showing the old value in the places
  already loaded.
- **No white dots beside torches while you walk.** The spot of wall right behind a torch is so bright that the few rays which
  found it on their way through the room showed as white dots. Its light now reaches the room evenly, and dark corners of
  rooms lit by lamps are less grainy too.
- **Wet gold and other metals are no longer black.** In the rain, blocks of gold, copper and iron lost their colour and nearly
  all of their reflection at night.
- **Mobs with something in their hands take less work.** The model of every held item was searched anew in each frame.
- **NVIDIA Reflex knows which work belongs to which frame.** The driver was never told, so it had little to go by when it
  holds frames back to shorten the input delay. Switching Reflex off now takes effect at once, not only in the next window.
- **Frame generation at 3x and 4x with Caustica's own engine draws every picture.** All but the last generated picture of a
  frame kept an old image. Changing the multiplier no longer risks a crash, and the screen gets as many images as it needs.
- **DLSS Frame Generation is told how the camera moves.** It was always told that the camera stood still, and nothing about
  where it is or how wide it sees. NVIDIA lists all of that as required input: with it, DLSS tells what moved by itself from
  what only moved because you did, so generated pictures should hold together better while you walk and turn.
- **Ray tracing works without DLSS.** On AMD and Intel GPUs, and wherever DLSS could not start, a new install silently showed
  vanilla's graphics. The built-in denoiser now takes over, and a notice says so.
- **Lamps and glowing eyes work with every PBR pack.** Torches, lanterns, redstone lamps, spider eyes and more went dark as
  soon as a pack had a specular map for them that said nothing of a glow. They now glow as without the pack, unless the pack
  itself says what of a lamp glows.
- **Glowing mobs keep their face in the dark.** Allays, vexes and glow squid were white patches at night, and glowing eyes
  lost their colour. What they light up around them stays the same.
- **No more black dots in the relief of PBR packs** with the built-in denoiser.
- **Dark metal is no longer black.** Hoppers, anvils, chains, iron bars and netherite show their texture without a PBR pack.
  Blocks of diamond, emerald and redstone and green copper no longer take the colour of what is around them.
- **Metal and dark blocks keep their texture with the built-in denoiser.** When DLSS was off, armor and blocks of gold, iron and
  copper were blurred into one colour, and black blocks and window frames were a flat grey.
- **Lamps no longer light glossy surfaces twice.** The reflection of a lamp, torch or lava on metal was
  twice as bright as it should be, and on other blocks it was too strong as well (more so the smoother the
  block). Those highlights are now dimmer and less noisy.
- **SHaRC light no longer depends on whether a lamp is on screen.** With SHaRC on, bounced light got
  brighter while you looked at the lamp that causes it, or while you had night vision.
- **SHaRC's bounced light is as bright as it should be.** Tunnels and small rooms were too dark with SHaRC on, because it
  left out the sky and all light from surfaces close by. Rays that came to the same spot in the same frame overwrote each
  other's light, which made it flicker, and the shine of walls toward the camera counted as light for the whole room. It now
  comes close to what many more bounces give without SHaRC, with less grain.
- **No more sparks around gold, copper and diamond blocks.** Ground and walls next to polished metal flickered with bright
  spots in the sun and in lamp light.
- **Light through glass and water is clean.** Ground under a glass roof, lamps behind a window and places beside a pool showed
  white specks. With SHaRC on, rooms lit through a window are a little brighter.
- **You can look through any number of windows.** Behind the third pane in a row, behind glass blocks behind glass and in
  stacks of slime or honey blocks the picture was black.
- **What is behind glass and water looks as it does without them.** The shaded side of everything behind a window was black,
  gold, iron and armour lost their colour there, and the sky was dotted with black. The edge of flowing water no longer shows
  dark triangles.
- **The surface seen from under water is a clear mirror.** The seabed and everything on it were a blur in it, and DLSS was told
  the wrong movement for them.
- **Lava shows through glass.** Under a glass floor, behind a window, and next to leaves, doors, trapdoors or copper grates, lava
  was invisible and gave no light. Water now has its surface behind such blocks too, and under frogspawn, and slabs, stairs and
  cauldrons at the edge of a pool no longer turn into mirrors below the waterline.
- **Redstone dust is drawn as dust.** Each block of a redstone line was a dark, shiny pane of glass with next to no dust on it;
  tripwire was one too.
- **Lamps glow where their textures glow.**
  - A lit redstone torch shows its head with a glow around it instead of a plain red cube, also on repeaters and
    comparators, and no longer throws red specks on the walls.
  - The sides of furnaces, the cake under a candle, the logs of campfires and the rind of jack o'lanterns no longer glow.
    Red and purple glows (redstone ore, magma, respawn anchors) are as bright as they look.
  - Flames, magma and sculk glow by the frame of their animation. Fires and campfires no longer cast shadows or keep in
    half of their own light. Lava in a cauldron is as bright as lava.
- **Plants, leaves and grass blocks look as they are drawn.** Flowers showed their mirror image through their own holes, tree
  crowns came out a third too dense, and grass blocks in the hand flickered between two pictures.
- **Enchanted things shimmer as in vanilla.** Items in frames, on the ground and in the hands of others showed no enchantment at
  all, an enchanted shield was purple all over, and the shimmer on armour was small and grainy. All of it now has vanilla's
  pattern, colour and speed, and follows Glint Speed and Glint Strength in the accessibility options.
- **Hurt mobs flash red in the shade and at night too**, and creepers flash white. The flash only tinted the light a mob got, so
  there was next to nothing of it in the dark.
- **Glowing signs can be read.** The outline of text with glow ink covered the letters, and indoors and at night all of it was
  a white blur. Letters now stand in front of their outline and have the colour of their dye, as in vanilla.
- **Text displays have their background.** The plate behind floating text was missing, coloured panels too.
- **Flames on burning mobs and beacon beams cast no shadows**, and the flames are as big as vanilla's.
- **Switching ray tracing off no longer freezes the game.**
- **Iron looks like metal**, and so do copper grates and bulbs. Rails, bells, turtle and sniffer eggs and end portal frames are
  no longer polished like metal or glass.
- **Quick edits show at once.** Fast digging or a running redstone clock could freeze a section, and blocks at section borders
  could stay visible after they were broken. Chunks a server sends again and /fillbiome now update too.
- **Lamps go out when they are gone.** Lamps of a dug-out section or an unloaded chunk went on lighting the place.
- **Lamp light stays smooth while you walk.** Every chunk that loaded with a lamp in it, lava included, made it grainy again.
- **Mirrors, water and glass show rooms as bright as they are.** With SHaRC on, a room seen in a mirror was a fifth too dark.
- **Fog Height Falloff no longer makes the fog too bright**, and mobs no longer get bright pixels along the edges of their
  shaded side.
- **Lamps no longer go dark behind raindrops.**
- **Fog no longer darkens the shade.** With fog on, places lit only by the sky lost about a fifth of their
  light at the default density, and two thirds at 0.5. They now keep nearly all of it.
- **Beacon beams and end gateways show in the ray-traced world.** Neither was drawn before, because both
  render off screen in vanilla. Beams glow at full brightness, as in vanilla, and end gateways show the
  end portal's starfield.
  - They show as far out as in vanilla: beacon beams out to your render distance, end gateways out to
    256 blocks. Before, they stopped 8 chunks away.

## 0.4.3 — 2026-11-27

### New

- **Recommended settings for your computer.** A new **Apply Recommended Settings** button at the top of
  the ray-tracing settings picks the DLSS mode and a graphics level for your GPU and screen. It then
  measures about a minute of your play, once, and settles both from it. After that minute nothing is
  watched or changed.
  - A new install does this by itself a few seconds into the first world, once the driver has confirmed
    that DLSS Ray Reconstruction runs. An existing config is never changed unless you press the button.
  - A notice says when the measurement starts: just play as usual. A second notice says which graphics
    level and DLSS mode were chosen.
  - It only switches features on, never off. Where supported it turns on DLSS Ray Reconstruction, SHaRC
    and Reflex. On GeForce RTX 40 and 50 cards it also turns on Frame Generation, volumetric clouds and
    fog and picks preset F, the setup tested on a laptop RTX 4050 at 1080p (about 25 real frames a
    second, shown as about 50). Other cards keep those three as they were. On every GPU it raises
    Emissive Block Intensity to at least 5.
  - The graphics level, Low, Standard, High or Ultra, sets the settings that cost GPU time: samples,
    bounces, the path, sky and cloud speed-ups, light candidates, parallax and water detail. Look settings
    such as brightness, colours and parallax depth stay as you set them.
    - Standard is the setup tested on the laptop RTX 4050. A faster card spends its extra speed on a
      sharper DLSS mode first, then on a higher level, aiming for the same frame rate as that laptop. Only
      a card that is slower even at the lightest DLSS mode gets Low.
    - Cards whose speed Caustica cannot tell (no SM count and no DLSS Frame Generation) keep these
      settings as they are.
  - The DLSS mode is first estimated from the GPU's size and the larger of the window and its monitor.
    The measurement then picks the sharpest mode that keeps a ray-traced frame within about 36 ms of
    GPU time with Frame Generation, or 30 ms without.
    - A sharper mode than the estimate needs 10% to spare, so a minute that happened to see little sky
      does not push it too far. Ultra Performance is only picked at 1440p and above.
    - The minute runs at the chosen level. If it is clearly too heavy, the level goes one step lower,
      keeping the DLSS mode when that is enough. A level above Standard only stays if the minute
      confirmed it.
    - The measurement skips menus, the first seconds in a world, the SER guard's holds, Distant Horizons
      refreshes, terrain builds and the TDR guard's slow start.
    - The estimate stays if no clean minute of play comes together within five minutes of play, or if
      the window was much smaller than the screen. A GPU that never reaches your samples and bounces
      gets the lightest mode and Low. If you pick a DLSS mode or change one of the level's settings
      during the minute, your choice stays and the measurement stops.
  - If the Java garbage collector was busy, or the heap stayed nearly full, a third notice suggests how
    much memory to give Minecraft in the launcher. Caustica cannot set this itself.
  - The log gets one line with the GPU, video memory, CPU threads, memory, Java heap, the measurement
    and what was chosen.
  - It never turns on Shader Execution Reordering, and it leaves the Frame Generation multiplier alone.

### Changes

- **Emissive Block Intensity defaults to 5 (was 2).** At 2, torches, lanterns and glowstone looked too dark
  in caves and at night. A config that already exists keeps its value. **Apply Recommended Settings**
  raises a value below 5 to 5.
- **Shorter option descriptions.** Every setting's tooltip now says in a line or two what it does, in all
  languages.

### Fixes

- **Xaero's Minimap in-world waypoints stay in place.** They drifted with the screen, because Caustica
  skipped the hook where Xaero's Minimap reads the camera's direction. Hooks other mods add at the start of
  the world render now run before Caustica takes it over.
- **Enchanted armour is visible again.** Minecraft 26.3 draws enchanted armour (without a trim), enchanted
  tridents and enchanted shields without a banner in one pass that combines the item's texture with the
  glint. Caustica took that whole pass for the glint alone, so the armour showed only as a faint,
  moving shimmer. It now draws the armour, trident or shield itself, and the glint on top of it.
- **Invisible item frames and armour stands show what is on them.** Caustica left out every invisible
  entity, so an invisible item frame hid its item or map and an invisible armour stand hid its armour
  and held items. Like vanilla, invisibility now hides only the frame or the body. This also brings back
  armour and held items on invisible players and mobs, and the name tags of invisible armour stands that
  servers use for floating text.
- **Light blocks give light.** The invisible light block (`minecraft:light`) has no model, and Caustica's
  lights come from glowing surfaces, so a placed light block lit nothing (in hand it already worked).
  Each light block now adds a small invisible light at its centre, as bright and as warm as the same
  block held in hand, scaled by its level. It needs emitter sampling on (the default), and a light block
  in a 16×16×16 section that contains nothing else does not light yet.
- **Hurt mobs flash red again**, and a creeper about to explode flashes white. The colour is mixed into
  the mob's surface the way vanilla mixes it, before lighting, so the flash is lit by the scene like the
  rest of the mob. Armour does not flash, as in vanilla.
- **Night vision works.** Vanilla applies night vision by raising the floor of its lightmap, which ray
  tracing does not use, so the effect did nothing. It now does two things. It lets auto exposure brighten
  a dark scene further, so moonlight and torchlight come up with their shadows intact. It also adds a dim
  fill light, sized to the current exposure, so it stays faint next to moonlight but still shows a dark
  corridor beside torches and a cave with no light at all. The fill is shaded per face like vanilla (tops
  brightest, undersides darkest) and darker in corners, at the foot of walls and under overhangs, like
  vanilla's smooth lighting. It uses the dimension's night-vision colour, and the effect flickers out over
  its last ten seconds like vanilla. Conduit Power does the same underwater.
- **A camera inside blocks sees into caves again**, in spectator mode and with a free-camera mod in
  any game mode. Vanilla hides the back faces of blocks, which is what lets a camera inside stone see
  the caves around it. Caustica drew every face from both sides, so the view showed the back of each
  cave's nearest wall instead. While the camera is inside a solid block, camera rays now pass through the
  back faces of blocks and fluids as in vanilla. Distant Horizons/Voxy terrain is not changed yet.
- **DLSS Frame Generation recovers from black generated frames by itself.** Every generated frame
  could come out black, flickering against the real ones until frame generation was switched off and
  on. In the one log that shows it, the only unusual event just before was a hit the hit guards had to
  drop (`[HitGuard]` in the log), though a later one in the same session caused nothing. As a
  precaution, frame generation now restarts after any such frame, the way switching it off and on does. It also pauses while resources reload (F3+T) and starts over with a fresh DLSS-G
  feature afterwards. Whatever the cause, it also compares a small sample of each generated frame with
  its real frame. If the generated frames stay black for about half a second, Caustica restarts frame
  generation. If they turn black again soon after, it creates a fresh feature. If that fails too, it
  shows each real frame twice until frame generation restarts. The log records every step, and the
  `[FG present-rate]` line now includes the sampled brightness. The DLSS-FG present-mode line now shows
  the mode the swapchain really uses (FIFO) rather than the one Minecraft asked for.

## 0.4.2 — 2026-11-22

### Downloads

- **Smaller JARs.** Besides the full JAR (about 104 MB), each release now has two smaller ones:
  - `-windows-lite` (about 26 MB): Windows only, without Intel XeSS, whose runtime is more than half of
    the full JAR. DLSS, FSR and NRD are all still included. Pick this one unless you use XeSS.
  - `-linux` (about 22 MB): Linux only.

  An upscaler that is left out simply does not appear in the options.

### Performance

- **The world ray-tracing pipeline is compiled in the background at the title screen.** After an update
  the driver has to turn the new shaders into GPU code once, which took about 30 s on a laptop RTX 4050.
  That used to freeze the first frame in a world; it now runs while you are in the menu and the world is
  loading, and the world picks up the finished pipeline. If you join before it is done, the game waits
  only for the part that is left.

### Stability

- **The SER guard also holds after a pause in rendering.** When rendering resumes after the window was
  out of focus (Pause When Unfocused), or after any other 3 s or more without a world frame, the indirect
  pass runs without reordering for 30 s, longer while the distant terrain rebuilds. A device loss came
  within four frames of such a resume. This only costs the reordering speed-up for that time.

## 0.4.1 — 2026-11-20

### Performance

- **Three speed-ups from the F8 performance test are now video options, on by default.** On a laptop
  RTX 4050 at four bounces with volumetric clouds and fog, together they took the ray-traced frame from
  about 61 ms to 38 ms. Each can be turned off.
  - **Early Path Termination**: Russian roulette from the first bounce at four or more bounces. It is
    unbiased, but multi-bounce light gets a little noisier.
  - **Simplified Sky in Rough Reflections**: after a diffuse or rough bounce, reflections use the cheaper
    sky, clouds and fog. Water and glass reflections keep full quality.
  - **Fast Volumetric Clouds**: the full-quality cloud march takes at most 24 samples instead of 44, and
    3 light samples instead of 5.
- **Sky Cache** (video option, on by default): the sky seen by bounced light and rough reflections is
  computed once per frame into a small direction map, instead of for every pixel and bounce.
- **Half-Resolution Camera Clouds** (video option, off by default): volumetric clouds you look at directly
  are computed once per 2×2 pixel block and blended over frames.
  - Moving the camera does not smear them.
  - They are only computed where the previous frame showed sky, so the option costs nothing in caves or
    indoors.
  - It saves about 0.3–2 ms with open sky.
- The primary pass no longer computes the sky and clouds for sky pixels. The second pass computes them for
  those pixels anyway.
- The world ray-tracing pipeline is compiled on several threads at once, which shortens the first world
  load after an update.

### Stability

- **Shader Execution Reordering (SER) guard.** When SER is on, the indirect pass switches to a variant
  without reordering while SER is most likely to fail:
  - for 30 s after a world change, and until the distant terrain has finished rebuilding;
  - while a large distant-terrain refresh streams in;
  - for two minutes after a refused hit.

  The indirect pass also checks each hit before and after reordering, and drops a hit that changed.
- **Acceleration structures**:
  - The TLAS check now requires every instance to point at a live BLAS by its exact address, which
    catches a BLAS that was destroyed too early.
  - Build scratch memory is borrowed from a pool instead of being allocated and freed for every build.

### Fixes

- **DLSS Frame Generation**: generated frames no longer turn black after a world change.
  - Frame generation now resets on camera jumps and after loading screens.
  - It starts over in every new world, including one entered from the main menu.
- While SER is held back, the indirect pass's GPU time is now included in the frame statistics.

### Performance test (F8)

- Each row is compared with baselines measured just before and just after it, and the first baseline
  settles for longer.
- Rows measured while SER was held back are marked.
- Vanilla's 30 FPS idle limit no longer caps the test.
- New probe rows split the cost of the clouds by the kind of ray that sees them.
