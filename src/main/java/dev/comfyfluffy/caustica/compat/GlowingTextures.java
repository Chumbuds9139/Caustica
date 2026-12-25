package dev.comfyfluffy.caustica.compat;

import dev.comfyfluffy.caustica.CausticaMod;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.resources.Identifier;

/**
 * Resource packs can say through Entity Texture Features what of a mob glows. The mod draws that as the model is put
 * into a vertex buffer of the game, which the capture has none of.
 */
public final class GlowingTextures {
    private static MethodHandle canGlow;
    private static MethodHandle known; // a texture → what the mod knows of it, or null
    private static MethodHandle glow; // that → the texture with what glows, or null

    static {
        if (FabricLoader.getInstance().isModLoaded("entity_texture_features")) {
            try {
                String root = "traben.entity_texture_features.";
                Class<?> api = Class.forName(root + "ETFApi");
                Class<?> config = Class.forName(root + "config.ETFConfig");
                Class<?> manager = Class.forName(root + "features.ETFManager");
                Class<?> texture = Class.forName(root + "features.texture_handlers.ETFTexture");
                MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                canGlow = MethodHandles.filterReturnValue(
                        lookup.findStatic(api, "getETFConfigObject", MethodType.methodType(config)),
                        lookup.findVirtual(config, "canDoEmissiveTextures", MethodType.methodType(boolean.class)));
                known = MethodHandles.foldArguments(
                        lookup.findVirtual(manager, "parseETFTexture", MethodType.methodType(texture, Identifier.class)),
                        lookup.findStatic(manager, "getInstance", MethodType.methodType(manager)))
                        .asType(MethodType.methodType(Object.class, Identifier.class));
                glow = lookup.findVirtual(texture, "getEmissiveIdentifierOfCurrentState",
                        MethodType.methodType(Identifier.class))
                        .asType(MethodType.methodType(Identifier.class, Object.class));
            } catch (ReflectiveOperationException | LinkageError e) {
                canGlow = null;
                CausticaMod.LOGGER.warn("Entity Texture Features has changed; glowing textures are not used", e);
            }
        }
    }

    private GlowingTextures() {
    }

    /** The texture with the glowing parts of {@code texture}, or null. */
    public static Identifier glowOf(Identifier texture) {
        if (canGlow == null || texture == null) {
            return null;
        }
        try {
            if (!(boolean) canGlow.invokeExact()) {
                return null;
            }
            Object found = (Object) known.invokeExact(texture);
            return found == null ? null : (Identifier) glow.invokeExact(found);
        } catch (Throwable t) {
            throw new IllegalStateException("Entity Texture Features", t);
        }
    }
}
