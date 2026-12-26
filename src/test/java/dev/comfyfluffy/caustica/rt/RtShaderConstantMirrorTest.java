package dev.comfyfluffy.caustica.rt;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards the hand-maintained half of the shader ABI.
 *
 * <p>Most of {@code WorldPush} is safe by construction: {@code generateShaderRecords} reflects the Slang
 * struct and generates {@code WorldPushData} plus its serializer, so a field added on one side simply
 * fails to compile on the other. The {@code FEATURE_*} bit values and the {@code DIMENSION_*} ids get no
 * such protection — they are plain integers written into a {@code uint} lane, so a mismatch would
 * compile cleanly on both sides and silently mean something different at runtime (SSS toggling the
 * denoiser flag, the Nether rendering as the End).
 *
 * <p>Rather than duplicate the numbers a third time in an assertion, this reads both sources and checks
 * they agree, so the test cannot drift out of date with either file.
 */
final class RtShaderConstantMirrorTest {
    private static final Path REPO_ROOT = repoRoot();
    private static final Path SLANG = REPO_ROOT.resolve("shaders/world/world_common.slang");
    private static final Path WORLD_CORE = REPO_ROOT.resolve("shaders/world/world_core.slang");
    private static final Path WORLD_RGEN = REPO_ROOT.resolve("shaders/world/world.rgen.slang");
    private static final Path JAVA =
            REPO_ROOT.resolve("src/main/java/dev/comfyfluffy/caustica/rt/RtComposite.java");

    @Test
    void featureFlagBitsMatchBetweenJavaAndSlang() throws IOException {
        Map<String, Long> slang = slangConstants("FEATURE_");
        Map<String, Long> java = javaConstants("FEATURE_");

        assertFalse(slang.isEmpty(), "no FEATURE_* constants found in " + SLANG);
        assertEquals(slang, java, "FEATURE_* bits differ between world_common.slang and RtComposite");
        // Each flag must own exactly one distinct bit, or two options would toggle each other.
        long seen = 0L;
        for (Map.Entry<String, Long> entry : slang.entrySet()) {
            long bit = entry.getValue();
            assertEquals(1, Long.bitCount(bit), entry.getKey() + " must be a single bit");
            assertEquals(0L, seen & bit, entry.getKey() + " reuses a bit already taken");
            seen |= bit;
        }
    }

    @Test
    void dimensionIdsMatchBetweenJavaAndSlang() throws IOException {
        Map<String, Long> slang = slangConstants("DIMENSION_");
        Map<String, Long> java = javaConstants("DIMENSION_");

        assertFalse(slang.isEmpty(), "no DIMENSION_* constants found in " + SLANG);
        assertEquals(slang, java, "DIMENSION_* ids differ between world_common.slang and RtComposite");
        // The Overworld must stay 0: it is the value every fallback path (no level, unknown dimension)
        // produces, and world.rmiss branches to its own skybox on "not the Overworld".
        assertEquals(0L, slang.get("DIMENSION_OVERWORLD"));
        assertEquals(slang.size(), slang.values().stream().distinct().count(), "duplicate dimension id");
    }

    /** What a material's record says about it. The bits above are the emission strength and the last mip level. */
    @Test
    void materialFeatureBitsMatchBetweenJavaAndSlang() throws IOException {
        Map<String, Long> java = scan(Files.readString(REPO_ROOT.resolve(
                        "src/main/java/dev/comfyfluffy/caustica/rt/material/RtMaterialRegistry.java")),
                Pattern.compile("static\\s+final\\s+int\\s+(FEATURE_\\w+)\\s*=\\s*(\\d+)\\s*;"));
        long seen = 0L;
        for (Map.Entry<String, Long> entry : slangConstants("MATERIAL_FEATURE_").entrySet()) {
            long bit = entry.getValue();
            assertEquals(1, Long.bitCount(bit), entry.getKey() + " must be a single bit");
            assertEquals(0L, bit & (seen | -256L), entry.getKey() + " reuses a bit already taken");
            seen |= bit;
            assertEquals(bit, java.remove(entry.getKey().substring("MATERIAL_".length())),
                    entry.getKey() + " differs from RtMaterialRegistry");
        }
        assertTrue(java.isEmpty(), "no shader knows " + java.keySet());
    }

