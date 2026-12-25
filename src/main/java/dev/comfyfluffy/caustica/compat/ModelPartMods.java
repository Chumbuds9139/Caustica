package dev.comfyfluffy.caustica.compat;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.mixin.ModelPartAccessor;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.resources.Identifier;

/**
 * Other mods that change how a {@link ModelPart} draws itself. Entity capture reads the cubes of a model directly,
 * which is what vanilla would draw, but not what these mods make of it.
 */
public final class ModelPartMods {
    // What Mixin calls the code a mod adds to a method: kind of injector, a unique id, the mod, the mod's own name for it.
    private static final Pattern INJECTED = Pattern.compile("[A-Za-z]+\\$[a-z0-9]+\\$([a-z][a-z0-9_-]*)\\$.*");
    // Their changes to it draw the same picture (Sodium), only watch (the entity icons of Xaero's maps), or are looked
    // after below.
    private static final Set<String> KNOWN = Set.of(CausticaMod.MOD_ID, "sodium", "xaerominimap", "xaeroworldmap",
            "xaerolib", "xaerohud", "skinlayers3d", "entity_model_features", "entity_texture_features");

    // 3D Skin Layers: the mesh a part draws in place of its cubes, or null.
    private static final MethodHandle SKIN_LAYER_MESH = skinLayerMesh();
    // Entity Model Features gives a model that a resource pack changes parts of its own class. They move, and choose
    // between variants, while they are drawn.
    private static final Class<?> PACK_PART = packPart();
    // The texture such a part has for itself, or null, and whether the variant in use hides it (bit 0).
    private static final MethodHandle PART_TEXTURE = PACK_PART == null ? null
            : field(PACK_PART, "textureOverride", Identifier.class);
    private static final Class<?> PACK_PART_VANILLA = PART_TEXTURE == null ? null
            : type("traben.entity_model_features.models.parts.EMFModelPartVanilla");
    private static final MethodHandle PART_HIDDEN = PACK_PART_VANILLA == null ? null
            : field(PACK_PART_VANILLA, "hideCache", int.class);
    private static final boolean OTHERS_DRAW = othersDraw();

    private ModelPartMods() {
    }

    /** Whether the cubes of this model are not all there is to see of it now, so that it has to draw itself. */
    public static boolean drawsItself(ModelPart root) {
        return OTHERS_DRAW || PACK_PART != null && PACK_PART.isInstance(root)
                || SKIN_LAYER_MESH != null && hasSkinLayer(root);
    }

    private static boolean hasSkinLayer(ModelPart part) {
        try {
            if ((Object) SKIN_LAYER_MESH.invokeExact(part) != null) {
                return true;
            }
        } catch (Throwable t) {
            throw new IllegalStateException("3D Skin Layers", t);
        }
        for (ModelPart child : ((ModelPartAccessor) (Object) part).caustica$children().values()) {
            if (hasSkinLayer(child)) {
                return true;
            }
        }
        return false;
    }

    /** Whether parts of this model may have textures of their own, which drawing it into a capture does not tell. */
    public static boolean mayHaveOwnTextures(ModelPart root) {
        return PART_TEXTURE != null && PACK_PART.isInstance(root);
    }

    /** The texture this part is drawn with instead of its model's, or null. */
    public static Identifier textureOf(ModelPart part) {
        if (PART_TEXTURE == null || !PACK_PART.isInstance(part)) {
            return null;
        }
        try {
            return (Identifier) PART_TEXTURE.invokeExact(part);
        } catch (Throwable t) {
            throw new IllegalStateException("Entity Model Features", t);
        }
    }

    /** Whether nothing is drawn of this part, nor of what hangs on it. */
    public static boolean isHidden(ModelPart part) {
        if (!part.visible) {
            return true;
        }
        if (PART_HIDDEN == null || !PACK_PART_VANILLA.isInstance(part)) {
            return false;
        }
        try {
            return ((int) PART_HIDDEN.invokeExact(part) & 1) != 0;
        } catch (Throwable t) {
            throw new IllegalStateException("Entity Model Features", t);
        }
    }

    private static MethodHandle skinLayerMesh() {
        if (!FabricLoader.getInstance().isModLoaded("skinlayers3d")) {
            return null;
        }
        try {
            Class<?> injected = Class.forName("dev.tr7zw.skinlayers.accessor.ModelPartInjector");
            if (!injected.isAssignableFrom(ModelPart.class)) {
                return null;
            }
            return MethodHandles.publicLookup().unreflect(injected.getMethod("getInjectedMesh"))
                    .asType(MethodType.methodType(Object.class, ModelPart.class));
        } catch (ReflectiveOperationException | LinkageError e) {
            CausticaMod.LOGGER.warn("3D Skin Layers has changed; its layers are drawn flat", e);
            return null;
        }
    }

    private static Class<?> packPart() {
        return FabricLoader.getInstance().isModLoaded("entity_model_features")
                ? type("traben.entity_model_features.models.parts.EMFModelPart") : null;
    }

    private static Class<?> type(String name) {
        try {
            return Class.forName(name);
        } catch (ClassNotFoundException | LinkageError e) {
            CausticaMod.LOGGER.warn("Entity Model Features has changed; its models may look wrong", e);
            return null;
        }
    }

    /** Reads the field {@code name} of a model part of the class {@code owner}. */
    private static MethodHandle field(Class<?> owner, String name, Class<?> type) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return MethodHandles.lookup().unreflectGetter(field).asType(MethodType.methodType(type, ModelPart.class));
        } catch (ReflectiveOperationException | RuntimeException e) {
            CausticaMod.LOGGER.warn("Entity Model Features has changed; textures of single model parts are not used", e);
            return null;
        }
    }

    private static boolean othersDraw() {
        Set<String> others = new TreeSet<>();
        for (Method method : ModelPart.class.getDeclaredMethods()) {
            String mod = drawnBy(method.getName(), method.getParameterTypes());
            if (mod != null && !KNOWN.contains(mod)) {
                others.add(mod);
            }
        }
        if (!others.isEmpty()) {
            CausticaMod.LOGGER.info("Entity models are captured through the game's own drawing, which takes longer: "
                    + "changed by {}", others);
        }
        return !others.isEmpty();
    }

    /** The mod this method of {@link ModelPart} belongs to if it is injected and has to do with drawing, or null. */
    static String drawnBy(String name, Class<?>[] parameters) {
        Matcher injected = INJECTED.matcher(name);
        if (!injected.matches()) {
            return null;
        }
        for (Class<?> parameter : parameters) {
            if (VertexConsumer.class.isAssignableFrom(parameter)) {
                return injected.group(1);
            }
        }
        return null;
    }
}
