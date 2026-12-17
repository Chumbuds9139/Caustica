package dev.comfyfluffy.caustica.mixincheck;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;

/**
 * Run by {@code ./gradlew verifyMixinsApply}: loads every target class of Caustica's required mixin config
 * through the game class loader, without initialising it, so Mixin applies each mixin exactly as at game
 * start. With {@code defaultRequire: 1} an injector that matches nothing fails the load, which this reports
 * before the JVM exits; the game itself never starts and no GPU is touched.
 *
 * <p>A target that is not on the class path is skipped when it belongs to another mod (Voxy is not a build
 * dependency) and fails when it is a Minecraft class, since that means the class was renamed or removed.
 */
public final class MixinApplyCheck implements PreLaunchEntrypoint {
    private static final String CONFIG = "caustica.mixins.json";

    @Override
    public void onPreLaunch() {
        StringBuilder out = new StringBuilder("\n=== Caustica mixin apply check ===\n");
        int failures = 0;
        int applied = 0;
        int skipped = 0;
        ClassLoader loader = MixinApplyCheck.class.getClassLoader();
        try {
            String json = new String(read(loader, CONFIG), StandardCharsets.UTF_8);
            String pkg = group(json, "\"package\"\\s*:\\s*\"([^\"]+)\"");
            for (String mixin : mixinNames(json)) {
                ClassNode node = new ClassNode();
                new ClassReader(read(loader, (pkg + "." + mixin).replace('.', '/') + ".class"))
                        .accept(node, ClassReader.SKIP_CODE);
                List<String> targets = targetsOf(node);
                if (targets.isEmpty()) {
                    failures++;
                    out.append("FAIL ").append(mixin).append(": no @Mixin target\n");
                }
                for (String target : targets) {
                    boolean present = loader.getResource(target.replace('.', '/') + ".class") != null;
                    if (!present && !isMinecraft(target)) {
                        skipped++;
                        out.append("skip ").append(mixin).append(" -> ").append(target).append(" (mod not installed)\n");
                        continue;
                    }
                    try {
                        Class.forName(target, false, loader);
                        applied++;
                        out.append("ok   ").append(mixin).append(" -> ").append(target).append('\n');
                    } catch (Throwable t) {
                        failures++;
                        out.append("FAIL ").append(mixin).append(" -> ").append(target).append(": ").append(causes(t)).append('\n');
                    }
                }
            }
            if (applied == 0) {
                failures++;
                out.append("FAIL nothing was applied: the check no longer reaches the mixins\n");
            }
        } catch (Throwable t) {
            failures++;
            StringWriter trace = new StringWriter();
            t.printStackTrace(new PrintWriter(trace));
            out.append("FAIL reading ").append(CONFIG).append(": ").append(trace);
        }
        out.append("applied=").append(applied).append(" skipped=").append(skipped).append(" failures=").append(failures).append('\n');
        System.out.println(out);
        System.out.flush();
        // halt, not exit: nothing of the game should run after the check.
        Runtime.getRuntime().halt(failures == 0 ? 0 : 1);
    }

    /** The common ({@code mixins}) and {@code client} lists; this check runs a client. */
    private static List<String> mixinNames(String json) {
        List<String> names = new ArrayList<>();
        for (String key : new String[] {"mixins", "client"}) {
            Matcher list = Pattern.compile("\"" + key + "\"\\s*:\\s*\\[([^\\]]*)\\]").matcher(json);
            if (!list.find()) continue;
            Matcher name = Pattern.compile("\"([^\"]+)\"").matcher(list.group(1));
            while (name.find()) names.add(name.group(1));
        }
        return names;
    }

    private static boolean isMinecraft(String className) {
        return className.startsWith("net.minecraft.") || className.startsWith("com.mojang.");
    }

    private static String group(String text, String regex) {
        Matcher m = Pattern.compile(regex).matcher(text);
        if (!m.find()) throw new IllegalStateException("no match for " + regex);
        return m.group(1);
    }

    private static List<String> targetsOf(ClassNode node) {
        List<String> targets = new ArrayList<>();
        List<AnnotationNode> annotations = new ArrayList<>();
        if (node.invisibleAnnotations != null) annotations.addAll(node.invisibleAnnotations);
        if (node.visibleAnnotations != null) annotations.addAll(node.visibleAnnotations);
        for (AnnotationNode annotation : annotations) {
            if (!annotation.desc.equals("Lorg/spongepowered/asm/mixin/Mixin;") || annotation.values == null) {
                continue;
            }
            for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
                String key = (String) annotation.values.get(i);
                Object value = annotation.values.get(i + 1);
                if (key.equals("value") && value instanceof List<?> types) {
                    for (Object type : types) targets.add(((Type) type).getClassName());
                } else if (key.equals("targets") && value instanceof List<?> names) {
                    for (Object target : names) targets.add(((String) target).replace('/', '.'));
                }
            }
        }
        return targets;
    }

    private static String causes(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable c = t; c != null && c != c.getCause(); c = c.getCause()) {
            if (!sb.isEmpty()) sb.append(" <- ");
            sb.append(c.getClass().getSimpleName()).append(": ").append(c.getMessage());
        }
        return sb.toString();
    }

    private static byte[] read(ClassLoader loader, String resource) throws Exception {
        try (InputStream in = loader.getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("missing " + resource);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            in.transferTo(bytes);
            return bytes.toByteArray();
        }
    }
}
