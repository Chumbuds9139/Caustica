package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import dev.comfyfluffy.caustica.rt.entity.RtEntities;
import dev.comfyfluffy.caustica.rt.pipeline.RtSteadiness;
import dev.comfyfluffy.caustica.rt.terrain.RtTerrain;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;
import org.lwjgl.sdl.SDLVideo;
import org.lwjgl.sdl.SDL_DisplayMode;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * One-key GPU cost breakdown of the ray tracing passes, with a list of the last stutters ({@link RtSlowFrames}).
 *
 * <p>GPU timestamps can time a whole dispatch but not the pieces of one shader. This measures the pieces
 * by subtraction instead: it runs the scene with the player's own settings, then with one change at a
 * time, and reports how much GPU time each change removed. The changes are kept few so the test stays
 * short: first the speed-up options switched off, which shows what each is still worth here (a positive
 * "saved" means it costs that much to have it off); then the expensive features switched off, as the
 * most any further work on them could win.
 *
 * <p>A laptop GPU's clock drifts by more than most single features cost while it heats up, so the
 * player's settings are measured again between every two variants and each variant is compared with the
 * mean of the two baselines on either side of it, which cancels any drift that is close to linear over
 * that span. Every step runs {@value #WARMUP_FRAMES} frames to settle (the GPU timer reads results four
 * frames late, and the TDR guard steps bounces up over a few frames) and is then measured over
 * {@value #MEASURE_FRAMES} frames, reported as medians. The first baseline settles for
 * {@value #FIRST_WARMUP_FRAMES} frames instead: the GPU is still clocking down from the menu then, which read
 * 1-2 ms low in every test that had no SER hold. Settings are changed in memory only, are restored after every variant and when
 * the sweep ends or is cancelled, and are never written to the config file.
 *
 * <p>Each row also says how much the light wandered while nothing moved ({@link RtSteadiness}).
 *
 * <p>The player should stand still: a moving camera changes the scene between variants. Movement of
 * more than {@value #MOVE_TOLERANCE_BLOCKS} blocks is flagged in the report.
 */
public final class RtPerfSweep {
    public static final RtPerfSweep INSTANCE = new RtPerfSweep();

    private static final int WARMUP_FRAMES = 45;
    private static final int FIRST_WARMUP_FRAMES = WARMUP_FRAMES + 120;
    private static final int MEASURE_FRAMES = 120;
    private static final double MOVE_TOLERANCE_BLOCKS = 2.0;
    /** Key in the stage totals for the whole RT frame without its two trace passes. */
    static final String REST = "rest";

    /** What a row's frames must have cost the graphics card beside them to be worth a note, as a share of their time. */
    private static final double WORTH_A_NOTE = 0.01;

    private record Variant(String name, boolean baseline, Runnable apply) {
        Variant(String name, Runnable apply) {
            this(name, false, apply);
        }
    }

    /**
     * @param meanwhile what the graphics card prepared beside the frames of the row, or empty
     * @param wander    {@link RtSteadiness#read}, or null
     */
    record Result(String name, boolean baseline, double indirectMs, double primaryMs, double gpuFrameMs,
                  double frameMs, int samples, int serHeldSamples, String meanwhile, double[] wander) {
        Result(String name, boolean baseline, double indirectMs, double primaryMs, double gpuFrameMs,
               double frameMs, int samples) {
            this(name, baseline, indirectMs, primaryMs, gpuFrameMs, frameMs, samples, 0, "", null);
        }

        Result withWander(double[] value) {
            return new Result(name, baseline, indirectMs, primaryMs, gpuFrameMs, frameMs, samples, serHeldSamples, meanwhile, value);
        }
    }

    /** The graphics card is done with a frame this many frames later. */
    private static final int FRAMES_UNDER_WAY = 10;
    private RtSteadiness steadiness;
    /** How many frames of the current row {@link #steadiness} has noted. */
    private int lightNoted;

    private final List<Variant> variants = new ArrayList<>();
    private final List<Result> results = new ArrayList<>();
    private Runnable restore;
    /** The settings the test started from, printed at the top of the report. */
    private String context;
    /** What there was to trace in the first baseline. */
    private String scene;
    /** When the game stuttered before the test, and why. */
    private String slowMoments;
    private int variantIndex = -1;
    private int frameInVariant;
    private long lastFrameNanos;
    private final double[] indirect = new double[MEASURE_FRAMES];
    private final double[] primary = new double[MEASURE_FRAMES];
    private final double[] gpuFrame = new double[MEASURE_FRAMES];
    private final double[] interval = new double[MEASURE_FRAMES];
    private int samples;
    private int serHeldSamples;
    private RtSlowFrames.Prepared preparedBefore = RtSlowFrames.Prepared.NOTHING;
    private double pendingIndirect;
    private double pendingPrimary;
    private double pendingGpuFrame;
    private boolean pendingValid;
    // What the RT frame spends outside its two trace passes, added up over the frames measured with the player's own
    // settings. Means, not medians: a BLAS build costs time in the few frames that have one.
    private final Map<String, Double> pendingStages = new LinkedHashMap<>();
    private final Map<String, Double> stageTotals = new LinkedHashMap<>();
    private int stageFrames;
    private double startX;
    private double startY;
    private double startZ;
    private boolean moved;

    private RtPerfSweep() {
    }

    public boolean running() {
        return variantIndex >= 0;
    }

    /** Start a sweep, or cancel the one in progress. */
    public void toggle() {
        if (running()) {
            finish(true);
        } else {
            start();
        }
    }

    private void start() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || RtContext.currentOrNull() == null) {
            say(Component.translatable("caustica.options.perfTest.needWorld"), false);
            return;
        }
        long wallMillis = System.currentTimeMillis();
        slowMoments = RtSlowFrames.INSTANCE.report(wallMillis, ZoneId.systemDefault())
                + RtSlowFrames.INSTANCE.places(wallMillis) + RtTerrain.damageReport();
        buildVariants();
        results.clear();
        scene = null;
        stageTotals.clear();
        stageFrames = 0;
        startX = mc.player.getX();
        startY = mc.player.getY();
        startZ = mc.player.getZ();
        moved = false;
        int seconds = (variants.size() * (WARMUP_FRAMES + MEASURE_FRAMES)
                + FIRST_WARMUP_FRAMES - WARMUP_FRAMES) / 20;
        say(Component.translatable("caustica.options.perfTest.started", variants.size(), seconds), false);
        beginVariant(0);
    }

    private void buildVariants() {
        variants.clear();
        int bounces = CausticaConfig.Rt.Composite.MAX_BOUNCES.value();
        int spp = CausticaConfig.Rt.Composite.SPP.value();
        int ris = CausticaConfig.Rt.Lights.RIS_CANDIDATES.value();
        boolean clouds = CausticaConfig.Rt.Composite.CLOUDS.value();
        boolean fog = CausticaConfig.Rt.Composite.FOG_ENABLED.value();
        boolean volumetric = CausticaConfig.Rt.Composite.cloudStyleIndex() == 1;
        boolean simpleSky = CausticaConfig.Rt.Composite.SIMPLE_ROUGH_REFLECTION_SKY.value();
        boolean earlyRoulette = CausticaConfig.Rt.Composite.EARLY_ROULETTE.value();
        boolean fastClouds = CausticaConfig.Rt.Composite.FAST_VOLUMETRIC_CLOUDS.value();
        boolean skyCache = CausticaConfig.Rt.Composite.SKY_CACHE.value();
        boolean sharc = CausticaConfig.Rt.Sharc.ENABLED.value();
        boolean restir = CausticaConfig.Rt.Lights.RESTIR_SAMPLING.value();
        boolean halfResClouds = CausticaConfig.Rt.Composite.HALF_RES_CAMERA_CLOUDS.value();
        boolean simpleReflections = CausticaConfig.Rt.Composite.SIMPLE_REFLECTION_CLOUDS.value();
        boolean ser = CausticaConfig.Rt.Reorder.ENABLED.value();
        int sharcStart = CausticaConfig.Rt.Sharc.START_BOUNCE.value();
        float sharcBlend = CausticaConfig.Rt.Sharc.TEMPORAL_BLEND.value();
        String cloudText = clouds ? (volumetric ? "volumetric" : "classic") : "off";
        // Rain closes the cloud deck and makes the ground reflect it, so two reports only compare in the same weather;
        // the sun's height decides how far its shadow rays run, so the time (0 = 6 in the morning) is there too.
        ClientLevel level = Minecraft.getInstance().level;
        String weather = level == null ? "unknown" : level.getThunderLevel(1.0f) > 0.0f ? "thunder"
                : level.getRainLevel(1.0f) > 0.0f ? "rain" : "clear";
        long time = level == null ? 0L : Math.floorMod(level.getDefaultClockTime(), 24000L);
        String modVersion = FabricLoader.getInstance().getModContainer(CausticaMod.MOD_ID)
                .map(mod -> mod.getMetadata().getVersion().getFriendlyString()).orElse("unknown");
        RtContext gpu = RtContext.currentOrNull();
        context = String.format(Locale.ROOT, "Caustica " + modVersion + ", bounces %d, samples per pixel %d, RIS candidates %d, "
                + "clouds %s, fog %s, SHaRC %s, ReSTIR %s, SER %s, weather %s, time %d, tables: %s", bounces, spp, ris,
                cloudText, fog ? "on" : "off", sharc ? "on from bounce " + sharcStart : "off", restir ? "on" : "off",
                ser ? "on" : "off", weather, time, gpu != null ? gpu.tablePlacement() : "unknown")
                + "\npicture: " + picture() + "\ncomputer: " + computer();
        restore = () -> {
            CausticaConfig.Rt.Composite.MAX_BOUNCES.set(bounces);
            CausticaConfig.Rt.Composite.SPP.set(spp);
            CausticaConfig.Rt.Lights.RIS_CANDIDATES.set(ris);
            CausticaConfig.Rt.Composite.CLOUDS.set(clouds);
            CausticaConfig.Rt.Composite.FOG_ENABLED.set(fog);
            CausticaConfig.Rt.Composite.SIMPLE_ROUGH_REFLECTION_SKY.set(simpleSky);
            CausticaConfig.Rt.Composite.EARLY_ROULETTE.set(earlyRoulette);
            CausticaConfig.Rt.Composite.FAST_VOLUMETRIC_CLOUDS.set(fastClouds);
            CausticaConfig.Rt.Composite.SKY_CACHE.set(skyCache);
            CausticaConfig.Rt.Sharc.ENABLED.set(sharc);
            CausticaConfig.Rt.Lights.RESTIR_SAMPLING.set(restir);
            CausticaConfig.Rt.Composite.HALF_RES_CAMERA_CLOUDS.set(halfResClouds);
            CausticaConfig.Rt.Composite.SIMPLE_REFLECTION_CLOUDS.set(simpleReflections);
            CausticaConfig.Rt.Sharc.START_BOUNCE.set(sharcStart);
            CausticaConfig.Rt.Sharc.TEMPORAL_BLEND.set(sharcBlend);
            RtComposite.perfProbes = 0;
            RtAccel.probeLeftOut = 0;
        };
        List<Variant> tests = new ArrayList<>();
        // Rows answered on 2026-11-15 and left out to keep the test short: the sky cache, the simplified
        // rough-reflection sky, early path termination, bounces, RIS candidates, ReSTIR, SHaRC, fast
        // clouds, the fog and atmosphere probes, the clouds in reflections, in bounced light and their
        // shadow, and the 3D noise and 2D coverage inside the density (2.5 and about 0 ms).
        // Also answered: the march toward the sun (3.5 ms, but fewer samples visibly flatten the clouds).
        // Answered on 2026-12-22: half-resolution camera clouds (1 to 2 ms, within the drift), the clouds on
        // camera rays (1 to 3 ms) and in clear reflections (3 ms, 15 in rain), and simple reflection clouds
        // (1 ms, 6 in rain). Guessing part of the fog's sun rays was 2 ms slower than firing them all.
        // Probes: one piece of work removed (the image is wrong for that row), so the report shows what a
        // cheaper scheme for exactly that piece could save at most, before anyone builds one.
        // Also answered then: the fog's lamp rays cost 2.3 ms and firing the faint ones too up to 1.4 ms more.
        // Answered on 2026-12-23: the sun map saves the fog 4.2 ms against a shadow ray per path, and tracing the
        // camera ray in both passes instead of handing its surface over makes no difference. Shadow rays followed inside
        // the main shader instead of through the shader table save 4.5 ms.
        // Of the 18 ms of the indirect pass then, mobs, items and particles took 2.6 ms, the alpha test of leaves and plants
        // 1.9, the surfaces' shadow rays toward the sun 4.1 and the clouds 1.4 to 1.6; the fog took nothing.
        // Answered on 2026-12-24: the surfaces' shadow rays toward lamps cost 1.3 ms in the Nether and 4.3 in a room full of
        // lanterns. Following all rays inside the main shaders is 2 to 8 ms slower than calling a shader for each. The pack's
        // PBR maps cost bounced light nothing. The sun map saves bounced light 0.8 ms, now that shadow rays are cheap.
        // Among large panes of glass in the Nether the lamps' shadow rays cost 5.5 ms.
        // Answered on 2026-12-26: the light cache from the first bounce on instead of the second makes no difference, and
        // drawing the shadow rays toward the lamps of bounced light that hardly adds to a pixel by lot saves 0.2 to 0.5 ms.
        // Of the 5 ms that panes of glass cost the shadow rays there, asking each for its colour is one and stopping at
        // each the rest. Mobs, items and signs take 1.2 ms there; distant terrain, filling the sky maps and building terrain
        // beside the frames all make no difference that shows.
        // Two ways to have less work behind glass, which together took 4 to 6 ms longer there. Which of them does?
        tests.add(new Variant("probe: ways through glass followed once",
                () -> RtComposite.perfProbes = RtComposite.FEATURE_PROBE_PANES_ONCE));
        tests.add(new Variant("probe: faint mirror images from the light cache",
                () -> RtComposite.perfProbes = RtComposite.FEATURE_PROBE_FAINT_MIRROR));
        // The same light with more grain, among lamps behind walls.
        tests.add(new Variant("lamps picked without asking which can be seen, as before",
                () -> RtComposite.perfProbes = RtComposite.FEATURE_PROBE_HIDDEN_LAMPS));
        // Now that surfaces know which lamps reach them, half as many may do.
        if (ris > 4) {
            tests.add(new Variant("RIS candidates " + ris + " -> 4", () -> CausticaConfig.Rt.Lights.RIS_CANDIDATES.set(4)));
        }
        // Between panes of glass and in a forest a shadow ray asks many triangles whether they stop it.
        tests.add(new Variant("probe: shadow rays meet solid blocks only (no glass, leaves, plants)",
                () -> RtComposite.perfProbes = RtComposite.FEATURE_PROBE_SOLID_SHADOWS));
        tests.add(new Variant("shadow rays look for solid blocks first",
                () -> RtComposite.perfProbes = RtComposite.FEATURE_PROBE_SHADOWS_IN_TWO));
        // Rooms full of signs, frames and heads.
        tests.add(new Variant("probe: terrain only (no mobs, items, signs)",
                () -> RtAccel.probeLeftOut = 1 << RtAccel.KIND_ENTITY | 1 << RtAccel.KIND_PARTICLES));
        // For the last column: which of the ways to save rays makes the light wander? Two rays per pixel show how much of it
        // is mere grain.
        if (sharc) {
            tests.add(new Variant("light cache off", () -> CausticaConfig.Rt.Sharc.ENABLED.set(false)));
            tests.add(new Variant("light cache remembers four times as long",
                    () -> CausticaConfig.Rt.Sharc.TEMPORAL_BLEND.set(sharcBlend / 4.0f)));
        }
        if (restir) {
            tests.add(new Variant("ReSTIR off", () -> CausticaConfig.Rt.Lights.RESTIR_SAMPLING.set(false)));
        }
        if (spp == 1) {
            tests.add(new Variant("samples per pixel 1 -> 2", () -> CausticaConfig.Rt.Composite.SPP.set(2)));
        }
        if (spp > 1) {
            tests.add(new Variant("samples per pixel " + spp + " -> 1", () -> CausticaConfig.Rt.Composite.SPP.set(1)));
        }
        // Baseline, test, baseline, test, ..., baseline: every test sits between two baselines.
        variants.add(baselineVariant());
        for (Variant test : tests) {
            variants.add(test);
            variants.add(baselineVariant());
        }
    }

    /** What decides how a stutter comes about and is seen, beside the scene: sizes, frame generation, screen and memory. */
    private static String picture() {
        Minecraft mc = Minecraft.getInstance();
        SDL_DisplayMode mode = SDLVideo.SDL_GetCurrentDisplayMode(SDLVideo.SDL_GetDisplayForWindow(mc.getWindow().handle()));
        String screen = mode == null ? "unknown"
                : String.format(Locale.ROOT, "%dx%d at %.0f Hz", mode.w(), mode.h(), mode.refresh_rate());
        return RtComposite.INSTANCE.pictureSizes() + ", frame generation " + RtFramePresenter.INSTANCE.describe()
                + ", Reflex " + (RtReflex.enabled() ? "on" : "off") + ", screen " + screen
                + ", VSync " + (mc.options.enableVsync().get() ? "on" : "off")
                + ", view distance " + mc.options.getEffectiveRenderDistance()
                + ", video memory " + VulkanDiagnostics.videoMemory() + ", " + RtDeviceBringup.gpuName();
    }

    private static String computer() {
        Runtime java = Runtime.getRuntime();
        return String.format(Locale.ROOT, "%d processor threads, Java memory %d of %d MB in use, %s", java.availableProcessors(),
                java.totalMemory() - java.freeMemory() >> 20, java.maxMemory() >> 20, RtFrameStats.garbageCollector());
    }

    private static Variant baselineVariant() {
        return new Variant("your settings (baseline)", true, () -> { });
    }

    private void beginVariant(int index) {
        restore.run();
        variantIndex = index;
        variants.get(index).apply.run();
        frameInVariant = 0;
        samples = 0;
        serHeldSamples = 0;
        pendingValid = false;
        lastFrameNanos = 0L;
        Variant v = variants.get(index);
        say(Component.translatable("caustica.options.perfTest.progress", index + 1, variants.size(),
                v.baseline ? Component.translatable("caustica.options.perfTest.baseline")
                        : Component.literal(v.name)), true);
    }

    /** The scene about to be traced: how much there is in it decides what a ray costs. */
    void onScene(RtEntities.FrameEntities frame, int lamps) {
        if (!running() || scene != null || samples == 0) {
            return;
        }
        int[] kinds = new int[4];
        frame.baseInstances().forEach(instance -> kinds[RtAccel.kind(instance.customIndex())]++);
        frame.dynamicInstances().forEach(instance -> kinds[RtAccel.kind(instance.customIndex())]++);
        scene = String.format(Locale.ROOT, "%d pieces of terrain, %d of distant terrain, %d mobs, signs, items and the like, "
                        + "%d of particles, together with %d triangles (%d with an alpha test; built anew in a frame: %d), %d lamps",
                kinds[RtAccel.KIND_TERRAIN], kinds[RtAccel.KIND_DISTANT], kinds[RtAccel.KIND_ENTITY], kinds[RtAccel.KIND_PARTICLES],
                RtEntities.INSTANCE.triangles(), RtEntities.INSTANCE.testedTriangles(), frame.blas().size(), lamps);
    }

    /** One GPU-timed frame's pass durations, as harvested by {@link RtGpuTimer}. */
    void onGpuStage(String stage, long nanos) {
        if (!running()) {
            return;
        }
        double ms = nanos / 1.0e6;
        switch (stage) {
            case "gpu.traceIndirect" -> pendingIndirect += ms;
            case "gpu.tracePrimary" -> pendingPrimary += ms;
            case "gpu.frame" -> {
                pendingGpuFrame += ms;
                pendingValid = true;
            }
            default -> pendingStages.merge(stage, ms, Double::sum);
        }
    }

    /** Called once per composite frame on the render thread, after the timer harvested its results. */
    void onFrame() {
        if (!running()) {
            return;
        }
        long now = System.nanoTime();
        double frameMs = lastFrameNanos == 0L ? 0.0 : (now - lastFrameNanos) / 1.0e6;
        lastFrameNanos = now;
        Minecraft mc = Minecraft.getInstance();
        // The player keeps still for the whole test, and after a minute without input vanilla's inactivity
        // limit caps the game at 30 FPS: the later rows then measured the cap, and an idling GPU also
        // clocks differently. The test counts as input.
        mc.getFramerateLimitTracker().onInputReceived();
        if (mc.player != null) {
            double dx = mc.player.getX() - startX, dy = mc.player.getY() - startY, dz = mc.player.getZ() - startZ;
            if (dx * dx + dy * dy + dz * dz > MOVE_TOLERANCE_BLOCKS * MOVE_TOLERANCE_BLOCKS) {
                moved = true;
            }
        }
        frameInVariant++;
        if (frameInVariant == FRAMES_UNDER_WAY) {
            readLight();
        }
        int warmup = variantIndex == 0 ? FIRST_WARMUP_FRAMES : WARMUP_FRAMES;
        if (samples == 0) {
            preparedBefore = RtSlowFrames.Prepared.now();
        }
        if (frameInVariant > warmup && pendingValid && frameMs > 0.0 && samples < MEASURE_FRAMES) {
            indirect[samples] = pendingIndirect;
            primary[samples] = pendingPrimary;
            gpuFrame[samples] = pendingGpuFrame;
            interval[samples] = frameMs;
            samples++;
            if (variants.get(variantIndex).baseline) {
                pendingStages.forEach((stage, ms) -> stageTotals.merge(stage, ms, Double::sum));
                stageTotals.merge(REST, pendingGpuFrame - pendingIndirect - pendingPrimary, Double::sum);
                stageFrames++;
            }
            // The indirect pass runs without thread reordering while the SER guard holds it back (after a
            // world change or a refused hit), which is far slower: such a row is not comparable.
            if (RtSerGuard.holding()) {
                serHeldSamples++;
            }
        }
        pendingIndirect = pendingPrimary = pendingGpuFrame = 0.0;
        pendingStages.clear();
        pendingValid = false;
        if (samples >= MEASURE_FRAMES || frameInVariant > warmup + MEASURE_FRAMES * 3) {
            Variant v = variants.get(variantIndex);
            results.add(new Result(v.name, v.baseline, median(indirect, samples), median(primary, samples),
                    median(gpuFrame, samples), median(interval, samples), samples, serHeldSamples, meanwhile(), null));
            if (variantIndex + 1 < variants.size()) {
                beginVariant(variantIndex + 1);
            } else {
                finish(false);
            }
        }
    }

    /** While a row is measured, have the light of the denoised picture noted, which must be ready to be read. */
    void noteLight(RtContext ctx, VkCommandBuffer cmd, MemoryStack stack, RtImage picture) {
        int warmup = variantIndex == 0 ? FIRST_WARMUP_FRAMES : WARMUP_FRAMES;
        if (!running() || frameInVariant <= warmup || lightNoted >= MEASURE_FRAMES) {
            return;
        }
        if (steadiness == null) {
            steadiness = new RtSteadiness(ctx, picture, MEASURE_FRAMES);
        }
        if (steadiness.fits(picture)) {
            steadiness.record(cmd, stack, picture, lightNoted++);
        }
    }

    /** Add what was noted during the last row to its result. */
    private void readLight() {
        if (steadiness != null && lightNoted > 0 && !results.isEmpty()) {
            results.add(results.removeLast().withWander(steadiness.read(lightNoted)));
        }
        lightNoted = 0;
    }

    /** What the graphics card prepared beside the frames of this row, if it was more than a trifle. */
    private String meanwhile() {
        RtSlowFrames.Prepared prepared = RtSlowFrames.Prepared.NOTHING.plus(preparedBefore, RtSlowFrames.Prepared.now());
        return prepared.millis() > WORTH_A_NOTE * Arrays.stream(interval, 0, samples).sum() ? prepared.toString() : "";
    }

    /** Client tick: cancel if the world went away, so no setting stays changed. */
    public void tick(Minecraft mc) {
        if (running() && (mc.level == null || mc.player == null || RtContext.currentOrNull() == null)) {
            finish(true);
        }
    }

    private void finish(boolean cancelled) {
        if (restore != null) {
            restore.run();
        }
        variantIndex = -1;
        RtContext gpu = RtContext.currentOrNull();
        if (steadiness != null && gpu != null) {
            gpu.waitIdle();
            readLight();
            steadiness.destroy();
        }
        steadiness = null;
        lightNoted = 0;
        if (cancelled) {
            say(Component.translatable("caustica.options.perfTest.cancelled"), false);
            return;
        }
        String report = report();
        CausticaMod.LOGGER.info("\n{}", report);
        Path file = FabricLoader.getInstance().getGameDir().resolve("rt-frame-stats").resolve("perf-test-"
                + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH.mm.ss")) + ".txt");
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, report, StandardCharsets.UTF_8);
            say(Component.translatable("caustica.options.perfTest.done", file.getFileName().toString()), false);
        } catch (IOException e) {
            say(Component.translatable("caustica.options.perfTest.doneLog"), false);
        }
    }

    String report() {
        return report(results, moved, scene == null ? context : context + "\nscene: " + scene,
                stageMeans(stageTotals, stageFrames), slowMoments);
    }

    /**
     * What a frame with the player's own settings spends outside the two trace passes, longest first: "DLSS-RR 3.21,
     * TLAS build 0.40, ...". The frame's own time minus every timed piece is what has no timer of its own.
     */
    static String stageMeans(Map<String, Double> totals, int frames) {
        if (frames <= 0) {
            return null;
        }
        double untimed = totals.getOrDefault(REST, 0.0);
        List<Map.Entry<String, Double>> stages = new ArrayList<>();
        for (Map.Entry<String, Double> stage : totals.entrySet()) {
            if (!stage.getKey().equals(REST)) {
                stages.add(stage);
                untimed -= stage.getKey().equals(RtGpuTimer.FRAME_GENERATION) ? 0.0 : stage.getValue();
            }
        }
        stages.sort(Map.Entry.<String, Double>comparingByValue().reversed());
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Double> stage : stages) {
            sb.append(String.format(Locale.ROOT, "%s %.2f, ", stage.getKey().replaceFirst("^gpu\\.", ""),
                    stage.getValue() / frames));
        }
        return sb.append(String.format(Locale.ROOT, "not timed on its own %.2f", untimed / frames)).toString();
    }

    /**
     * Each variant against the mean of the baselines measured right before and right after it. The
     * baseline rows show how far the GPU drifted over the test; a variant whose two baselines differ by
     * more than its own difference is flagged, because that difference is then within the noise.
     */
    static String report(List<Result> results, boolean moved) {
        return report(results, moved, null, null, null);
    }

    static String report(List<Result> results, boolean moved, String context, String otherStages, String slowMoments) {
        StringBuilder sb = new StringBuilder("Caustica performance test (GPU medians, ms)\n");
        if (context != null) {
            sb.append("settings: ").append(context).append('\n');
        }
        sb.append(String.format(Locale.ROOT, "%-52s %9s %9s %9s %9s %9s %8s %11s%n", "setting", "indirect", "saved",
                "primary", "RT frame", "saved", "FPS", "wander %"));
        boolean anySerHeld = false;
        double minBase = Double.MAX_VALUE;
        double maxBase = -Double.MAX_VALUE;
        for (int i = 0; i < results.size(); i++) {
            Result r = results.get(i);
            String note = r.samples < MEASURE_FRAMES ? "  (only " + r.samples + " samples)" : "";
            if (r.serHeldSamples > 0) {
                anySerHeld = true;
                note += "  (SER held back)";
            }
            if (!r.meanwhile.isEmpty()) {
                note += "  (meanwhile: " + r.meanwhile + ")";
            }
            if (r.baseline) {
                minBase = Math.min(minBase, r.indirectMs);
                maxBase = Math.max(maxBase, r.indirectMs);
                sb.append(String.format(Locale.ROOT, "%-52s %9.2f %9s %9.2f %9.2f %9s %8.1f %11s%s%n", r.name,
                        r.indirectMs, "", r.primaryMs, r.gpuFrameMs, "", fps(r), wander(r), note));
                continue;
            }
            Result before = i > 0 && results.get(i - 1).baseline ? results.get(i - 1) : null;
            Result after = i + 1 < results.size() && results.get(i + 1).baseline ? results.get(i + 1) : null;
            double saved = aroundBaselines(before, after, Result::indirectMs) - r.indirectMs;
            double frameSaved = aroundBaselines(before, after, Result::gpuFrameMs) - r.gpuFrameMs;
            double spread = before != null && after != null
                    ? Math.abs(before.indirectMs - after.indirectMs) : Double.NaN;
            if (!Double.isNaN(spread) && spread > Math.abs(saved)) {
                note += String.format(Locale.ROOT, "  (noisy: baselines around it differ by %.2f)", spread);
            }
            sb.append(String.format(Locale.ROOT, "  %-50s %9.2f %+9.2f %9.2f %9.2f %+9.2f %8.1f %11s%s%n", r.name,
                    r.indirectMs, -saved, r.primaryMs, r.gpuFrameMs, -frameSaved, fps(r), wander(r), note));
        }
        if (maxBase >= minBase) {
            sb.append(String.format(Locale.ROOT, "baseline range over the test: %.2f - %.2f ms (drift %.2f ms)%n",
                    minBase, maxBase, maxBase - minBase));
        }
        if (otherStages != null) {
            sb.append("rest of the RT frame with your settings (means): ").append(otherStages).append('\n');
        }
        if (slowMoments != null) {
            sb.append(slowMoments);
        }
        if (anySerHeld) {
            sb.append("WARNING: rows marked 'SER held back' ran while thread reordering was paused (it pauses "
                    + "after a world change or a refused hit); the indirect pass is much slower then, so compare "
                    + "only rows without the mark, or run the test again.\n");
        }
        if (moved) {
            sb.append("WARNING: the player moved during the test; differences mix setting cost with scene change.\n");
        }
        sb.append("'saved' is the time a change removes from the indirect pass and from the whole RT frame, "
                + "relative to the mean of the baselines measured just before and after it (negative = cheaper, "
                + "positive = the option turned off was saving that much). FPS includes CPU time. 'wander' is how "
                + "much the light of a patch of the picture strayed while nothing moved: of the middle patch / of the "
                + "tenth that strays most.\n");
        return sb.toString();
    }

    /** Mean of the baselines on either side of a variant, or the one that exists; NaN with neither. */
    private static double aroundBaselines(Result before, Result after,
                                          java.util.function.ToDoubleFunction<Result> value) {
        if (before != null && after != null) {
            return (value.applyAsDouble(before) + value.applyAsDouble(after)) * 0.5;
        }
        if (before != null || after != null) {
            return value.applyAsDouble(before != null ? before : after);
        }
        return Double.NaN;
    }

    private static String wander(Result r) {
        return r.wander == null ? "-" : String.format(Locale.ROOT, "%.2f/%.2f", 100.0 * r.wander[0], 100.0 * r.wander[1]);
    }

    private static double fps(Result r) {
        return r.frameMs > 0 ? 1000.0 / r.frameMs : 0.0;
    }

    static double median(double[] values, int count) {
        if (count <= 0) {
            return 0.0;
        }
        double[] copy = Arrays.copyOf(values, count);
        Arrays.sort(copy);
        return count % 2 == 1 ? copy[count / 2] : (copy[count / 2 - 1] + copy[count / 2]) * 0.5;
    }

    private static void say(Component message, boolean actionBar) {
        CausticaMod.LOGGER.info(message.getString());
        try {
            Minecraft.getInstance().gui.chatListener().handleSystemMessage(message, actionBar);
        } catch (RuntimeException ignored) {
            // The log line above carries the message when there is no chat to show it in.
        }
    }
}