    @Test
    void terrainPrimFlagBitsMatchBetweenJavaAndSlang() throws IOException {
        Map<String, Long> slang = slangConstants("TERRAIN_PRIM_");
        Path mesher = REPO_ROOT.resolve(
                "src/main/java/dev/comfyfluffy/caustica/rt/terrain/RtTerrainMesher.java");
        Map<String, Long> java = scan(Files.readString(mesher),
                Pattern.compile("static\\s+final\\s+int\\s+(TERRAIN_PRIM_\\w+)\\s*=\\s*(\\d+)\\s*;"));

        assertFalse(slang.isEmpty(), "no TERRAIN_PRIM_* constants found in " + SLANG);
        assertEquals(slang, java,
                "TERRAIN_PRIM_* bits differ between world_common.slang and RtTerrainMesher");
        long seen = 0L;
        for (Map.Entry<String, Long> entry : slang.entrySet()) {
            long bit = entry.getValue();
            assertEquals(0L, seen & bit, entry.getKey() + " reuses a bit already taken");
            seen |= bit;
        }
    }

    /** Flags of an entity's triangles. They share their lane with the portal tags of terrain and the creeper's flash. */
    @Test
    void entityPrimBitsMatchBetweenJavaAndSlang() throws IOException {
        Map<String, Long> slang = slangConstants("PRIM_");
        String capture = Files.readString(REPO_ROOT.resolve(
                "src/main/java/dev/comfyfluffy/caustica/rt/entity/RtEntityCapture.java"));
        Map<String, Long> java = scan(capture,
                Pattern.compile("static\\s+final\\s+int\\s+PRIM_FLAG_(\\w+)\\s*=\\s*(\\d+)\\s*;"));

        assertEquals(slang.get("PRIM_OVERLAY_WHITE_SHIFT"), scan(capture,
                Pattern.compile("static\\s+final\\s+int\\s+(PRIM_OVERLAY_WHITE_SHIFT)\\s*=\\s*(\\d+)\\s*;"))
                .get("PRIM_OVERLAY_WHITE_SHIFT"));
        Map<String, Long> terrain = slangConstants("TERRAIN_PRIM_PORTAL_");
        long seen = 15L << slang.remove("PRIM_OVERLAY_WHITE_SHIFT")
                | terrain.get("TERRAIN_PRIM_PORTAL_NETHER") | terrain.get("TERRAIN_PRIM_PORTAL_END");
        for (Map.Entry<String, Long> entry : slang.entrySet()) {
            long bit = entry.getValue();
            assertEquals(1, Long.bitCount(bit), entry.getKey() + " must be a single bit");
            assertEquals(0L, seen & bit, entry.getKey() + " reuses a bit already taken");
            seen |= bit;
            assertEquals(bit, java.remove(entry.getKey().substring("PRIM_".length())),
                    entry.getKey() + " differs from RtEntityCapture");
        }
        assertTrue(java.isEmpty(), "no shader knows " + java.keySet());
    }

    /** Which size an enchantment glint has travels in the bits above its texture's slot. */
    @Test
    void glintBitsMatchBetweenJavaAndSlang() throws IOException {
        Map<String, Long> slang = slangConstants("GLINT_");
        String capture = Files.readString(REPO_ROOT.resolve(
                "src/main/java/dev/comfyfluffy/caustica/rt/entity/RtEntityCapture.java"));

        assertTrue(capture.contains("GLINT_ENTITY = " + slang.get("GLINT_ENTITY") + " << 16;"));
        assertTrue(capture.contains("GLINT_ARMOUR = " + slang.get("GLINT_ARMOUR") + " << 16;"));
    }

    @Test
    void worldFlagBitsDoNotCollideWithEachOther() throws IOException {
        Map<String, Long> flags = slangConstants("WORLD_FLAG_");

        assertFalse(flags.isEmpty(), "no WORLD_FLAG_* constants found in " + SLANG);
        long seen = 0L;
        for (Map.Entry<String, Long> entry : flags.entrySet()) {
            long bit = entry.getValue();
            assertEquals(1, Long.bitCount(bit), entry.getKey() + " must be a single bit");
            assertEquals(0L, seen & bit, entry.getKey() + " reuses a bit already taken");
            seen |= bit;
        }
    }

    @Test
    void restirToggleControlsBoundHistoryAndTheFinalShadingEstimator() throws IOException {
        String common = Files.readString(SLANG);
        String core = Files.readString(WORLD_CORE);
        String raygen = Files.readString(WORLD_RGEN);
        String java = Files.readString(JAVA);

        assertTrue(common.contains("public uint restirModePacked;")
                        && common.contains("return packed & 1u;"),
                "the live ReSTIR/RIS selector must be an explicit push uniform (bit 0 of restirModePacked)");
        assertTrue(core.contains("restirModeFlag(pc.restirModePacked) != 0u")
                        && core.contains("pc.restirPreviousAddr != 0")
                        && core.contains("pc.restirCurrentAddr != 0"),
                "restirEnabled must require both the live mode and bound ping-pong buffers");
        assertTrue(java.contains("RtPushLimits.pack(restirMode(), RtMaterialRegistry.INSTANCE.recordLimit())).write(pushConstants)"),
                "RtComposite must write restirMode into the world pipeline push constants every frame");
        assertTrue(raygen.contains("bool shadeWithRestir = path.restirPending && restirOwner;")
                        && raygen.contains("r = restirSpatiotemporal(pick, freshCandidates, ")
                        && raygen.contains("LampShot shot = aimLamp(r,")
                        && raygen.contains("traceLamp(shot, hitPos, n)"),
                "the selected ReSTIR reservoir must flow into the radiance added to final color");
        assertTrue(raygen.contains("skipSiblingRis")
                        && raygen.contains("float estimatorScale = shadeWithRestir ? float(samplesPerPixel()) : 1.0;"),
                "SPP averaging must not dilute ReSTIR with legacy RIS at the same receiver");
    }

