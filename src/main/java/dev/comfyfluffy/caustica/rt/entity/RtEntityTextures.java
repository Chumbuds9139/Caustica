package dev.comfyfluffy.caustica.rt.entity;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.mixin.RenderSetupAccessor;
import dev.comfyfluffy.caustica.mixin.RenderTypeAccessor;
import dev.comfyfluffy.caustica.rt.material.RtMaterialRegistry;
import dev.comfyfluffy.caustica.rt.pipeline.RtPipeline;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.feature.ItemFeatureRenderer;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.Identifier;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Resolves the texture backing an entity {@link RenderType} to a Vulkan image-view handle, for the
 * bindless entity-texture array. Entities use per-type texture files (zombie.png, …), not the block
 * atlas, so each distinct texture maps to its own bindless slot. Slots are keyed by the resolved image
 * view rather than the {@link RenderType}: some render types are rebuilt every frame with a fresh
 * identity (the charged-creeper energy swirl scrolls its texture transform, so {@code energySwirl()}
 * allocates a new RenderType per frame), and keying by RenderType there would leak a slot per frame
 * until the array exhausts and everything falls back to slot 0.
 *
 * <p>The view is obtained through the <b>public</b> {@code RenderType.prepare()} → {@link
 * PreparedRenderType#textures()} API (a list of {@code Texture(name, GpuTextureView, sampler)}): the
 * primary sampler is {@code "Sampler0"} ({@code "Sampler1"}/{@code "Sampler2"} are the overlay/lightmap
 * the prepared list prepends). Resolution is cached per {@code RenderType} (they are stable singletons),
 * so the prepare() cost is paid once per distinct texture.
 */
public final class RtEntityTextures {
    /** Bindless array capacity (slot 0 reserved as a fallback texture). {@code -Dcaustica.rt.maxEntityTextures}. */
    /**
     * Never fewer than this many entity texture slots, whatever the config says. Every distinct texture
     * an entity, block entity or glyph uses takes a slot, a texture Minecraft re-creates (a skin that
     * finishes downloading, a re-registered dynamic texture) takes a new one, and slots of textures that still
     * exist are only reclaimed by the next resource reload. On a busy server (player skins, player heads, maps, banners, name tags)
     * the old default of 256 filled within minutes, after which every new texture silently fell back to
     * slot 0 and was drawn as the whole block atlas squeezed onto the model: multicoloured noise on heads,
     * mobs, armour and decorations. Configs written by earlier versions still carry that 256.
     */
    static final int MIN_TEXTURES = 4096;
    /** Bindless arrays sized by this capacity in the world pipeline (entity albedo + 3 material pages). */
    private static final int ARRAYS_PER_CAPACITY = 4;

    public static int maxTextures() {
        int configured = Math.max(CausticaConfig.Rt.EntityTextures.MAX_TEXTURES.value(), MIN_TEXTURES);
        dev.comfyfluffy.caustica.rt.RtContext ctx = dev.comfyfluffy.caustica.rt.RtContext.currentOrNull();
        if (ctx == null) {
            return configured;
        }
        // One combined sampler is set aside for the block atlas binding.
        long deviceCap = (ctx.updateAfterBindCombinedImageSamplerLimit() - 1L) / ARRAYS_PER_CAPACITY;
        return (int) Math.max(1L, Math.min(configured, deviceCap));
    }

    /** Enable pack-compiled entity materials; disabled entities use the canonical neutral header. */
    public static boolean entityPbr() {
        return CausticaConfig.Rt.EntityTextures.PBR.value();
    }

    public static final RtEntityTextures INSTANCE = new RtEntityTextures();

    // RenderType identity → resolved primary image-view handle. WEAK: some render types are rebuilt
    // every frame with a fresh identity (e.g. the charged-creeper energy-swirl layer, whose scrolling
    // texture transform makes RenderTypes.energySwirl() allocate a new RenderType each frame). A weak map
    // lets those dead identities be collected instead of accumulating; stable singletons (zombie.png, …)
    // stay cached and skip the costly RenderType.prepare().
    //
    // The value is the view OBJECT, not its handle: a texture can be destroyed and re-created while the
    // game runs (a player skin finishing its download, a server resource pack, a mod re-registering a
    // dynamic texture, the tail of a resource reload). The render type keeps its identity across that, so
    // a cached handle would keep pointing the bindless array at the destroyed image, and the first ray to
    // sample it reads freed GPU memory: VK_ERROR_DEVICE_LOST. Every hit is therefore checked for liveness.
    private final Map<RenderType, GpuTextureView> viewCache = new WeakHashMap<>();
    // Render types whose texture could not be resolved at all; remembered so they are not re-prepared
    // every frame. Cleared with the rest on reset.
    private final Map<RenderType, Boolean> unresolved = new WeakHashMap<>();
    private final Map<RenderType, Identifier> locationCache = new WeakHashMap<>();
    // GlintSampler texture of 26.x's combined base+glint render types (null for every other render type).
    private final Map<RenderType, Identifier> glintLocationCache = new WeakHashMap<>();
    private final Map<RenderType, Identifier> dissolveMaskCache = new WeakHashMap<>();
    // Image-view handle → bindless slot, plus the descriptor writes those allocations still owe. The slot
    // identifies a *texture*, not a RenderType, so many render types that differ only by a texture
    // transform we don't replicate (the swirl's scroll) collapse to ONE slot — instead of leaking a slot
    // per frame until the array exhausts and everything falls back to slot 0 (the block atlas).
    private final RtBindlessSlotTable slots = new RtBindlessSlotTable(this::slotLimit);
    // Atlas-location → bindless slot, for items/blocks (which texture from an atlas, not a per-type
    // file). Seeded with the block atlas = slot 0 (also the fallback). Items use a separate item atlas.
    private final Map<Identifier, Integer> atlasSlotCache = new HashMap<>();
    // The view each cached atlas/texture slot was resolved from, for the same liveness check as viewCache.
    // The block atlas (slot 0) has no entry: it is bound by the pipeline and replaced only by a reload.
    private final Map<Identifier, GpuTextureView> atlasViewCache = new HashMap<>();
    // Descriptor array capacity of the currently alive world pipeline. A higher config value applies after
    // reset/recreate; a lower value stops allocating new slots immediately without invalidating old ones.
    private int capacity = maxTextures();
    /** Bumped whenever a slot may stop describing the texture it was handed out for; see {@link #generation}. */
    private int generation;
    /** Highest slot handed out before the last {@link #reset}; scrubbed by the next upload. */
    private int slotsBeforeReset;
    private boolean loggedFailure;
    private boolean loggedMaterialFailure;
    private boolean loggedRetirement;
    // 1x1 solid-white texture for untextured geometry (leash/line ribbons); see whiteSlot().
    private static final String GLINT_SAMPLER = "GlintSampler";
    private static final Identifier WHITE_LOCATION = Identifier.fromNamespaceAndPath("caustica", "rt_white");
    private boolean whiteRegistered;

    // Cached RenderSetup.TextureBinding#location() (the class is package-private, the method public).
    private Method locationMethod;

    private RtEntityTextures() {
    }

    /**
     * The bindless slot for {@code renderType}'s texture. Keyed by the resolved image view, not the
     * RenderType, so per-frame-allocated render types sharing one texture reuse a single slot. Returns 0
     * (the fallback slot = block atlas) if the texture can't be resolved or the array is full.
     */
    public int slotFor(RenderType renderType) {
        if (renderType == null) {
            return 0;
        }
        GpuTextureView view = resolveLiveView(renderType);
        return view == null ? 0 : slots.perOwner(view, vkImageView(view));
    }

    /** Canonical material ID for a full entity texture, or the neutral runtime-texture fallback. */
    public int materialIdFor(RenderType renderType, boolean stochasticAlpha) {
        return materialIdFor(textureLocation(renderType), stochasticAlpha);
    }

    int materialIdFor(Identifier texture, boolean stochasticAlpha) {
        if (!entityPbr()) return RtMaterialRegistry.INSTANCE.entityFallbackId(stochasticAlpha);
        return RtMaterialRegistry.INSTANCE.resolveEntityTexture(texture, stochasticAlpha);
    }

    /**
     * The bindless slot for a texture atlas (block/item atlas used by item + block-model quads), cached
     * per atlas location. The block atlas is pre-seeded to slot 0; other atlases (the item atlas) get
     * their own slot. Returns 0 (fallback) if unresolvable or the array is full.
     */
    public int slotForAtlas(Identifier atlasLocation) {
        if (atlasLocation == null) {
            return 0;
        }
        Integer cached = atlasSlotCache.get(atlasLocation);
        if (cached != null) {
            GpuTextureView cachedView = atlasViewCache.get(atlasLocation);
            // No recorded view: the pre-seeded block atlas, or a failed resolution cached as fallback.
            if (cachedView == null || !isDead(cachedView)) {
                return cached;
            }
            // The texture behind this location was replaced; resolve the live one below.
        }
        GpuTextureView view = null;
        try {
            view = Minecraft.getInstance().getTextureManager().getTexture(atlasLocation).textureView();
        } catch (Throwable t) {
            if (!loggedFailure) {
                loggedFailure = true;
                CausticaMod.LOGGER.warn("RT atlas texture resolution failed for {}", atlasLocation, t);
            }
        }
        int slot = 0;
        if (view != null && !isDead(view)) {
            slot = slots.perOwner(view, vkImageView(view));
            atlasViewCache.put(atlasLocation, view);
        } else {
            atlasViewCache.remove(atlasLocation);
        }
        atlasSlotCache.put(atlasLocation, slot);
        return slot;
    }

    /**
     * The bindless slot for a standalone texture file resolved through the {@link
     * net.minecraft.client.renderer.texture.TextureManager} by {@link Identifier}.
     *
     * <p>Identical mechanics to {@link #slotForAtlas}: both go through {@code getTexture(location)} and
     * cache the resulting slot per location. The distinction is purely descriptive — the weather sheets
     * ({@code textures/environment/rain.png}, {@code snow.png}) are single images, not stitched atlases,
     * so calling them "atlases" at the call site would misdescribe them. Sharing the same cache keeps a
     * texture that is reachable both ways from consuming two slots.
     */
    public int slotForTexture(Identifier location) {
        return slotForAtlas(location);
    }

    /**
     * The bindless slot for an <b>already-resolved</b> {@link GpuTextureView}, bypassing the
     * {@link RenderType}-keyed {@link #viewCache} entirely.
     *
     * <p>For font atlas pages that bypass is the whole point. Unlike {@code zombie.png} — one file, loaded
     * once per resource reload — a font page is a texture the font system allocates lazily as glyphs are
     * stitched into it and <em>throws away and re-creates</em> when the font is re-selected, most notably
     * when the user toggles <b>Force Unicode Font</b>. The {@code RenderType} that in-world text hands us
     * is memoized per texture <i>name</i>, and the name is reused for the replacement page, so the same
     * RenderType identity survives while the image underneath it does not: {@link #resolveView}'s cache
     * would keep returning a handle to the destroyed image, and every glyph would sample whatever the
     * driver has since put there — unreadable garbage that persists until a resource reload clears the
     * cache. Callers holding a live view (glyph rendering does, via {@code TextRenderable.textureView()})
     * must therefore resolve through here rather than through {@link #slotFor(RenderType)}.
     *
     * <p>Resolved by view <b>object identity</b> ({@link RtBindlessSlotTable#perOwner}), not by the raw
     * handle: Vulkan explicitly permits a driver to hand a destroyed object's handle value back to the next
     * creation, so a handle-keyed hit cannot distinguish "the page I already have a slot for" from "a
     * different page that inherited the dead one's handle". Trusting that hit is what makes the corruption
     * <em>sticky</em>: the lookup succeeds, no descriptor write is queued, and the slot keeps describing
     * the destroyed image even after the option is switched back off.
     *
     * <p>A replacement page therefore takes a <b>new</b> slot and queues its own descriptor write, rather
     * than rewriting the slot the dead page used — slots stay append-only, so this never disturbs a frame
     * still in flight that is reading the old slot. Superseded slots are reclaimed wholesale by the next
     * {@link #reset} (pipeline rebuild / resource reload); font pages are few and only replaced on a font
     * change, so the interim cost is a handful of slots out of {@link #maxTextures()}.
     */
    public int slotForTextureView(GpuTextureView view) {
        if (view == null) {
            return 0;
        }
        return slots.perOwner(view, vkImageView(view));
    }

    /**
     * Bindless slot of a solid-white 1x1 texture, for untextured geometry (leashes, custom line
     * ribbons) whose colour comes entirely from the per-prim tint. Slot 0 (the block atlas) is NOT a
     * substitute: the hit shader multiplies albedo by the sampled texel, and UV (0,0) lands on
     * whatever sprite is stitched at the atlas origin. The texture is registered with the
     * TextureManager on first use and then resolved/cached by the ordinary atlas-slot path, so it
     * survives {@link #reset} like any other atlas. Falls back to slot 0 if registration fails.
     */
    public int whiteSlot() {
        if (!whiteRegistered) {
            whiteRegistered = true; // one attempt; on failure slotForAtlas caches the slot-0 fallback
            // 26.4 has no DynamicTexture: an uploaded texture is registered through a provider that
            // hands the TextureManager the finished GPU texture. from2dImage only copies the pixels.
            try (NativeImage image = new NativeImage(1, 1, false)) {
                image.setPixel(0, 0, 0xFFFFFFFF);
                Minecraft.getInstance().getTextureManager().registerProvider(WHITE_LOCATION,
                        new ExternalTextureProvider(TextureResources.from2dImage(() -> "caustica RT white", image)));
            }
        }
        return slotForAtlas(WHITE_LOCATION);
    }

    /**
     * Bring the pipeline's bindless set up to date before the trace: first re-point every slot whose
     * texture has been destroyed at {@code fallbackView} (the block atlas), then write the slots allocated
     * since the last frame.
     *
     * <p>The first step is what keeps geometry captured earlier safe. A cached block-entity mesh, or a
     * frame still in flight, can carry the slot of a texture Minecraft has since closed; Minecraft frees
     * the image a couple of submissions later, so the descriptor has to stop referencing it now. Sampling
     * the fallback for a frame is a wrong colour at worst, sampling the freed image is a lost device.
     */
    public void uploadPending(RtPipeline pipeline, long sampler, long fallbackView) {
        scrubSlotsFromBeforeReset(pipeline, sampler, fallbackView);
        int retired = slots.retireDeadOwners(
                owner -> owner instanceof GpuTextureView view && isDead(view), fallbackView);
        if (retired > 0) {
            generation++;
            atlasViewCache.entrySet().removeIf(entry -> {
                boolean dead = isDead(entry.getValue());
                if (dead) {
                    atlasSlotCache.remove(entry.getKey());
                }
                return dead;
            });
            if (!loggedRetirement) {
                loggedRetirement = true;
                CausticaMod.LOGGER.info("RT entity textures: {} texture(s) were destroyed while in use by the "
                        + "bindless array and were re-pointed at the fallback (logged once)", retired);
            }
        }
        for (RtBindlessSlotTable.Write w : slots.drainPending()) {
            pipeline.setEntityAlbedoTexture(w.slot(), w.handle(), sampler);
        }
    }

    /**
     * {@link #reset} forgets which texture every slot describes, but a reset that is not a pipeline
     * rebuild keeps the same descriptor set, so the slots above the new allocation mark still describe the
     * old images. Nothing tracks those images any more, so when Minecraft destroys one the descriptor
     * would keep pointing at freed memory for as long as anything can still name the slot. Point them all
     * at the fallback once, before the first trace after the reset.
     */
    private void scrubSlotsFromBeforeReset(RtPipeline pipeline, long sampler, long fallbackView) {
        int stale = slotsBeforeReset;
        if (stale <= 0 || fallbackView == 0L) {
            return;
        }
        slotsBeforeReset = 0;
        int limit = Math.min(stale, slotLimit() - 1);
        for (int slot = slots.allocatedSlots() + 1; slot <= limit; slot++) {
            pipeline.setEntityAlbedoTexture(slot, fallbackView, sampler);
        }
    }

    /** The texture behind a slot, for passes that do not have the bindless array; null when it is gone. */
    GpuTextureView viewOfSlot(int slot) {
        GpuTextureView view = slot == 0
                ? Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS).textureView()
                : slots.ownerOf(slot) instanceof GpuTextureView owner ? owner : null;
        return view == null || isDead(view) ? null : view;
    }

    /** Whether the GPU image behind {@code view} has been (or is being) destroyed. */
    private static boolean isDead(GpuTextureView view) {
        try {
            if (view.isClosed()) {
                return true;
            }
            var texture = view.texture();
            return texture == null || texture.isClosed();
        } catch (RuntimeException e) {
            return true; // an object that cannot even answer is not safe to sample
        }
    }

    /**
     * Changes whenever a slot handed out earlier may no longer describe the same texture: on a registry
     * reset and when destroyed textures are re-pointed at the fallback. Geometry that keeps slot numbers
     * across frames without re-resolving them (re-used block-entity captures) is only valid while this
     * stays the same.
     */
    public int generation() {
        return generation;
    }

    /** Drop the registry (call when the world pipeline / bindless set is recreated, or textures reload). */
    public void reset() {
        reset(maxTextures());
    }

    /** Drop the registry for a pipeline whose bindless descriptor arrays have this capacity. */
    public void reset(int descriptorCapacity) {
        generation++;
        capacity = Math.max(1, descriptorCapacity);
        slotsBeforeReset = Math.max(slotsBeforeReset, slots.allocatedSlots());
        viewCache.clear();
        unresolved.clear();
        locationCache.clear();
        glintLocationCache.clear();
        dissolveMaskCache.clear();
        slots.reset();
        atlasSlotCache.clear();
        atlasViewCache.clear();
        atlasSlotCache.put(TextureAtlas.LOCATION_BLOCKS, 0); // block atlas = the slot-0 fallback
    }

    private int slotLimit() {
        return Math.min(capacity, maxTextures());
    }

    /**
     * The enchantment glint {@code renderType} draws together with its own texture, as
     * {@link RtEntityCapture#currentGlint} takes it, or 0: enchanted armour, tridents and plain shields.
     */
    int glintOf(RenderType renderType) {
        return glint(samplerLocation(renderType, GLINT_SAMPLER, glintLocationCache));
    }

    /** The slot of the mask by which a render type dissolves (a dying ender dragon), or 0. */
    int dissolveMaskOf(RenderType renderType) {
        Identifier mask = samplerLocation(renderType, "DissolveMaskSampler", dissolveMaskCache);
        return mask == null ? 0 : slotForAtlas(mask);
    }

    boolean hasGlintSampler(RenderType renderType) {
        return samplerLocation(renderType, GLINT_SAMPLER, glintLocationCache) != null;
    }

    /**
     * The glint of a render type that draws nothing else, over what is there already: enchanted armour with a trim
     * and shields with a pattern.
     */
    int separateGlintOf(RenderType renderType) {
        return glint(textureLocation(renderType));
    }

    /** The glint of an item made of baked quads. */
    int itemGlint() {
        return slotForTexture(ItemFeatureRenderer.ENCHANTED_GLINT_ITEM);
    }

    /** The two textures come with a pattern size of their own (RenderTypes, TextureTransform). */
    private int glint(Identifier texture) {
        int slot = texture == null ? 0 : slotForTexture(texture);
        return slot == 0 ? 0 : slot | (ItemFeatureRenderer.ENCHANTED_GLINT_ARMOR.equals(texture)
                ? RtEntityCapture.GLINT_ARMOUR : RtEntityCapture.GLINT_ENTITY);
    }

    /** Recover the resource Identifier of {@code renderType}'s primary texture (Sampler0), or null. */
    private Identifier textureLocation(RenderType renderType) {
        return samplerLocation(renderType, "Sampler0", locationCache);
    }

    /** The resource Identifier bound to {@code sampler} in {@code renderType}'s setup, or null. The
     *  {@code RenderSetup.TextureBinding} class is package-private, so {@code location()} is reflective. */
    private Identifier samplerLocation(RenderType renderType, String sampler, Map<RenderType, Identifier> cache) {
        if (renderType == null) return null;
        if (cache.containsKey(renderType)) return cache.get(renderType);
        Identifier result = null;
        try {
            // RenderSetup is final, so the accessor cast must go through Object (the interface is only
            // mixed in at runtime); RenderType is non-final so its cast is fine directly.
            Object setup = ((RenderTypeAccessor) renderType).caustica$state();
            Map<String, ?> textures = ((RenderSetupAccessor) setup).caustica$textures();
            Object binding = textures.get(sampler);
            if (binding == null) {
                cache.put(renderType, null);
                return null;
            }
            if (locationMethod == null) {
                locationMethod = binding.getClass().getMethod("location");
                locationMethod.setAccessible(true);
            }
            result = (Identifier) locationMethod.invoke(binding);
        } catch (Throwable t) {
            warnMaterialOnce("RT entity texture Identifier resolution failed for " + renderType, t);
        }
        cache.put(renderType, result);
        return result;
    }

    private void warnMaterialOnce(String msg, Throwable t) {
        if (!loggedMaterialFailure) {
            loggedMaterialFailure = true;
            CausticaMod.LOGGER.warn(msg, t);
        }
    }

    /** The Vulkan image-view handle of {@code renderType}'s primary texture, or 0 if it can't be resolved. */
    public long resolveView(RenderType renderType) {
        GpuTextureView view = resolveLiveView(renderType);
        return view == null ? 0L : vkImageView(view);
    }

    /**
     * The live view of {@code renderType}'s primary texture, or null if it can't be resolved. A cached
     * view whose image has been destroyed is discarded and the texture is resolved again, so a texture
     * replaced under an unchanged render type is picked up on its next use.
     */
    private GpuTextureView resolveLiveView(RenderType renderType) {
        if (renderType == null) {
            return null;
        }
        GpuTextureView cached = viewCache.get(renderType);
        if (cached != null) {
            if (!isDead(cached)) {
                return cached;
            }
            viewCache.remove(renderType);
        } else if (unresolved.containsKey(renderType)) {
            return null;
        }
        GpuTextureView resolved = null;
        try {
            PreparedRenderType prepared = renderType.prepare();
            GpuTextureView chosen = null;
            GpuTextureView firstNonAux = null;
            for (PreparedRenderType.Texture t : prepared.textures()) {
                String name = t.name();
                if ("Sampler0".equals(name)) {
                    chosen = t.textureView();
                    break;
                }
                if (firstNonAux == null && !"Sampler1".equals(name) && !"Sampler2".equals(name)) {
                    firstNonAux = t.textureView();
                }
            }
            if (chosen == null) {
                chosen = firstNonAux;
            }
            if (chosen != null && vkImageView(chosen) != 0L && !isDead(chosen)) {
                resolved = chosen;
            }
        } catch (Throwable t) {
            if (!loggedFailure) {
                loggedFailure = true;
                CausticaMod.LOGGER.warn("RT entity texture resolution failed for {}", renderType, t);
            }
        }
        if (resolved != null) {
            viewCache.put(renderType, resolved);
        } else {
            unresolved.put(renderType, Boolean.TRUE);
        }
        return resolved;
    }

    private static long vkImageView(GpuTextureView view) {
        if (view instanceof VulkanGpuTextureView vulkanView) {
            return vulkanView.vkImageView();
        }
        return 0L;
    }
}
