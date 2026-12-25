package dev.comfyfluffy.caustica.compat;

import dev.comfyfluffy.caustica.CausticaMod;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.loader.api.FabricLoader;

/**
 * Mods that leave out what the camera cannot see: block entities behind walls or outside the picture (EntityCulling),
 * the text on the far side of a sign, the back of an item frame (MoreCulling). In ray tracing all that still has a
 * shadow and is seen in water and mirrors, so it is let through while the scene is captured.
 */
public final class CullingMods {
    /** One of a mod's settings, and what it has to be. */
    private static final class Setting {
        final Field[] way; // from a static field to the object with the settings
        final VarHandle setting;
        final boolean wanted;
        Object changed;

        Setting(Field[] way, VarHandle setting, boolean wanted) {
            this.way = way;
            this.setting = setting;
            this.wanted = wanted;
        }

        void pause() throws IllegalAccessException {
            Object settings = null;
            for (Field step : way) {
                settings = step.get(settings);
                if (settings == null) {
                    return; // the mod has not started yet
                }
            }
            if ((boolean) setting.get(settings) != wanted) {
                setting.set(settings, wanted);
                changed = settings;
            }
        }

        void resume() {
            if (changed != null) {
                setting.set(changed, !wanted);
                changed = null;
            }
        }
    }

    private static final List<Setting> SETTINGS = new ArrayList<>();

    static {
        find("entityculling", "dev.tr7zw.entityculling.EntityCullingModBase", new String[]{"instance", "config"}, true,
                "skipBlockEntityCulling");
        find("moreculling", "ca.fxco.moreculling.MoreCulling", new String[]{"CONFIG"}, false,
                "signTextCulling", "useCustomItemFrameRenderer", "paintingCulling");
    }

    private CullingMods() {
    }

    private static void find(String mod, String holder, String[] way, boolean wanted, String... settings) {
        if (!FabricLoader.getInstance().isModLoaded(mod)) {
            return;
        }
        for (String setting : settings) {
            try {
                Field[] steps = new Field[way.length];
                Class<?> at = Class.forName(holder);
                for (int i = 0; i < way.length; i++) {
                    steps[i] = at.getField(way[i]);
                    at = steps[i].getType();
                }
                SETTINGS.add(new Setting(steps, MethodHandles.publicLookup().findVarHandle(at, setting, boolean.class),
                        wanted));
            } catch (ReflectiveOperationException | LinkageError e) {
                CausticaMod.LOGGER.warn("{} has changed; what it hides may have no shadow and no reflection", mod, e);
            }
        }
    }

    /** Hide nothing until {@link #resume}. */
    public static void pause() {
        try {
            for (Setting setting : SETTINGS) {
                setting.pause();
            }
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    public static void resume() {
        for (Setting setting : SETTINGS) {
            setting.resume();
        }
    }
}