    /**
     * The settings record is half a kilobyte. Held in a variable it stays alive across every trace, and the GPU
     * stores and reloads it for every ray of every pixel. Nothing would look wrong; frames would just be slower.
     */
    @Test
    void settingsAreReadAtTheirPointOfUseInsteadOfCarriedAcrossTraces() throws IOException {
        assertTrue(Files.readString(WORLD_CORE).contains("public property WorldPush worldPush {"),
                "worldPush must stay a property that reads the settings buffer");
        for (Path raygen : new Path[] {WORLD_RGEN, WORLD_RGEN.resolveSibling("world_primary.rgen.slang")}) {
            assertFalse(Pattern.compile("\\bWorldPush\\s+\\w+\\s*=").matcher(Files.readString(raygen)).find(),
                    raygen.getFileName() + " must not copy the whole settings record into a variable");
        }
    }

    /**
     * The ray-traced viewmodel's geometry kind flag has no generated-record protection: it is a plain int
     * written into one lane of a 64-byte table entry that the shader reads as {@code EntityGeom.flags}. A
     * mismatch compiles and runs, and quietly turns the hand into an ordinary entity (no player-free shadow
     * rays, no above-blocks layer), so the two spellings are checked against each other here.
     */
    @Test
    void viewmodelGeometryFlagMatchesBetweenJavaAndSlang() throws IOException {
        Map<String, Long> slang = slangConstants("ENTITY_GEOM_");
        Path viewmodel = REPO_ROOT.resolve(
                "src/main/java/dev/comfyfluffy/caustica/rt/entity/RtViewmodel.java");
        Map<String, Long> java = scan(Files.readString(viewmodel),
                Pattern.compile("static\\s+final\\s+int\\s+(GEOM_FLAG_\\w+)\\s*=\\s*(\\d+)\\s*;"));

        assertFalse(slang.isEmpty(), "no ENTITY_GEOM_* constants found in " + SLANG);
        assertEquals(slang.size(), java.size(), "a viewmodel geometry flag exists on only one side");
        assertEquals(slang.get("ENTITY_GEOM_VIEWMODEL"), java.get("GEOM_FLAG_VIEWMODEL"),
                "ENTITY_GEOM_VIEWMODEL and RtViewmodel.GEOM_FLAG_VIEWMODEL must be the same value");

        Map<String, Long> entities = scan(Files.readString(REPO_ROOT.resolve(
                "src/main/java/dev/comfyfluffy/caustica/rt/entity/RtEntities.java")),
                Pattern.compile("static\\s+final\\s+int\\s+(CRACK_SHIFT)\\s*=\\s*(\\d+)\\s*;"));
        assertEquals(slangConstants("ENTITY_CRACK_").get("ENTITY_CRACK_SHIFT"), entities.get("CRACK_SHIFT"),
                "ENTITY_CRACK_SHIFT and RtEntities.CRACK_SHIFT must be the same value");
    }

    @Test
    void worldPushCarriesTheFieldsTheNewFeaturesPush() throws IOException {
        String slang = Files.readString(SLANG);
        // These lanes are what SSS, weather lighting, the dimension skyboxes, the denoiser toggle and
        // the rain/underwater feature set travel in. Removing one would still compile (the generated
        // record just loses a component) but would silently drop a feature, so pin them here.
        for (String field : new String[] {"weather", "dimension", "featureFlags",
                "surfaceWetness", "rainEffects", "underwaterEffects", "lightning", "viewmodel",
                "viewmodelCull", "nightVision"}) {
            assertTrue(Pattern.compile("^\\s*public\\s+\\S+\\s+" + field + "\\s*;", Pattern.MULTILINE)
                            .matcher(slang).find(),
                    "WorldPush is missing the '" + field + "' field");
        }
    }

    /** Pass A fills these buffers to the last element; one that Java made smaller would be written past its end. */
    @Test
    void buffersHoldEverythingTheShadersWriteIntoThem() throws IOException {
        String java = Files.readString(JAVA);
        Map<String, Long> sky = slangConstants("SKY_CACHE_");
        assertEquals(sky.get("SKY_CACHE_W") * sky.get("SKY_CACHE_H") * 16L, product(java, "SKY_CACHE_BYTES"),
                "one float4 per sky-cache texel");
        Map<String, Long> sun = scan(Files.readString(SLANG.resolveSibling("sunmap.slang")),
                Pattern.compile("static\\s+const\\s+uint\\s+(SUN_MAP_\\w+)\\s*=\\s*(\\d+)u\\s*;"));
        assertEquals(sun.get("SUN_MAP_SIZE") * sun.get("SUN_MAP_SIZE") * sun.get("SUN_MAP_LEVELS") * 8L,
                product(java, "SUN_MAP_BYTES"), "two uints per sunray in every grid of the sun map");
    }

    /** The value of {@code static final long NAME = 3L * 256L;}. */
    private static long product(String source, String name) {
        Matcher declaration = Pattern.compile("static\\s+final\\s+long\\s+" + name + "\\s*=\\s*([^;]+);").matcher(source);
        assertTrue(declaration.find(), name + " not found");
        long product = 1L;
        for (String factor : declaration.group(1).split("\\*")) {
            product *= Long.parseLong(factor.trim().replace("L", ""));
        }
        return product;
    }

    /** {@code public static const uint NAME = 1u;} in Slang. */
    private static Map<String, Long> slangConstants(String prefix) throws IOException {
        return scan(Files.readString(SLANG),
                Pattern.compile("public\\s+static\\s+const\\s+uint\\s+(" + Pattern.quote(prefix)
                        + "\\w+)\\s*=\\s*(0x[0-9a-fA-F]+|\\d+)u?\\s*;"));
    }

    /** {@code private static final int NAME = 1;} in Java; hexadecimal on either side too. */
    private static Map<String, Long> javaConstants(String prefix) throws IOException {
        return scan(Files.readString(JAVA),
                Pattern.compile("static\\s+final\\s+int\\s+(" + Pattern.quote(prefix)
                        + "\\w+)\\s*=\\s*(0x[0-9a-fA-F]+|\\d+)\\s*;"));
    }

    private static Map<String, Long> scan(String source, Pattern pattern) {
        Map<String, Long> found = new LinkedHashMap<>();
        Matcher matcher = pattern.matcher(source);
        while (matcher.find()) {
            found.put(matcher.group(1), Long.decode(matcher.group(2)));
        }
        return found;
    }

    /**
     * Walk up from the working directory to the directory that holds both {@code shaders} and
     * {@code src}, so the test works whether Gradle runs it from the project directory or the root.
     */
    private static Path repoRoot() {
        Path dir = Path.of("").toAbsolutePath();
        for (Path candidate = dir; candidate != null; candidate = candidate.getParent()) {
            if (Files.isDirectory(candidate.resolve("shaders/world"))
                    && Files.isDirectory(candidate.resolve("src/main/java"))) {
                return candidate;
            }
        }
        throw new IllegalStateException("could not locate the repository root from " + dir);
    }

    /** Every data-derived material id and bindless slot in the hit shaders goes through its clamp. */
    @Test
    void dataDerivedIndicesAreBounded() throws IOException {
        for (String shader : new String[] {"world.rchit.slang", "surface.slang", "alpha.slang"}) {
            String source = Files.readString(SLANG.resolveSibling(shader));
            java.util.regex.Matcher tex = java.util.regex.Pattern
                    .compile("entityAlbedoTex\\[NonUniformResourceIndex\\(([^\\]]*)\\]").matcher(source);
            int texSites = 0;
            while (tex.find()) {
                texSites++;
                assertTrue(tex.group(1).startsWith("safeTextureSlot("), shader + ": unbounded slot " + tex.group());
            }
            java.util.regex.Matcher mat = java.util.regex.Pattern
                    .compile("\\(pc\\.materialTableAddr\\)\\[([^\\]]*)\\]").matcher(source);
            int matSites = 0;
            while (mat.find()) {
                matSites++;
                assertTrue(mat.group(1).startsWith("safeMaterialId("), shader + ": unbounded id " + mat.group());
            }
            assertTrue(texSites > 0 && matSites > 0, shader + ": the scan found no index sites");
        }
    }

    @Test
    void packedLimitsKeepTheLowByteAndDropLimitsThatDoNotFit() {
        org.junit.jupiter.api.Assertions.assertEquals(13 | (256 << 8), RtPushLimits.pack(13, 256));
        org.junit.jupiter.api.Assertions.assertEquals(1, RtPushLimits.pack(1, 0));
        org.junit.jupiter.api.Assertions.assertEquals(1, RtPushLimits.pack(1, 1 << 24));
        org.junit.jupiter.api.Assertions.assertEquals(0xFF, RtPushLimits.pack(0x1FF, -5));
    }
}
