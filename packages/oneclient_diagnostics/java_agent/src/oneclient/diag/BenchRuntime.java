package oneclient.diag;

import java.io.File;
import java.io.RandomAccessFile;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Namespace-agnostic in-game benchmark runtime supporting both Mojang unobfuscated builds
 * (MC 26.1+) and Fabric Intermediary builds (MC 1.16 - 1.21.11) without hard compile-time
 * references to {@code net.minecraft.*} classes.
 */
public final class BenchRuntime {
    private static volatile boolean initialized;
    private static volatile boolean active;
    private static volatile boolean tickHookConfirmed;
    private static volatile long clientTickCount;
    private static volatile long renderFrameCount;
    private static int tickErrorLogCount;
    private static volatile boolean log4jInitAttempted;
    private static volatile Object log4jLogger;
    private static volatile Method log4jInfoMethod;
    private static volatile Method log4jWarnMethod;
    private static volatile String passId = "unknown";
    private static volatile String mode = "legacy";
    private static volatile String mcVersion = "";
    private static volatile int warmupSecs = 15;
    private static volatile int durationSecs = 30;

    private static final int MAX_FRAME_SAMPLES = 60_000;
    private static final long[] frameTimesNs = new long[MAX_FRAME_SAMPLES];
    private static int frameSampleCount;
    private static long captureFrameCount;
    private static long lastFrameWallNs = -1L;

    private enum Stage {
        WAITING_FOR_WORLD,
        WARMUP,
        STARTING_SPARK,
        CAPTURING,
        WAITING_FOR_SPARK_UPLOAD,
        STOPPING
    }

    private static Stage stage = Stage.WAITING_FOR_WORLD;
    private static final String BENCHMARK_WORLD_FOLDER = "oneclient_perf_benchmark";
    private static final String BENCHMARK_WORLD_MARKER = ".oneclient_diag_temp";

    private static long stageStartNs;
    private static boolean sparkStarted;
    private static long sparkLogStartOffset;
    private static long lastSparkPollNs;
    private static long sparkUrlSeenNs = -1L;
    private static double msptSum;
    private static long msptCount;
    private static long peakHeapBytes;
    private static volatile String autoJoinWorld = "";
    private static boolean autoJoinAttempted;
    private static boolean autoJoinMissingWorldLogged;
    private static boolean autoJoinMissingMethodLogged;
    private static boolean autoJoinSkipReasonLogged;
    private static boolean autoJoinLazyReloadDone;
    private static int autoJoinWaitTicks;
    private static long lastTotalGcMs = -1L;
    private static long maxGcTickDeltaMs;
    private static boolean fallbackThreadStarted;
    private static boolean otherWorldReported;
    private static boolean playerPicksWorld;

    // Recording & replay state (tick-synced 20 TPS pose + KeyMapping action macro).
    private static final int TICK_FLAG_SPRINT = 1 << 0;
    private static final int TICK_FLAG_SNEAK = 1 << 1;
    private static final int TICK_FLAG_SWING = 1 << 2;
    private static final int TICK_FLAG_HUD_HIDDEN = 1 << 3;
    private static final int TICK_FLAG_SCREEN_OPEN = 1 << 4;
    private static final int MAX_RECORDING_TICKS = 6000;

    private static final Set<String> EXCLUDED_KEY_MAPPINGS =
            Collections.unmodifiableSet(
                    new LinkedHashSet<>(
                            Arrays.asList(
                                    "key.forward",
                                    "key.back",
                                    "key.left",
                                    "key.right",
                                    "key.jump",
                                    "key.sprint",
                                    "key.hotbar.1",
                                    "key.hotbar.2",
                                    "key.hotbar.3",
                                    "key.hotbar.4",
                                    "key.hotbar.5",
                                    "key.hotbar.6",
                                    "key.hotbar.7",
                                    "key.hotbar.8",
                                    "key.hotbar.9",
                                    "key.togglePerspective",
                                    "key.chat",
                                    "key.command",
                                    "key.screenshot",
                                    "key.fullscreen",
                                    "key.saveToolbarActivator",
                                    "key.loadToolbarActivator",
                                    "key.spectatorOutlines",
                                    "key.smoothCamera",
                                    "key.socialInteractions")));

    private static final class TickFrame {
        final int tick;
        final double x;
        final double y;
        final double z;
        final float yaw;
        final float pitch;
        final int perspective;
        final int flags;
        final int hotbar;
        final List<String> keys;
        final List<String> slotItems;

        TickFrame(
                int tick,
                double x,
                double y,
                double z,
                float yaw,
                float pitch,
                int perspective,
                int flags,
                int hotbar,
                List<String> keys,
                List<String> slotItems) {
            this.tick = tick;
            this.x = x;
            this.y = y;
            this.z = z;
            this.yaw = yaw;
            this.pitch = pitch;
            this.perspective = perspective;
            this.flags = flags;
            this.hotbar = hotbar;
            this.keys = keys != null ? keys : Collections.emptyList();
            this.slotItems = slotItems != null ? slotItems : Collections.emptyList();
        }
    }

    private static final String INITIAL_WORLD_SNAPSHOT_DIR = "oneclient_diag_initial_world";

    private static volatile Object lastMcRef;
    private static boolean recordingActive;
    private static String recordingName = "";
    private static String recordingWorldFolder = "";
    private static long recordingStartDayTime = -1L;
    private static String recordingStartWeather = "clear";
    private static volatile boolean initialSnapshotReady;
    private static final List<TickFrame> recordedTicks = new ArrayList<>();
    private static final List<String> pendingHeadPressedKeys = new ArrayList<>();
    private static final Map<String, Integer> lastRecordedClickCounts = new HashMap<>();
    private static final Set<Long> recordedModifiedChunks = new LinkedHashSet<>();
    private static final String[] recordedHotbarSlotItems = new String[9];
    private static boolean hotbarSnapshotInitialized;
    private static boolean screenDirtyForHotbarSync;
    private static volatile boolean itemRegistryResolved;
    private static Object cachedItemRegistry;
    private static Method cachedRegistryGetKeyMethod;
    private static boolean wasInWorldDuringRecord;
    private static float lastRecordedAttackAnim;
    private static final List<TickFrame> replayTicks = new ArrayList<>();
    private static final List<int[]> replayPregenChunks = new ArrayList<>();
    private static long replayStartDayTime = -1L;
    private static String replayStartWeather = "clear";
    private static int replayTickIndex;
    private static TickFrame replayPrevFrame;
    private static TickFrame replayCurrFrame;
    private static final Set<String> replayActiveKeys = new LinkedHashSet<>();
    private static boolean screenCloseErrorLogged;

    // Cached reflection handles for player/options pose & actions.
    private static volatile Class<?> cachedPlayerClass;
    private static Method cachedGetXMethod;
    private static Method cachedGetYMethod;
    private static Method cachedGetZMethod;
    private static Method cachedGetYRotMethod;
    private static Method cachedGetXRotMethod;
    private static Method cachedSetPosMethod;
    private static Method cachedSetDeltaMovementMethod;
    private static Method cachedSetYRotMethod;
    private static Method cachedSetXRotMethod;
    private static Method cachedSetYHeadRotMethod;
    private static Field cachedYRotOField;
    private static Field cachedXRotOField;
    private static Field cachedYHeadRotOField;
    private static Field cachedYBodyRotField;
    private static Field cachedYBodyRotOField;
    private static Field cachedXOField;
    private static Field cachedYOField;
    private static Field cachedZOField;
    private static Method cachedIsSprintingMethod;
    private static Method cachedSetSprintingMethod;
    private static Method cachedIsShiftKeyDownMethod;
    private static Method cachedSetShiftKeyDownMethod;
    private static Method cachedCalculateEntityAnimationMethod;
    private static Field cachedSwingingField;
    private static Field cachedSwingTimeField;
    private static Field cachedAttackAnimField;
    private static Method cachedSwingMethod;
    private static Object cachedMainHandEnum;
    private static Method cachedGetInventoryMethod;
    private static Field cachedInventoryField;
    private static Field cachedHideGuiField;
    private static Field cachedKeyMappingsField;
    private static volatile Class<?> cachedKeyMappingClass;
    private static Method cachedKeyGetNameMethod;
    private static Method cachedKeyIsDownMethod;
    private static Method cachedKeySetDownMethod;
    private static Field cachedKeyClickCountField;
    private static Method cachedGetCameraTypeMethod;
    private static Method cachedSetCameraTypeMethod;
    private static Object[] cachedCameraTypeValues;

    // Cached reflection handles resolved once for the runtime Minecraft class so CAPTURING ticks
    // incur near-zero overhead and zero per-tick reflection scans.
    private static volatile boolean hasDirectSnapshot;
    private static volatile Object directWorld;
    private static volatile Object directPlayer;
    private static volatile Object directScreen;
    private static volatile File directGameDir;
    private static volatile Object directServer;
    private static volatile Supplier<List<String>> directF3LinesSupplier;
    private static volatile String pendingDirectAutoJoinWorld;
    private static volatile boolean pendingDirectDismissScreen;
    private static volatile boolean pendingDirectStop;
    private static volatile Class<?> cachedMcClass;
    private static Field cachedLevelField;
    private static Field cachedPlayerField;
    private static Field cachedOptionsField;
    private static Field cachedPauseOnLostFocusField;
    private static Field cachedGuiField;
    private static Method cachedGuiScreenMethod;
    private static Method cachedGuiSetScreenMethod;
    private static Field cachedDirectScreenField;
    private static Method cachedDirectSetScreenMethod;
    private static Field cachedGameDirField;
    private static Method cachedGetServerMethod;
    private static Field cachedServerField;
    private static Method cachedServerAvgTickNanosMethod;
    private static Method cachedServerAvgTickMsMethod;
    private static Field cachedServerTickTimesField;

    private static final Set<Object> clickedScreens =
            Collections.newSetFromMap(new IdentityHashMap<>());

    private BenchRuntime() {}

    private static void diagInfo(String msg) {
        try {
            System.out.println(msg);
            System.out.flush();
        } catch (Throwable ignored) {
        }
        logToLog4j(false, msg);
    }

    private static void diagErr(String msg) {
        try {
            System.err.println(msg);
            System.err.flush();
        } catch (Throwable ignored) {
        }
        logToLog4j(true, msg);
    }

    public static void reportMixinError(String tag, Throwable err) {
        StringBuilder sb = new StringBuilder();
        sb.append("[OneClient-Diag] Mixin error (").append(tag).append("): ").append(err);
        if (err != null) {
            StackTraceElement[] st = err.getStackTrace();
            int limit = Math.min(6, st.length);
            for (int i = 0; i < limit; i++) {
                sb.append("\n  at ").append(st[i]);
            }
        }
        diagErr(sb.toString());
    }

    private static void logToLog4j(boolean warn, String msg) {
        try {
            if (!log4jInitAttempted) {
                log4jInitAttempted = true;
                ClassLoader cl =
                        lastMcRef != null
                                ? lastMcRef.getClass().getClassLoader()
                                : BenchRuntime.class.getClassLoader();
                Class<?> logManagerCls =
                        Class.forName("org.apache.logging.log4j.LogManager", false, cl);
                Method getLogger = logManagerCls.getMethod("getLogger", String.class);
                Object logger = getLogger.invoke(null, "OneClient-Diag");
                if (logger != null) {
                    log4jInfoMethod = logger.getClass().getMethod("info", String.class);
                    log4jWarnMethod = logger.getClass().getMethod("warn", String.class);
                    log4jLogger = logger;
                }
            }
            Object logger = log4jLogger;
            Method m = warn ? log4jWarnMethod : log4jInfoMethod;
            if (logger != null && m != null) {
                m.invoke(logger, msg);
            }
        } catch (Throwable ignored) {
        }
    }

    private static String formatDiagnosticSnapshot(Object mc) {
        Object world = null;
        Object player = null;
        Object screen = null;
        Object server = null;
        File gameDir = null;
        try {
            world =
                    hasDirectSnapshot
                            ? directWorld
                            : (cachedLevelField != null && mc != null
                                    ? cachedLevelField.get(mc)
                                    : null);
        } catch (Throwable ignored) {
        }
        try {
            player =
                    hasDirectSnapshot
                            ? directPlayer
                            : (cachedPlayerField != null && mc != null
                                    ? cachedPlayerField.get(mc)
                                    : null);
        } catch (Throwable ignored) {
        }
        try {
            screen = mc != null ? getCurrentScreen(mc) : directScreen;
        } catch (Throwable ignored) {
        }
        try {
            server = mc != null ? resolveSingleplayerServer(mc) : directServer;
        } catch (Throwable ignored) {
        }
        try {
            gameDir = resolveGameDirectory(mc);
        } catch (Throwable ignored) {
        }
        boolean polyLobby = false;
        if (mc != null && tickHookConfirmed) {
            try {
                polyLobby = isPolyPlusLobbyShowing(mc);
            } catch (Throwable ignored) {
            }
        }
        return "ticks="
                + clientTickCount
                + " frames="
                + renderFrameCount
                + " waitTicks="
                + autoJoinWaitTicks
                + " stage="
                + stage
                + " hasDirect="
                + hasDirectSnapshot
                + " autoJoin="
                + (autoJoinWorld == null || autoJoinWorld.isEmpty() ? "<empty>" : autoJoinWorld)
                + " world="
                + (world != null)
                + " player="
                + (player != null)
                + " server="
                + (server != null)
                + " screen="
                + (screen != null ? screen.getClass().getName() : "null")
                + " gameDir="
                + (gameDir != null ? gameDir.getAbsolutePath() : "null")
                + " polyPlusLobby="
                + polyLobby;
    }

    public static synchronized void init(boolean fromJavaAgent) {
        if (initialized) {
            return;
        }
        initialized = true;
        loadConfig();
        if (!active) {
            return;
        }
        if (isRecordMode()) {
            diagInfo(
                    "[OneClient-Diag] Recording mode active (mc="
                            + mcVersion
                            + "). Join a singleplayer world and run /diag rec.");
            return;
        }

        if (isReplayMode()) {
            loadReplayRecording();
            if (!replayTicks.isEmpty()) {
                int recSecs = Math.max(1, (replayTicks.size() + 19) / 20);
                durationSecs = recSecs;
            }
        }

        diagInfo(
                "[OneClient-Diag] Benchmark harness active mode="
                        + mode
                        + " pass="
                        + passId
                        + " warmup="
                        + warmupSecs
                        + "s duration="
                        + durationSecs
                        + "s replayTicks="
                        + replayTicks.size()
                        + " autoJoin="
                        + (autoJoinWorld == null || autoJoinWorld.isEmpty()
                                ? "<empty>"
                                : autoJoinWorld));

        ClassLoader cl = BenchRuntime.class.getClassLoader();
        boolean hasOfficialMc =
                cl != null && cl.getResource("net/minecraft/client/Minecraft.class") != null;
        boolean hasIntermediaryMc =
                cl != null && cl.getResource("net/minecraft/class_310.class") != null;

        if (!hasOfficialMc && !hasIntermediaryMc) {
            startLegacyTimingFallbackThread();
        } else {
            startHookVerificationWatchdog();
        }
    }

    public static boolean isActive() {
        if (!initialized) {
            init(false);
        }
        return active;
    }

    private static boolean isRecordMode() {
        return "record".equalsIgnoreCase(mode);
    }

    private static boolean isReplayMode() {
        return "replay".equalsIgnoreCase(mode);
    }

    private static void loadConfig() {
        String propActive = System.getProperty("oneclient.diag.active", "");
        String propMode = System.getProperty("oneclient.diag.mode", "");
        String propPass = System.getProperty("oneclient.diag.passId", "");
        String propWarmup = System.getProperty("oneclient.diag.warmupSecs", "");
        String propDuration = System.getProperty("oneclient.diag.durationSecs", "");
        String propAutoJoin = System.getProperty("oneclient.diag.autoJoinWorld", "");

        if ("true".equalsIgnoreCase(propActive.trim())) {
            active = true;
        }
        if (!propMode.trim().isEmpty()) {
            mode = propMode.trim().toLowerCase(Locale.ROOT);
        }
        if (!propPass.trim().isEmpty()) {
            passId = propPass.trim();
        }
        if (!propAutoJoin.trim().isEmpty()) {
            autoJoinWorld = propAutoJoin.trim();
        }
        warmupSecs = parsePositiveInt(propWarmup, warmupSecs);
        durationSecs = parsePositiveInt(propDuration, durationSecs);

        try {
            Path cfg = Paths.get("config", "oneclient_diag_bench.json");
            if (Files.isRegularFile(cfg)) {
                String json = new String(Files.readAllBytes(cfg), StandardCharsets.UTF_8);
                if (!active && json.contains("\"active\": true")) {
                    active = true;
                }
                if (propMode.trim().isEmpty()) {
                    String modeFromJson = matchJsonString(json, "mode");
                    if (modeFromJson != null && !modeFromJson.trim().isEmpty()) {
                        mode = modeFromJson.trim().toLowerCase(Locale.ROOT);
                    }
                }
                String verFromJson = matchJsonString(json, "mc_version");
                if (verFromJson != null && !verFromJson.trim().isEmpty()) {
                    mcVersion = verFromJson.trim();
                }
                if ("unknown".equals(passId)) {
                    String fromJson = matchJsonString(json, "pass_id");
                    if (fromJson != null && !fromJson.isEmpty()) {
                        passId = fromJson;
                    }
                }
                if (propWarmup.isEmpty()) {
                    Integer w = matchJsonInt(json, "warmup_secs");
                    if (w != null && w >= 0) {
                        warmupSecs = w;
                    }
                }
                if (propDuration.isEmpty()) {
                    Integer d = matchJsonInt(json, "sample_duration_secs");
                    if (d != null && d > 0) {
                        durationSecs = d;
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        if (autoJoinWorld.isEmpty()) {
            try {
                Path autoJoinCfg = Paths.get("config", "oneclient_diag_autojoin.json");
                if (Files.isRegularFile(autoJoinCfg)) {
                    String json =
                            new String(Files.readAllBytes(autoJoinCfg), StandardCharsets.UTF_8);
                    String wf = matchJsonString(json, "world_folder");
                    if (wf != null && !wf.trim().isEmpty()) {
                        autoJoinWorld = wf.trim();
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    public static void onRenderFrame(long frameTimeNs) {
        renderFrameCount++;
        if (!active || stage != Stage.CAPTURING) {
            lastFrameWallNs = -1L;
            return;
        }
        long nowNs = System.nanoTime();
        if (lastFrameWallNs > 0L) {
            long deltaNs = nowNs - lastFrameWallNs;
            if (deltaNs > 0L && deltaNs < 10_000_000_000L) {
                captureFrameCount++;
                if (frameSampleCount < MAX_FRAME_SAMPLES) {
                    frameTimesNs[frameSampleCount++] = deltaNs;
                }
            }
        }
        lastFrameWallNs = nowNs;
    }

    /**
     * Runs at the HEAD of {@code Minecraft.tick()} before {@code handleKeybinds()} consumes
     * {@code KeyMapping.clickCount}. Records active keybinds in record mode and injects
     * recorded keybinds + screen-close transitions in replay mode.
     */
    public static void onClientTickHead(Object mc) {
        try {
            if (!isActive() || mc == null) {
                return;
            }
            lastMcRef = mc;
            ensureMcReflectionInitialized(mc);

            if (isRecordMode()) {
                pendingHeadPressedKeys.clear();
                if (recordingActive
                        && isWorldAndPlayerReady(mc)
                        && resolveSingleplayerServer(mc) != null) {
                    capturePressedKeyMappings(mc, pendingHeadPressedKeys);
                }
                return;
            }

            if (isReplayMode()
                    && stage == Stage.CAPTURING
                    && !replayTicks.isEmpty()
                    && replayTickIndex < replayTicks.size()
                    && isWorldAndPlayerReady(mc)) {
                TickFrame curr = replayTicks.get(replayTickIndex);
                applyReplayKeysAtTickHead(mc, replayCurrFrame, curr);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void onClientTick(Object mc) {
        try {
            if (!isActive() || mc == null) {
                return;
            }
            lastMcRef = mc;
            clientTickCount++;
            ensureMcReflectionInitialized(mc);
            if (!tickHookConfirmed) {
                tickHookConfirmed = true;
                diagInfo(
                        "[OneClient-Diag] Client tick hook active ("
                                + mc.getClass().getName()
                                + ") "
                                + formatDiagnosticSnapshot(mc));
            }

            if (isRecordMode()) {
                handleRecordModeTick(mc);
                return;
            }

            if (!isWorldAndPlayerReady(mc)) {
                if (stage == Stage.WARMUP
                        || stage == Stage.STARTING_SPARK
                        || stage == Stage.CAPTURING) {
                    releaseAllReplayedKeys(mc);
                    stage = Stage.WAITING_FOR_WORLD;
                }
                tryAutoJoinLegacyWorld(mc);
                tryAutoBypassConfirmationScreen(mc);
                return;
            }

            if (stage != Stage.WAITING_FOR_WORLD) {
                disablePauseOnLostFocus(mc);
                dismissPauseScreenIfOpen(mc);
            }

            long now = System.nanoTime();
            switch (stage) {
                case WAITING_FOR_WORLD:
                    if (!isBenchmarkWorld(mc)) {
                        if (!otherWorldReported) {
                            otherWorldReported = true;
                            diagErr(
                                    "[OneClient-Diag] Not in the benchmark world (levelId="
                                            + resolveActiveWorldFolder(mc)
                                            + "); open '"
                                            + BENCHMARK_WORLD_FOLDER
                                            + "' to start the capture");
                        }
                        return;
                    }
                    ensureWindowFullscreen(mc);
                    if (isReplayMode() && !replayTicks.isEmpty()) {
                        lockSceneForReplay(mc);
                        TickFrame first = replayTicks.get(0);
                        applyReplayTick(mc, first, first, false);
                    } else {
                        lockScene(mc);
                    }
                    stage = Stage.WARMUP;
                    stageStartNs = now;
                    diagInfo(
                            "[OneClient-Diag] Benchmark world entered for pass="
                                    + passId
                                    + "; warming up for "
                                    + warmupSecs
                                    + "s");
                    break;

                case WARMUP:
                    if (isReplayMode() && !replayTicks.isEmpty()) {
                        TickFrame first = replayTicks.get(0);
                        applyReplayTick(mc, first, first, false);
                    }
                    if (now - stageStartNs >= warmupSecs * 1_000_000_000L) {
                        sparkStarted =
                                tryDispatchSparkCommand(mc, "spark profiler start --thread *");
                        if (sparkStarted) {
                            stage = Stage.STARTING_SPARK;
                            stageStartNs = now;
                        } else {
                            beginCaptureStage(mc, now);
                        }
                    }
                    break;

                case STARTING_SPARK:
                    if (isReplayMode() && !replayTicks.isEmpty()) {
                        TickFrame first = replayTicks.get(0);
                        applyReplayTick(mc, first, first, false);
                    }
                    if (now - stageStartNs >= 250_000_000L) {
                        beginCaptureStage(mc, now);
                    }
                    break;

                case CAPTURING:
                    sampleTickMetrics(mc);
                    boolean replayFinished = false;
                    if (isReplayMode() && !replayTicks.isEmpty()) {
                        if (replayTickIndex < replayTicks.size()) {
                            TickFrame curr = replayTicks.get(replayTickIndex);
                            TickFrame prev = replayCurrFrame != null ? replayCurrFrame : curr;
                            replayPrevFrame = prev;
                            replayCurrFrame = curr;
                            applyReplayTick(mc, prev, curr, true);
                            replayTickIndex++;
                        }
                        if (replayTickIndex >= replayTicks.size()) {
                            replayFinished = true;
                        }
                    }
                    if (replayFinished || now - stageStartNs >= durationSecs * 1_000_000_000L) {
                        releaseAllReplayedKeys(mc);
                        double elapsedSecs = (now - stageStartNs) / 1_000_000_000.0;
                        writeTelemetryFile(mc, elapsedSecs);
                        if (sparkStarted) {
                            sparkLogStartOffset = getLatestLogSize(mc);
                            lastSparkPollNs = now;
                            sparkUrlSeenNs = -1L;
                            tryDispatchSparkCommand(mc, "spark profiler stop");
                            stage = Stage.WAITING_FOR_SPARK_UPLOAD;
                            stageStartNs = now;
                            diagInfo(
                                    "[OneClient-Diag] Capture complete; waiting up to 20s for Spark upload before exit...");
                        } else {
                            triggerCleanStop(mc);
                        }
                    }
                    break;

                case WAITING_FOR_SPARK_UPLOAD:
                    if (sparkUrlSeenNs > 0L) {
                        if (now - sparkUrlSeenNs >= 500_000_000L) {
                            tryDispatchSparkCommand(mc, "spark profiler cancel");
                            triggerCleanStop(mc);
                        }
                        break;
                    }
                    if (now - lastSparkPollNs >= 250_000_000L) {
                        lastSparkPollNs = now;
                        if (hasNewSparkUploadUrl(mc, sparkLogStartOffset)) {
                            sparkUrlSeenNs = now;
                            diagInfo(
                                    "[OneClient-Diag] Detected Spark upload URL; stopping after 500ms settle window...");
                            break;
                        }
                    }
                    if (now - stageStartNs >= 20_000_000_000L) {
                        tryDispatchSparkCommand(mc, "spark profiler cancel");
                        triggerCleanStop(mc);
                    }
                    break;

                case STOPPING:
                    break;
            }
        } catch (Throwable err) {
            if (tickErrorLogCount < 3) {
                tickErrorLogCount++;
                reportMixinError("onClientTick#" + tickErrorLogCount, err);
            }
        }
    }

    private static void ensureMcReflectionInitialized(Object mc) {
        Class<?> cls = mc.getClass();
        if (cachedMcClass == cls) {
            return;
        }
        synchronized (BenchRuntime.class) {
            if (cachedMcClass == cls) {
                return;
            }
            try {
                cachedOptionsField = findAccessibleField(cls, "options", "field_1690", "f_58088711");
                if (cachedOptionsField != null) {
                    try {
                        Object opts = cachedOptionsField.get(mc);
                        if (opts != null) {
                            cachedPauseOnLostFocusField =
                                    findAccessibleField(
                                            opts.getClass(),
                                            "pauseOnLostFocus",
                                            "field_1837",
                                            "f_30564865");
                        }
                    } catch (Throwable ignored) {
                    }
                }

                // Direct @Shadow bridges (such as Ornithe 1.8.9 MinecraftOrnithe189BenchMixin)
                // already supply level/player/screen/gameDir/server, so skip reflective scans on
                // heavily-mixed Minecraft classes.
                if (!hasDirectSnapshot) {
                    cachedLevelField =
                            findAccessibleField(cls, "level", "field_1687", "f_26407825");
                    cachedPlayerField =
                            findAccessibleField(cls, "player", "field_1724", "f_28396371");

                    cachedGuiField = findAccessibleField(cls, "gui");
                    if (cachedGuiField != null) {
                        try {
                            Object gui = cachedGuiField.get(mc);
                            if (gui != null) {
                                cachedGuiScreenMethod =
                                        findZeroArgMethod(gui.getClass(), "screen");
                                cachedGuiSetScreenMethod =
                                        findOneArgMethod(gui.getClass(), "setScreen");
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                    cachedDirectScreenField =
                            findAccessibleField(cls, "screen", "field_1755", "f_70816363");
                    cachedDirectSetScreenMethod = findSetScreenMethod(cls);
                    cachedGameDirField =
                            findAccessibleField(cls, "gameDirectory", "field_1697", "f_25803373");
                    cachedGetServerMethod =
                            findZeroArgMethod(
                                    cls, "getSingleplayerServer", "method_1576", "m_37046522");
                    cachedServerField =
                            findAccessibleField(
                                    cls, "singleplayerServer", "field_1766", "f_54883745");
                }
            } catch (Throwable err) {
                diagErr("[OneClient-Diag] Reflection init warning: " + err);
            } finally {
                cachedMcClass = cls;
            }
        }
    }

    /**
     * Publishes a zero-reflection client snapshot from version-specific mixins (such as Ornithe
     * 1.8.9 {@code MinecraftOrnithe189BenchMixin}) so {@code BenchRuntime} never has to call {@code
     * Field.get} on {@code Minecraft}.
     */
    public static void updateDirectClientSnapshot(
            Object mc, Object world, Object player, Object screen, File gameDir, Object server) {
        if (mc != null) {
            lastMcRef = mc;
        }
        directWorld = world;
        directPlayer = player;
        directScreen = screen;
        if (gameDir != null) {
            directGameDir = gameDir;
        }
        directServer = server;
        hasDirectSnapshot = true;
    }

    public static void setDirectF3LinesSupplier(Supplier<List<String>> supplier) {
        directF3LinesSupplier = supplier;
    }

    public static String pollPendingDirectAutoJoinWorld() {
        String world = pendingDirectAutoJoinWorld;
        pendingDirectAutoJoinWorld = null;
        return world;
    }

    public static boolean pollPendingDirectDismissScreen() {
        boolean val = pendingDirectDismissScreen;
        pendingDirectDismissScreen = false;
        return val;
    }

    public static boolean pollPendingDirectStop() {
        boolean val = pendingDirectStop;
        pendingDirectStop = false;
        return val;
    }

    public static void stopPolyPlusLobbyIfPresent(Object mc) {
        try {
            ClassLoader cl =
                    mc != null
                            ? mc.getClass().getClassLoader()
                            : BenchRuntime.class.getClassLoader();
            Class<?> lobbyCls =
                    Class.forName("org.polyfrost.polyplus.client.lobby.LobbyScene", false, cl);
            Method stopMethod = lobbyCls.getMethod("stop");
            stopMethod.invoke(null);
            diagInfo("[OneClient-Diag] Stopped PolyPlus 3D lobby before world auto-join");
        } catch (Throwable ignored) {
        }
    }

    private static boolean isPolyPlusLobbyShowing(Object mc) {
        try {
            ClassLoader cl =
                    mc != null
                            ? mc.getClass().getClassLoader()
                            : BenchRuntime.class.getClassLoader();
            Class<?> lobbyCls =
                    Class.forName("org.polyfrost.polyplus.client.lobby.LobbyScene", false, cl);
            Method showingMethod = lobbyCls.getMethod("showing");
            return Boolean.TRUE.equals(showingMethod.invoke(null));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isWorldAndPlayerReady(Object mc) {
        try {
            Object level =
                    hasDirectSnapshot
                            ? directWorld
                            : (cachedLevelField != null ? cachedLevelField.get(mc) : null);
            Object player =
                    hasDirectSnapshot
                            ? directPlayer
                            : (cachedPlayerField != null ? cachedPlayerField.get(mc) : null);
            if (level == null || player == null) {
                return false;
            }
            if (isPolyPlusLobbyShowing(mc)) {
                return false;
            }
            return resolveSingleplayerServer(mc) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void disablePauseOnLostFocus(Object mc) {
        try {
            if (cachedOptionsField == null) {
                return;
            }
            Object opts = cachedOptionsField.get(mc);
            if (opts == null) {
                return;
            }
            Field pauseField = cachedPauseOnLostFocusField;
            if (pauseField == null) {
                pauseField =
                        findAccessibleField(
                                opts.getClass(), "pauseOnLostFocus", "field_1837", "f_30564865");
                cachedPauseOnLostFocusField = pauseField;
            }
            if (pauseField != null && pauseField.getBoolean(opts)) {
                pauseField.setBoolean(opts, false);
            }
        } catch (Throwable ignored) {
        }
    }

    private static Object getCurrentScreen(Object mc) {
        if (hasDirectSnapshot) {
            return directScreen;
        }
        try {
            if (cachedGuiField != null) {
                Object gui = cachedGuiField.get(mc);
                if (gui != null) {
                    if (cachedGuiScreenMethod == null) {
                        cachedGuiScreenMethod = findZeroArgMethod(gui.getClass(), "screen");
                    }
                    if (cachedGuiScreenMethod != null) {
                        return cachedGuiScreenMethod.invoke(gui);
                    }
                }
            }
            if (cachedDirectScreenField != null) {
                return cachedDirectScreenField.get(mc);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void dismissPauseScreenIfOpen(Object mc) {
        Object screen = getCurrentScreen(mc);
        if (screen == null) {
            return;
        }
        String simple = screen.getClass().getSimpleName();
        if (!"PauseScreen".equals(simple)
                && !"class_433".equals(simple)
                && !"C_55401126".equals(simple)) {
            return;
        }
        if (hasDirectSnapshot) {
            pendingDirectDismissScreen = true;
            return;
        }
        try {
            if (cachedGuiField != null) {
                Object gui = cachedGuiField.get(mc);
                if (gui != null) {
                    if (cachedGuiSetScreenMethod == null) {
                        cachedGuiSetScreenMethod = findOneArgMethod(gui.getClass(), "setScreen");
                    }
                    if (cachedGuiSetScreenMethod != null) {
                        cachedGuiSetScreenMethod.invoke(gui, new Object[] {null});
                        return;
                    }
                }
            }
            if (cachedDirectSetScreenMethod != null) {
                cachedDirectSetScreenMethod.invoke(mc, new Object[] {null});
            }
        } catch (Throwable ignored) {
        }
    }

    private static void beginCaptureStage(Object mc, long nowNs) {
        stage = Stage.CAPTURING;
        stageStartNs = nowNs;
        frameSampleCount = 0;
        captureFrameCount = 0;
        lastFrameWallNs = -1L;
        msptSum = 0.0;
        msptCount = 0;
        peakHeapBytes = 0;
        lastTotalGcMs = readTotalGcMillis();
        maxGcTickDeltaMs = 0;
        replayTickIndex = 0;
        replayPrevFrame = null;
        replayCurrFrame = null;
        replayActiveKeys.clear();
        if (isReplayMode() && mc != null) {
            if (!replayPregenChunks.isEmpty()) {
                dispatchServerCommand(mc, "forceload remove all");
            }
            if (replayStartDayTime >= 0L) {
                dispatchServerCommand(mc, "time set " + replayStartDayTime);
            }
            dispatchServerCommand(mc, "gamerule doDaylightCycle true");
            dispatchServerCommand(mc, "gamerule advance_time true");
        }
        diagInfo(
                "[OneClient-Diag] Started "
                        + durationSecs
                        + "s capture for pass="
                        + passId
                        + " mode="
                        + mode
                        + " (spark="
                        + sparkStarted
                        + ")");
    }

    private static void ensureWindowFullscreen(Object mc) {
        if (mc == null) {
            return;
        }
        try {
            ClassLoader cl = mc.getClass().getClassLoader();
            Class<?> fsMgrClass = Class.forName("dev.kirant.cwb.FullscreenManager", false, cl);
            Object mgr = fsMgrClass.getMethod("getInstance").invoke(null);
            if (mgr != null) {
                Object curMode = fsMgrClass.getMethod("getFullscreenMode").invoke(mgr);
                if (curMode != null && "OFF".equals(curMode.toString())) {
                    @SuppressWarnings({"rawtypes", "unchecked"})
                    Class<? extends Enum> modeEnum =
                            (Class<? extends Enum>)
                                    Class.forName("dev.kirant.cwb.FullscreenMode", false, cl);
                    @SuppressWarnings({"rawtypes", "unchecked"})
                    Object exclusive = Enum.valueOf(modeEnum, "EXCLUSIVE");
                    fsMgrClass.getMethod("setFullscreenMode", modeEnum).invoke(mgr, exclusive);
                    diagInfo(
                            "[OneClient-Diag] Enforced CWB FullscreenMode.EXCLUSIVE in-game");
                }
            }
        } catch (Throwable ignored) {
        }

        try {
            Object window = resolveWindow(mc);
            if (window != null) {
                Object isFs = invokeZeroArgAny(window, "isFullscreen", "method_4498");
                if (Boolean.FALSE.equals(isFs)) {
                    invokeZeroArgAny(window, "toggleFullScreen", "method_4500");
                    diagInfo("[OneClient-Diag] Enforced Window.toggleFullScreen() in-game");
                }
            }
        } catch (Throwable ignored) {
        }

        try {
            Field fsField = findAccessibleField(mc.getClass(), "f_96101654");
            if (fsField != null && Boolean.FALSE.equals(fsField.get(mc))) {
                invokeZeroArgAny(mc, "m_87006267");
                diagInfo("[OneClient-Diag] Enforced 1.8.9 toggleFullscreen() in-game");
            }
        } catch (Throwable ignored) {
        }
    }

    private static Object resolveWindow(Object mc) {
        Object direct = invokeZeroArgAny(mc, "getWindow", "method_22683");
        if (direct != null) {
            return direct;
        }
        Field wf = findAccessibleField(mc.getClass(), "window", "field_1704");
        if (wf != null) {
            try {
                Object val = wf.get(mc);
                if (val != null) {
                    return val;
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            for (Method m : mc.getClass().getMethods()) {
                if (m.getParameterCount() == 0
                        && (m.getReturnType().getName().endsWith("Window")
                                || m.getReturnType().getName().endsWith("class_1041"))) {
                    try {
                        return m.invoke(mc);
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Schedules a known confirmation screen bypass on the Minecraft client thread (used by both
     * unobfuscated and Intermediary screen mixins).
     */
    public static void scheduleKnownScreenBypass(final Object screen) {
        if (screen == null || !isActive()) {
            return;
        }
        Object mc = resolveMinecraftSingleton(screen.getClass().getClassLoader());
        if (mc instanceof Executor) {
            ((Executor) mc)
                    .execute(
                            () -> {
                                tryBypassScreenDirectCallbacks(screen);
                            });
        } else {
            tryBypassScreenDirectCallbacks(screen);
        }
    }

    private static Object resolveMinecraftSingleton(ClassLoader cl) {
        String[] candidates = {"net.minecraft.client.Minecraft", "net.minecraft.class_310"};
        String[] methods = {"getInstance", "method_1551", "m_20213497"};
        for (String cn : candidates) {
            try {
                Class<?> mcCls = Class.forName(cn, false, cl);
                for (String mn : methods) {
                    try {
                        Method m = mcCls.getMethod(mn);
                        Object inst = m.invoke(null);
                        if (inst != null) {
                            return inst;
                        }
                    } catch (NoSuchMethodException ignored) {
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static boolean tryBypassScreenDirectCallbacks(Object screen) {
        if (screen == null || clickedScreens.contains(screen) || !isOpeningBenchmarkWorld()) {
            return false;
        }
        String clsName = screen.getClass().getName();
        try {
            // 1. BackupConfirmScreen / net.minecraft.class_405 -> listener.proceed(false, false)
            if (clsName.endsWith("BackupConfirmScreen") || clsName.endsWith("class_405")) {
                Field f = findAccessibleField(screen.getClass(), "onProceed", "field_46857", "field_2366");
                Object listener = f != null ? f.get(screen) : null;
                if (listener != null) {
                    for (Method m : listener.getClass().getMethods()) {
                        Class<?>[] pts = m.getParameterTypes();
                        if (pts.length == 2 && pts[0] == boolean.class && pts[1] == boolean.class) {
                            clickedScreens.add(screen);
                            m.setAccessible(true);
                            System.out.println(
                                    "[OneClient-Diag] Bypassing BackupConfirmScreen ("
                                            + screen.getClass().getSimpleName()
                                            + ") -> proceed(false, false)");
                            m.invoke(listener, Boolean.FALSE, Boolean.FALSE);
                            return true;
                        }
                    }
                }
            }

            // 2. ConfirmExperimentalFeaturesScreen / net.minecraft.class_7745 -> callback.accept(true)
            if (clsName.endsWith("ConfirmExperimentalFeaturesScreen")
                    || clsName.endsWith("class_7745")) {
                Field f = findAccessibleField(screen.getClass(), "callback", "field_40447");
                Object cb = f != null ? f.get(screen) : null;
                if (cb != null) {
                    Method accept = cb.getClass().getMethod("accept", boolean.class);
                    clickedScreens.add(screen);
                    accept.setAccessible(true);
                    System.out.println(
                            "[OneClient-Diag] Bypassing ConfirmExperimentalFeaturesScreen ("
                                    + screen.getClass().getSimpleName()
                                    + ") -> accept(true)");
                    accept.invoke(cb, Boolean.TRUE);
                    return true;
                }
            }

            // 3. DatapackLoadFailureScreen / net.minecraft.class_5346 -> safeModeCallback.run()
            if (clsName.endsWith("DatapackLoadFailureScreen") || clsName.endsWith("class_5346")) {
                Field f =
                        findAccessibleField(
                                screen.getClass(),
                                "safeModeCallback",
                                "field_46860",
                                "field_25266");
                Object cb = f != null ? f.get(screen) : null;
                if (cb instanceof Runnable) {
                    clickedScreens.add(screen);
                    System.out.println(
                            "[OneClient-Diag] Bypassing DatapackLoadFailureScreen ("
                                    + screen.getClass().getSimpleName()
                                    + ") -> Safe Mode");
                    ((Runnable) cb).run();
                    return true;
                }
            }
        } catch (Throwable err) {
            System.err.println("[OneClient-Diag] Direct screen callback bypass error: " + err);
        }
        return false;
    }

    private static File resolveMarkedBenchmarkWorldDir(Object mc, String folderName) {
        File gameDir = resolveGameDirectory(mc);
        File worldDir = new File(new File(gameDir, "saves"), folderName);
        if (new File(worldDir, "level.dat").isFile()
                && new File(worldDir, BENCHMARK_WORLD_MARKER).isFile()) {
            return worldDir;
        }
        File cwdWorldDir = new File(new File(new File("."), "saves"), folderName);
        if (new File(cwdWorldDir, "level.dat").isFile()
                && new File(cwdWorldDir, BENCHMARK_WORLD_MARKER).isFile()) {
            return cwdWorldDir;
        }
        return worldDir;
    }

    private static void reloadAutoJoinConfigLazily(Object mc) {
        if (autoJoinLazyReloadDone) {
            return;
        }
        autoJoinLazyReloadDone = true;
        try {
            String propAutoJoin = System.getProperty("oneclient.diag.autoJoinWorld", "");
            if (propAutoJoin != null && !propAutoJoin.trim().isEmpty()) {
                autoJoinWorld = propAutoJoin.trim();
                return;
            }
        } catch (Throwable ignored) {
        }
        File[] candidates = {
            new File(new File(resolveGameDirectory(mc), "config"), "oneclient_diag_autojoin.json"),
            new File(new File(".", "config"), "oneclient_diag_autojoin.json")
        };
        for (File candidate : candidates) {
            try {
                Path p = candidate.toPath();
                if (Files.isRegularFile(p)) {
                    String json = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
                    String wf = matchJsonString(json, "world_folder");
                    if (wf != null && !wf.trim().isEmpty()) {
                        autoJoinWorld = wf.trim();
                        diagInfo(
                                "[OneClient-Diag] Lazily loaded autoJoinWorld="
                                        + autoJoinWorld
                                        + " from "
                                        + candidate.getAbsolutePath());
                        return;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void tryAutoJoinLegacyWorld(Object mc) {
        if (autoJoinAttempted) {
            return;
        }
        if (autoJoinWorld == null || autoJoinWorld.isEmpty()) {
            reloadAutoJoinConfigLazily(mc);
            if (autoJoinWorld == null || autoJoinWorld.isEmpty()) {
                if (!autoJoinSkipReasonLogged) {
                    autoJoinSkipReasonLogged = true;
                    diagErr(
                            "[OneClient-Diag] Skipping legacy auto-join: autoJoinWorld is empty ("
                                    + formatDiagnosticSnapshot(mc)
                                    + ")");
                }
                return;
            }
        }
        if (resolveSingleplayerServer(mc) != null) {
            if (!autoJoinSkipReasonLogged) {
                autoJoinSkipReasonLogged = true;
                diagInfo(
                        "[OneClient-Diag] Skipping legacy auto-join: singleplayer server already active ("
                                + formatDiagnosticSnapshot(mc)
                                + ")");
            }
            return;
        }
        if (++autoJoinWaitTicks < 15) {
            return;
        }

        File worldDir = resolveMarkedBenchmarkWorldDir(mc, autoJoinWorld);
        File levelDat = new File(worldDir, "level.dat");
        File marker = new File(worldDir, BENCHMARK_WORLD_MARKER);
        if (!levelDat.isFile() || !marker.isFile()) {
            if (!autoJoinMissingWorldLogged) {
                autoJoinMissingWorldLogged = true;
                diagErr(
                        "[OneClient-Diag] Skipping legacy auto-join: marked benchmark world missing at "
                                + worldDir.getAbsolutePath());
            }
            return;
        }

        if (hasDirectSnapshot) {
            autoJoinAttempted = true;
            diagInfo(
                    "[OneClient-Diag] Auto-joining legacy benchmark world (direct Ornithe hook): "
                            + autoJoinWorld);
            pendingDirectAutoJoinWorld = autoJoinWorld;
            return;
        }

        Method launchMethod =
                findLegacyLaunchIntegratedServerMethod(
                        mc.getClass(), "m_16362034", "launchIntegratedServer", "func_71371_a");
        if (launchMethod == null) {
            if (!autoJoinMissingMethodLogged) {
                autoJoinMissingMethodLogged = true;
                diagErr(
                        "[OneClient-Diag] Skipping legacy auto-join: launchIntegratedServer not found on "
                                + mc.getClass().getName());
            }
            return;
        }

        stopPolyPlusLobbyIfPresent(mc);
        autoJoinAttempted = true;
        diagInfo("[OneClient-Diag] Auto-joining legacy benchmark world: " + autoJoinWorld);
        try {
            launchMethod.invoke(mc, autoJoinWorld, autoJoinWorld, null);
        } catch (Throwable err) {
            diagErr("[OneClient-Diag] Legacy world auto-join failed: " + err);
        }
    }

    private static Method findLegacyLaunchIntegratedServerMethod(
            Class<?> startCls, String... methodNames) {
        for (String methodName : methodNames) {
            Class<?> cls = startCls;
            while (cls != null) {
                try {
                    for (Method m : cls.getDeclaredMethods()) {
                        Class<?>[] pts = m.getParameterTypes();
                        if (methodName.equals(m.getName())
                                && pts.length == 3
                                && pts[0] == String.class
                                && pts[1] == String.class) {
                            try {
                                m.setAccessible(true);
                                return m;
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
                cls = cls.getSuperclass();
            }
        }
        return null;
    }

    private static Method findRunnableOneArgMethod(Class<?> startCls, String... methodNames) {
        for (String methodName : methodNames) {
            Class<?> cls = startCls;
            while (cls != null) {
                try {
                    for (Method m : cls.getDeclaredMethods()) {
                        Class<?>[] pts = m.getParameterTypes();
                        if (methodName.equals(m.getName())
                                && pts.length == 1
                                && pts[0] == Runnable.class) {
                            try {
                                m.setAccessible(true);
                                return m;
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
                cls = cls.getSuperclass();
            }
            try {
                Method pub = startCls.getMethod(methodName, Runnable.class);
                pub.setAccessible(true);
                return pub;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static void tryAutoBypassConfirmationScreen(Object mc) {
        Object screen = getCurrentScreen(mc);
        if (screen == null || clickedScreens.contains(screen)) {
            return;
        }
        String screenName = screen.getClass().getSimpleName();
        if ("SelectWorldScreen".equals(screenName) || "class_526".equals(screenName)) {
            playerPicksWorld = true;
        }
        if (!isOpeningBenchmarkWorld()) {
            return;
        }
        if (tryBypassScreenDirectCallbacks(screen)) {
            return;
        }

        Object rawChildren = invokeZeroArgAny(screen, "children", "method_25396");
        if (!(rawChildren instanceof Collection<?>)) {
            return;
        }
        Collection<?> children = (Collection<?>) rawChildren;
        if (children.isEmpty()) {
            return;
        }

        for (Object widget : children) {
            if (widget == null) {
                continue;
            }
            Field onPressField = findAccessibleField(widget.getClass(), "onPress", "field_22767");
            if (onPressField == null) {
                continue;
            }
            Field activeField = findAccessibleField(widget.getClass(), "active", "field_22763");
            Field visibleField = findAccessibleField(widget.getClass(), "visible", "field_22764");
            try {
                if (activeField != null && !activeField.getBoolean(widget)) {
                    continue;
                }
                if (visibleField != null && !visibleField.getBoolean(widget)) {
                    continue;
                }
            } catch (Throwable ignored) {
            }

            Object msg = invokeZeroArgAny(widget, "getMessage", "method_25369");
            if (msg == null) {
                Field msgField = findAccessibleField(widget.getClass(), "message", "field_22754");
                if (msgField != null) {
                    try {
                        msg = msgField.get(widget);
                    } catch (Throwable ignored) {
                    }
                }
            }
            Object rawText = msg != null ? invokeZeroArgAny(msg, "getString") : null;
            String label =
                    rawText instanceof String
                            ? ((String) rawText).trim().toLowerCase(Locale.ROOT)
                            : "";
            if (label.contains("i know what i'm doing")
                    || label.equals("proceed")
                    || label.equals("continue")
                    || label.contains("safe mode")) {
                clickedScreens.add(screen);
                try {
                    Object onPress = onPressField.get(widget);
                    if (onPress != null) {
                        for (Method pm : onPress.getClass().getMethods()) {
                            if ("onPress".equals(pm.getName()) && pm.getParameterCount() == 1) {
                                pm.setAccessible(true);
                                System.out.println(
                                        "[OneClient-Diag] Auto-clicking confirmation button '"
                                                + label
                                                + "' on "
                                                + screen.getClass().getSimpleName());
                                pm.invoke(onPress, widget);
                                return;
                            }
                        }
                    }
                } catch (Throwable err) {
                    System.err.println("[OneClient-Diag] Button auto-click failed: " + err);
                }
            }
        }
    }

    /**
     * Prompts can also be about the player's own save, such as an upgrade without a backup. Minecraft
     * writes session.lock when it opens a save, so the newest one belongs to the save being opened.
     * Older versions ask first when a save is picked from the world list, so using the list counts too.
     */
    private static boolean isOpeningBenchmarkWorld() {
        if (playerPicksWorld) {
            return false;
        }
        Path saves = Paths.get("saves");
        Path benchmark = saves.resolve(BENCHMARK_WORLD_FOLDER);
        if (!Files.isRegularFile(benchmark.resolve(BENCHMARK_WORLD_MARKER))) {
            return false;
        }
        long opened =
                Math.max(
                        benchmark.resolve("session.lock").toFile().lastModified(),
                        ManagementFactory.getRuntimeMXBean().getStartTime());
        File[] others = saves.toFile().listFiles();
        if (others == null) {
            return false;
        }
        for (File save : others) {
            if (!BENCHMARK_WORLD_FOLDER.equals(save.getName())
                    && new File(save, "session.lock").lastModified() >= opened) {
                return false;
            }
        }
        return true;
    }

    private static Object resolveSingleplayerServer(Object mc) {
        if (hasDirectSnapshot) {
            return directServer;
        }
        try {
            if (Boolean.FALSE.equals(invokeZeroArgAny(mc, "m_10057689"))) {
                return null;
            }
            if (cachedGetServerMethod != null) {
                Object srv = cachedGetServerMethod.invoke(mc);
                if (srv != null) {
                    return srv;
                }
            }
            if (cachedServerField != null) {
                return cachedServerField.get(mc);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Gives every pass the same view: Minecraft spawns the player at a random spot around the world
     * spawn. Dropping from above the terrain lands on the surface without knowing its height, and
     * creative mode takes no fall damage.
     */
    private static void lockScene(Object mc) {
        dispatchServerCommand(mc, "gamemode creative @a");
        // The gamerule was renamed in 1.21.11, a version rejects the name it doesn't know
        dispatchServerCommand(mc, "gamerule doDaylightCycle false");
        dispatchServerCommand(mc, "gamerule advance_time false");
        dispatchServerCommand(mc, "time set 6000");
        dispatchServerCommand(mc, "weather clear 6000");
        dispatchServerCommand(mc, "tp @a 0.5 200 0.5 0 15");
    }

    /**
     * Anchors the world's starting time, weather, and tick-0 player coordinates during warmup.
     * Daylight cycle is unfrozen on the exact tick CAPTURING begins while weather stays locked
     * to the recorded weather state so RNG weather cannot skew passes.
     */
    private static void lockSceneForReplay(Object mc) {
        dispatchServerCommand(mc, "gamerule doDaylightCycle false");
        dispatchServerCommand(mc, "gamerule advance_time false");
        dispatchServerCommand(mc, "gamerule doWeatherCycle false");
        dispatchServerCommand(mc, "gamerule advance_weather false");
        if (replayStartDayTime >= 0L) {
            dispatchServerCommand(mc, "time set " + replayStartDayTime);
        }
        String weather =
                ("rain".equals(replayStartWeather) || "thunder".equals(replayStartWeather))
                        ? replayStartWeather
                        : "clear";
        dispatchServerCommand(mc, "weather " + weather + " 1000000");
        if (!replayPregenChunks.isEmpty()) {
            for (int[] chunk : replayPregenChunks) {
                int bx = chunk[0] * 16;
                int bz = chunk[1] * 16;
                dispatchServerCommand(mc, "forceload add " + bx + " " + bz);
            }
        }
        if (!replayTicks.isEmpty()) {
            TickFrame t0 = replayTicks.get(0);
            dispatchServerCommand(
                    mc,
                    String.format(
                            Locale.ROOT,
                            "tp @a %.4f %.4f %.4f %.3f %.3f",
                            t0.x,
                            t0.y,
                            t0.z,
                            t0.yaw,
                            t0.pitch));
        }
    }

    private static String resolveActiveWorldFolder(Object mc) {
        Object server = resolveSingleplayerServer(mc);
        if (server == null) {
            return null;
        }
        Field storageField =
                findAccessibleField(server.getClass(), "storageSource", "field_23784");
        try {
            Object storage = storageField == null ? null : storageField.get(server);
            Object levelId =
                    storage != null
                            ? invokeZeroArgAny(storage, "getLevelId", "method_27005")
                            // Before 1.16 (Ornithe 1.8.9 m_70179823/f_72078420 (folderName),
                            // m_65157856/f_99410319 (worldName))
                            : invokeZeroArgAny(
                                    server,
                                    "getLevelIdName",
                                    "method_3865",
                                    "m_70179823",
                                    "m_65157856");
            if (levelId == null) {
                Field folderField =
                        findAccessibleField(server.getClass(), "f_72078420", "f_99410319");
                if (folderField != null) {
                    levelId = folderField.get(server);
                }
            }
            return levelId instanceof String ? (String) levelId : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** The player can open one of their own saves by hand, which must never be changed or measured. */
    private static boolean isBenchmarkWorld(Object mc) {
        String levelId = resolveActiveWorldFolder(mc);
        if (!BENCHMARK_WORLD_FOLDER.equals(levelId)) {
            return false;
        }
        try {
            Path marker =
                    resolveGameDirectory(mc)
                            .toPath()
                            .resolve("saves")
                            .resolve(BENCHMARK_WORLD_FOLDER)
                            .resolve(BENCHMARK_WORLD_MARKER);
            if (Files.isRegularFile(marker)) {
                return true;
            }
            Path cwdMarker =
                    Paths.get("saves", BENCHMARK_WORLD_FOLDER, BENCHMARK_WORLD_MARKER);
            return Files.isRegularFile(cwdMarker);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean tryDispatchSparkCommand(Object mc, String command) {
        ClassLoader cl = mc.getClass().getClassLoader();
        if (cl == null || cl.getResource("me/lucko/spark/common/SparkPlatform.class") == null) {
            diagInfo(
                    "[OneClient-Diag] Spark not detected on classpath; skipping command: "
                            + command);
            return false;
        }
        boolean ok = dispatchServerCommand(mc, command);
        if (ok) {
            diagInfo("[OneClient-Diag] Dispatched Spark command: " + command);
        } else {
            diagErr("[OneClient-Diag] Failed to dispatch Spark command: " + command);
        }
        return ok;
    }

    private static boolean dispatchServerCommand(Object mc, final String command) {
        final boolean isSparkCmd = command != null && command.startsWith("spark ");
        try {
            final Object server = resolveSingleplayerServer(mc);
            if (server == null) {
                return false;
            }
            Runnable task = () -> executeServerCommandOnServerThread(server, command, isSparkCmd);
            if (server instanceof Executor) {
                ((Executor) server).execute(task);
                return true;
            }
            Method addScheduledTask = findRunnableOneArgMethod(server.getClass(), "m_78135006");
            if (addScheduledTask == null) {
                if (isSparkCmd) {
                    diagErr(
                            "[OneClient-Diag] Spark command failed: addScheduledTask (m_78135006) not found on "
                                    + server.getClass().getName());
                }
                return false;
            }
            addScheduledTask.invoke(server, task);
            return true;
        } catch (Throwable err) {
            if (isSparkCmd) {
                diagErr("[OneClient-Diag] Spark command dispatch error: " + err);
            }
            return false;
        }
    }

    private static void executeServerCommandOnServerThread(
            Object server, String command, boolean isSparkCmd) {
        try {
            // 1. Modern MC (1.16+): Brigadier Commands + CommandSourceStack.
            // Note: Ornithe 1.8.9 `osl-executors` mixes `Executor` onto `MinecraftServer`, so
            // scheduling via `Executor` does NOT imply modern `getCommands`/`createCommandSourceStack` exist.
            Object commands = invokeZeroArgAny(server, "getCommands", "method_3734");
            Object sourceStack =
                    invokeZeroArgAny(server, "createCommandSourceStack", "method_3739");
            if (commands != null && sourceStack != null) {
                Method perform =
                        findCommandMethod(
                                commands.getClass(),
                                sourceStack,
                                "performPrefixedCommand",
                                "method_44252",
                                "performCommand",
                                "method_9249");
                if (perform != null) {
                    perform.invoke(commands, sourceStack, command);
                } else if (isSparkCmd) {
                    diagErr(
                            "[OneClient-Diag] Spark command failed: perform method not found on "
                                    + commands.getClass().getName());
                }
                return;
            }

            // 2. Legacy MC (incl. Ornithe 1.8.9): CommandHandler (m_27636421/f_64434672 + m_64252524).
            Object cmdMgr = invokeZeroArgAny(server, "m_27636421");
            if (cmdMgr == null) {
                Field f = findAccessibleField(server.getClass(), "f_64434672");
                if (f != null) {
                    cmdMgr = f.get(server);
                }
            }
            if (cmdMgr == null) {
                if (isSparkCmd) {
                    diagErr(
                            "[OneClient-Diag] Spark command failed: modern commands/sourceStack absent and legacy command manager (m_27636421/f_64434672) is null on "
                                    + server.getClass().getName());
                }
                return;
            }
            Method execMethod = findCommandMethod(cmdMgr.getClass(), server, "m_64252524");
            if (execMethod != null) {
                Object res = execMethod.invoke(cmdMgr, server, command);
                if (isSparkCmd && res instanceof Integer && ((Integer) res).intValue() == 0) {
                    diagErr("[OneClient-Diag] Spark command returned 0 matches: " + command);
                }
            } else if (isSparkCmd) {
                diagErr(
                        "[OneClient-Diag] Spark command failed: execute method (m_64252524) not found on "
                                + cmdMgr.getClass().getName());
            }
        } catch (Throwable err) {
            if (isSparkCmd) {
                diagErr("[OneClient-Diag] Spark command threw: " + err);
            }
        }
    }

    private static void sampleTickMetrics(Object mc) {
        try {
            Object server = resolveSingleplayerServer(mc);
            if (server != null) {
                Double mspt = readServerMspt(server);
                if (mspt != null && mspt >= 0.0 && mspt < 10_000.0) {
                    msptSum += mspt;
                    msptCount++;
                }
            }
        } catch (Throwable ignored) {
        }

        try {
            MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
            long used = mem.getHeapMemoryUsage().getUsed();
            if (used > peakHeapBytes) {
                peakHeapBytes = used;
            }
        } catch (Throwable ignored) {
        }

        long currentGc = readTotalGcMillis();
        if (lastTotalGcMs >= 0 && currentGc >= lastTotalGcMs) {
            long delta = currentGc - lastTotalGcMs;
            if (delta > maxGcTickDeltaMs) {
                maxGcTickDeltaMs = delta;
            }
        }
        lastTotalGcMs = currentGc;
    }

    private static Double readServerMspt(Object server) {
        try {
            Method nanosMethod = cachedServerAvgTickNanosMethod;
            if (nanosMethod == null
                    && cachedServerAvgTickMsMethod == null
                    && cachedServerTickTimesField == null) {
                nanosMethod =
                        findZeroArgMethod(
                                server.getClass(), "getAverageTickTimeNanos", "method_54834");
                if (nanosMethod != null) {
                    cachedServerAvgTickNanosMethod = nanosMethod;
                } else {
                    cachedServerAvgTickMsMethod =
                            findZeroArgMethod(
                                    server.getClass(),
                                    "getCurrentSmoothedTickTime",
                                    "getAverageTickTime",
                                    "method_54832");
                    if (cachedServerAvgTickMsMethod == null) {
                        cachedServerTickTimesField =
                                findAccessibleField(
                                        server.getClass(), "f_25885353", "tickTimeArray");
                    }
                }
            }
            if (cachedServerAvgTickNanosMethod != null) {
                Object val = cachedServerAvgTickNanosMethod.invoke(server);
                if (val instanceof Number) {
                    return Double.valueOf(((Number) val).longValue() / 1_000_000.0);
                }
            }
            if (cachedServerAvgTickMsMethod != null) {
                Object val = cachedServerAvgTickMsMethod.invoke(server);
                if (val instanceof Number) {
                    return Double.valueOf(((Number) val).doubleValue());
                }
            }
            if (cachedServerTickTimesField != null) {
                Object raw = cachedServerTickTimesField.get(server);
                if (raw instanceof long[]) {
                    long[] ticks = (long[]) raw;
                    if (ticks.length > 0) {
                        double sum = 0.0;
                        int count = 0;
                        for (long t : ticks) {
                            if (t > 0L) {
                                sum += (double) t;
                                count++;
                            }
                        }
                        if (count > 0) {
                            return Double.valueOf((sum / count) / 1_000_000.0);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static long readTotalGcMillis() {
        long sum = 0;
        try {
            for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
                long t = bean.getCollectionTime();
                if (t > 0) {
                    sum += t;
                }
            }
        } catch (Throwable ignored) {
        }
        return sum;
    }

    private static File resolveGameDirectory(Object mc) {
        if (hasDirectSnapshot && directGameDir != null) {
            return directGameDir;
        }
        if (mc != null && cachedGameDirField != null) {
            try {
                Object val = cachedGameDirField.get(mc);
                if (val instanceof File) {
                    return (File) val;
                }
            } catch (Throwable ignored) {
            }
        }
        return new File(".");
    }

    private static int resolveReportedFps(Object mc) {
        if (mc == null) {
            return 0;
        }
        Object res = invokeZeroArgAny(mc, "getFps", "method_47599", "m_10005242");
        if (res instanceof Number) {
            return ((Number) res).intValue();
        }
        Field staticFps = findAccessibleField(mc.getClass(), "fps", "field_1738", "f_78126936");
        if (staticFps != null) {
            try {
                Object val =
                        Modifier.isStatic(staticFps.getModifiers())
                                ? staticFps.get(null)
                                : staticFps.get(mc);
                if (val instanceof Number) {
                    return ((Number) val).intValue();
                }
            } catch (Throwable ignored) {
            }
        }
        return 0;
    }

    private static void writeTelemetryFile(Object mc, double elapsedSecs) {
        try {
            File baseDir = resolveGameDirectory(mc);
            Path outPath = baseDir.toPath().resolve("oneclient_diag_telemetry.json");

            Double avgFps = null;
            Double onePercentLow = null;
            Double zeroPointOnePercentLow = null;
            Double frameTimeP95Ms = null;
            Double frameTimeP99Ms = null;
            Long stutter33ms = null;
            Long stutter50ms = null;
            if (frameSampleCount >= 10) {
                double totalSampleNs = 0.0;
                long s33 = 0L;
                long s50 = 0L;
                for (int i = 0; i < frameSampleCount; i++) {
                    long delta = frameTimesNs[i];
                    totalSampleNs += delta;
                    if (delta > 33_333_333L) {
                        s33++;
                        if (delta > 50_000_000L) {
                            s50++;
                        }
                    }
                }
                stutter33ms = Long.valueOf(s33);
                stutter50ms = Long.valueOf(s50);
                if (totalSampleNs > 0.0) {
                    avgFps = frameSampleCount / (totalSampleNs / 1_000_000_000.0);
                    long[] sorted = Arrays.copyOf(frameTimesNs, frameSampleCount);
                    Arrays.sort(sorted);
                    onePercentLow =
                            computeTimeWeightedTailLowFps(
                                    sorted, frameSampleCount, totalSampleNs, 0.01);
                    zeroPointOnePercentLow =
                            computeTimeWeightedTailLowFps(
                                    sorted, frameSampleCount, totalSampleNs, 0.001);
                    if (onePercentLow != null && zeroPointOnePercentLow != null) {
                        zeroPointOnePercentLow =
                                Double.valueOf(
                                        Math.min(
                                                onePercentLow.doubleValue(),
                                                zeroPointOnePercentLow.doubleValue()));
                    }
                    frameTimeP95Ms = computePercentileFrameTimeMs(sorted, frameSampleCount, 0.95);
                    frameTimeP99Ms = computePercentileFrameTimeMs(sorted, frameSampleCount, 0.99);
                }
            } else if (captureFrameCount > 0 && elapsedSecs > 0.5) {
                avgFps = captureFrameCount / elapsedSecs;
            } else {
                int reportedFps = resolveReportedFps(mc);
                if (reportedFps > 0) {
                    avgFps = (double) reportedFps;
                }
            }

            Double msptAvg = msptCount > 0 ? (msptSum / msptCount) : null;
            Double gcMax = Double.valueOf(maxGcTickDeltaMs);
            Long peakHeapMb =
                    peakHeapBytes > 0 ? Long.valueOf(peakHeapBytes / (1024L * 1024L)) : null;
            List<String> f3Lines = captureF3DebugLines(mc, avgFps, msptAvg);

            StringBuilder sb = new StringBuilder();
            sb.append("{\n");
            sb.append("  \"pass_id\": \"").append(escapeJson(passId)).append("\",\n");
            sb.append("  \"frames_sampled\": ").append(captureFrameCount).append(",\n");
            sb.append("  \"avg_fps\": ").append(fmtOpt(avgFps)).append(",\n");
            sb.append("  \"one_percent_low_fps\": ").append(fmtOpt(onePercentLow)).append(",\n");
            sb.append("  \"zero_point_one_percent_low_fps\": ")
                    .append(fmtOpt(zeroPointOnePercentLow))
                    .append(",\n");
            sb.append("  \"frame_time_p95_ms\": ").append(fmtOpt(frameTimeP95Ms)).append(",\n");
            sb.append("  \"frame_time_p99_ms\": ").append(fmtOpt(frameTimeP99Ms)).append(",\n");
            sb.append("  \"stutter_count_33ms\": ")
                    .append(stutter33ms == null ? "null" : stutter33ms)
                    .append(",\n");
            sb.append("  \"stutter_count_50ms\": ")
                    .append(stutter50ms == null ? "null" : stutter50ms)
                    .append(",\n");
            sb.append("  \"mspt_avg\": ").append(fmtOpt(msptAvg)).append(",\n");
            sb.append("  \"gc_pause_ms_max\": ").append(fmtOpt(gcMax)).append(",\n");
            sb.append("  \"peak_heap_mb\": ")
                    .append(peakHeapMb == null ? "null" : peakHeapMb)
                    .append(",\n");
            sb.append("  \"f3_debug_lines\": [\n");
            for (int i = 0; i < f3Lines.size(); i++) {
                sb.append("    \"").append(escapeJson(f3Lines.get(i))).append("\"");
                if (i + 1 < f3Lines.size()) {
                    sb.append(",");
                }
                sb.append("\n");
            }
            sb.append("  ]\n");
            sb.append("}\n");

            Files.write(outPath, sb.toString().getBytes(StandardCharsets.UTF_8));
            diagInfo(
                    "[OneClient-Diag] Wrote telemetry to "
                            + outPath
                            + " (avgFps="
                            + fmtOpt(avgFps)
                            + ", 1%Low="
                            + fmtOpt(onePercentLow)
                            + ", 0.1%Low="
                            + fmtOpt(zeroPointOnePercentLow)
                            + ", p95="
                            + fmtOpt(frameTimeP95Ms)
                            + "ms, p99="
                            + fmtOpt(frameTimeP99Ms)
                            + "ms, stutters33="
                            + stutter33ms
                            + ", stutters50="
                            + stutter50ms
                            + ", mspt="
                            + fmtOpt(msptAvg)
                            + ", f3Lines="
                            + f3Lines.size()
                            + ")");
        } catch (Throwable err) {
            diagErr("[OneClient-Diag] Failed to write telemetry file: " + err);
        }
    }

    public static Double computeTimeWeightedOnePercentLowFps(long[] samples, int count) {
        return computeTimeWeightedTailLowFps(samples, count, 0.01);
    }

    public static Double computeTimeWeightedZeroPointOnePercentLowFps(long[] samples, int count) {
        return computeTimeWeightedTailLowFps(samples, count, 0.001);
    }

    private static Double computeTimeWeightedTailLowFps(
            long[] samples, int count, double tailFraction) {
        if (samples == null || count < 10 || count > samples.length) {
            return null;
        }
        double totalSampleNs = 0.0;
        for (int i = 0; i < count; i++) {
            if (samples[i] > 0L) {
                totalSampleNs += samples[i];
            }
        }
        if (totalSampleNs <= 0.0) {
            return null;
        }
        long[] sorted = Arrays.copyOf(samples, count);
        Arrays.sort(sorted);
        return computeTimeWeightedTailLowFps(sorted, count, totalSampleNs, tailFraction);
    }

    private static Double computeTimeWeightedTailLowFps(
            long[] sortedAscNs, int count, double totalSampleNs, double tailFraction) {
        if (sortedAscNs == null || count < 10 || count > sortedAscNs.length || totalSampleNs <= 0.0) {
            return null;
        }
        double avgFps = count / (totalSampleNs / 1_000_000_000.0);
        double targetTailNs = totalSampleNs * tailFraction;
        if (targetTailNs <= 0.0) {
            return null;
        }
        double remainingNs = targetTailNs;
        double weightedFrames = 0.0;
        for (int i = count - 1; i >= 0 && remainingNs > 0.0; i--) {
            double d = (double) sortedAscNs[i];
            if (d <= 0.0) {
                continue;
            }
            if (d >= remainingNs) {
                weightedFrames += remainingNs / d;
                remainingNs = 0.0;
                break;
            }
            weightedFrames += 1.0;
            remainingNs -= d;
        }
        if (weightedFrames <= 0.0) {
            return null;
        }
        double lowFps = weightedFrames / (targetTailNs / 1_000_000_000.0);
        return Double.valueOf(Math.min(avgFps, lowFps));
    }

    private static Double computePercentileFrameTimeMs(
            long[] sortedAscNs, int count, double quantile) {
        if (sortedAscNs == null || count <= 0 || count > sortedAscNs.length) {
            return null;
        }
        int idx = Math.min(count - 1, Math.max(0, (int) Math.ceil(quantile * count) - 1));
        return Double.valueOf(sortedAscNs[idx] / 1_000_000.0);
    }

    private static void triggerCleanStop(Object mc) {
        if (stage == Stage.STOPPING) {
            return;
        }
        stage = Stage.STOPPING;
        diagInfo("[OneClient-Diag] Auto-closing Minecraft after pass=" + passId);

        Thread watchdog =
                new Thread(
                        () -> {
                            try {
                                Thread.sleep(15_000L);
                                diagInfo(
                                        "[OneClient-Diag] Forcing clean JVM exit after timeout.");
                                Runtime.getRuntime().halt(0);
                            } catch (InterruptedException ignored) {
                            }
                        },
                        "oneclient-diag-halt-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();

        if (hasDirectSnapshot) {
            pendingDirectStop = true;
            return;
        }

        if (mc != null) {
            Method stopMethod =
                    findZeroArgMethod(
                            mc.getClass(),
                            "scheduleStop",
                            "method_1592",
                            "stop",
                            "method_1490",
                            "m_12353564");
            if (stopMethod != null) {
                try {
                    stopMethod.invoke(mc);
                    return;
                } catch (Throwable ignored) {
                }
            }
        }
        System.exit(0);
    }

    private static void startHookVerificationWatchdog() {
        Thread verifier =
                new Thread(
                        () -> {
                            try {
                                Thread.sleep(5_000L);
                                if (stage == Stage.WAITING_FOR_WORLD && !autoJoinAttempted) {
                                    diagInfo(
                                            "[OneClient-Diag] Auto-join heartbeat (5s): "
                                                    + formatDiagnosticSnapshot(lastMcRef));
                                }

                                Thread.sleep(3_000L);
                                tryWatchdogScheduledAutoJoin();

                                Thread.sleep(4_000L);
                                if (stage == Stage.WAITING_FOR_WORLD && !autoJoinAttempted) {
                                    diagInfo(
                                            "[OneClient-Diag] Auto-join heartbeat (12s): "
                                                    + formatDiagnosticSnapshot(lastMcRef));
                                }

                                Thread.sleep(63_000L);
                                if (!tickHookConfirmed && stage == Stage.WAITING_FOR_WORLD) {
                                    diagInfo(
                                            "[OneClient-Diag] No client tick hook observed after 75s; activating fallback timer.");
                                    startLegacyTimingFallbackThread();
                                }
                            } catch (InterruptedException ignored) {
                            }
                        },
                        "oneclient-diag-hook-verifier");
        verifier.setDaemon(true);
        verifier.start();
    }

    private static void tryWatchdogScheduledAutoJoin() {
        try {
            Object mc = lastMcRef;
            if (stage != Stage.WAITING_FOR_WORLD
                    || autoJoinAttempted
                    || mc == null
                    || (clientTickCount > 1L && autoJoinWaitTicks >= 15)) {
                return;
            }
            if (autoJoinWorld == null || autoJoinWorld.isEmpty()) {
                reloadAutoJoinConfigLazily(mc);
            }
            if (autoJoinWorld == null || autoJoinWorld.isEmpty()) {
                return;
            }
            if (resolveSingleplayerServer(mc) != null) {
                return;
            }
            File worldDir = resolveMarkedBenchmarkWorldDir(mc, autoJoinWorld);
            if (!new File(worldDir, "level.dat").isFile()
                    || !new File(worldDir, BENCHMARK_WORLD_MARKER).isFile()) {
                diagErr(
                        "[OneClient-Diag] Watchdog auto-join (8s) skipped: marked world missing at "
                                + worldDir.getAbsolutePath());
                return;
            }
            if (hasDirectSnapshot && renderFrameCount > 0L) {
                autoJoinAttempted = true;
                diagInfo(
                        "[OneClient-Diag] Watchdog auto-join (8s) queuing direct Ornithe join for "
                                + autoJoinWorld
                                + " ("
                                + formatDiagnosticSnapshot(mc)
                                + ")");
                pendingDirectAutoJoinWorld = autoJoinWorld;
                return;
            }
            Method scheduleMethod =
                    findRunnableOneArgMethod(mc.getClass(), "m_78135006", "addScheduledTask");
            if (scheduleMethod == null) {
                diagErr(
                        "[OneClient-Diag] Watchdog auto-join (8s): addScheduledTask not found on "
                                + mc.getClass().getName());
                return;
            }
            Method launchMethod =
                    findLegacyLaunchIntegratedServerMethod(
                            mc.getClass(), "m_16362034", "launchIntegratedServer", "func_71371_a");
            if (launchMethod == null) {
                diagErr(
                        "[OneClient-Diag] Watchdog auto-join (8s): launchIntegratedServer not found on "
                                + mc.getClass().getName());
                return;
            }
            final String targetWorld = autoJoinWorld;
            final Object targetMc = mc;
            final Method targetLaunch = launchMethod;
            autoJoinAttempted = true;
            diagInfo(
                    "[OneClient-Diag] Watchdog auto-join (8s) scheduling Client-thread join for "
                            + targetWorld
                            + " ("
                            + formatDiagnosticSnapshot(mc)
                            + ")");
            scheduleMethod.invoke(
                    targetMc,
                    (Runnable)
                            () -> {
                                try {
                                    stopPolyPlusLobbyIfPresent(targetMc);
                                    targetLaunch.invoke(targetMc, targetWorld, targetWorld, null);
                                } catch (Throwable err) {
                                    diagErr(
                                            "[OneClient-Diag] Watchdog scheduled auto-join failed: "
                                                    + err);
                                }
                            });
        } catch (Throwable err) {
            diagErr("[OneClient-Diag] Watchdog auto-join error: " + err);
        }
    }

    private static synchronized void startLegacyTimingFallbackThread() {
        if (fallbackThreadStarted) {
            return;
        }
        fallbackThreadStarted = true;
        Thread t =
                new Thread(
                        () -> {
                            try {
                                Thread.sleep((long) (warmupSecs + durationSecs + 15) * 1000L);
                                if (tickHookConfirmed) {
                                    return;
                                }
                                System.out.println(
                                        "[OneClient-Diag] Fallback timer halting process.");
                                System.exit(0);
                            } catch (InterruptedException ignored) {
                            }
                        },
                        "oneclient-diag-legacy-timer");
        t.setDaemon(true);
        t.start();
    }

    private static int parsePositiveInt(String raw, int defaultVal) {
        if (raw == null || raw.trim().isEmpty()) {
            return defaultVal;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return parsed > 0 ? parsed : defaultVal;
        } catch (NumberFormatException ignored) {
            return defaultVal;
        }
    }

    private static String matchJsonString(String json, String key) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]*)\"");
        Matcher m = p.matcher(json);
        return m.find() ? m.group(1) : null;
    }

    private static Integer matchJsonInt(String json, String key) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(\\d+)");
        Matcher m = p.matcher(json);
        if (!m.find()) {
            return null;
        }
        try {
            return Integer.valueOf(Integer.parseInt(m.group(1)));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static List<String> captureF3DebugLines(
            Object mc, Double avgFps, Double msptAvg) {
        Set<String> collected = new LinkedHashSet<>();

        Supplier<List<String>> supplier = directF3LinesSupplier;
        if (supplier != null) {
            try {
                appendStringCollection(collected, supplier.get());
            } catch (Throwable err) {
                diagErr("[OneClient-Diag] Direct F3 supplier error: " + err);
            }
        }

        if (collected.isEmpty()) {
            try {
                Object overlay = resolveDebugOverlay(mc);
                if (overlay != null) {
                    // Attempt 1: MC 1.20 - 1.21.10 DebugScreenOverlay / DebugHud & 1.8.9 Ornithe list getters
                    appendStringCollection(
                            collected, invokeZeroArgAny(overlay, "getDebugInfo"));
                    appendStringCollection(
                            collected,
                            invokeZeroArgAny(
                                    overlay, "getGameInformation", "method_1835", "m_05947706"));
                    appendStringCollection(
                            collected,
                            invokeZeroArgAny(
                                    overlay, "getSystemInformation", "method_1839", "m_06346766"));

                    // Attempt 2: MC 1.21.11 (Intermediary) & MC 26.x (Unobfuscated) DebugScreenEntries
                    if (collected.isEmpty()) {
                        collectModernDebugEntries(mc, overlay, collected);
                    }
                }
            } catch (Throwable err) {
                System.err.println("[OneClient-Diag] F3 overlay capture fallback: " + err);
            }
        }

        // Guarantee key runtime F3 diagnostics if overlay extraction was minimal or stripped
        if (collected.size() < 4 && mc != null) {
            try {
                Field fpsStringField =
                        findAccessibleField(
                                mc.getClass(), "fpsString", "field_1730", "f_97146310");
                if (fpsStringField != null) {
                    Object val = fpsStringField.get(mc);
                    if (val instanceof String && !((String) val).trim().isEmpty()) {
                        collected.add((String) val);
                    }
                }
            } catch (Throwable ignored) {
            }
            if (avgFps != null) {
                collected.add(
                        String.format(
                                Locale.ROOT,
                                "Benchmark Avg FPS: %.1f (mc.getFps=%d)",
                                avgFps,
                                resolveReportedFps(mc)));
            }
            if (msptAvg != null) {
                collected.add(
                        String.format(
                                Locale.ROOT, "Integrated Server Avg MSPT: %.2f ms", msptAvg));
            }
            try {
                MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
                long usedMb = heap.getUsed() / (1024L * 1024L);
                long maxMb = heap.getMax() / (1024L * 1024L);
                collected.add(
                        "Java: "
                                + System.getProperty("java.version", "unknown")
                                + " ("
                                + System.getProperty("os.arch", "unknown")
                                + ") | Heap: "
                                + usedMb
                                + " / "
                                + maxMb
                                + " MiB");
            } catch (Throwable ignored) {
            }
        }

        List<String> out = new ArrayList<>();
        for (String line : collected) {
            if (line == null) {
                continue;
            }
            String clean = stripMcFormattingCodes(line).trim();
            if (!clean.isEmpty()) {
                out.add(clean);
                if (out.size() >= 80) {
                    break;
                }
            }
        }
        return out;
    }

    private static Object resolveDebugOverlay(Object mc) {
        if (mc == null) {
            return null;
        }
        Object direct = invokeZeroArgAny(mc, "getDebugOverlay", "method_53526");
        if (direct != null) {
            return direct;
        }
        Field f = findAccessibleField(mc.getClass(), "debugOverlay", "field_1703");
        if (f != null) {
            try {
                Object val = f.get(mc);
                if (val != null) {
                    return val;
                }
            } catch (Throwable ignored) {
            }
        }
        Field ingameGuiField = findAccessibleField(mc.getClass(), "f_28235293");
        if (ingameGuiField != null) {
            try {
                Object ingameGui = ingameGuiField.get(mc);
                if (ingameGui != null) {
                    Field dbgField = findAccessibleField(ingameGui.getClass(), "f_26183868");
                    if (dbgField != null) {
                        Object dbg = dbgField.get(ingameGui);
                        if (dbg != null) {
                            return dbg;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            for (Method m : mc.getClass().getMethods()) {
                if (m.getParameterCount() == 0
                        && (m.getReturnType().getName().contains("DebugScreenOverlay")
                                || m.getReturnType().getName().endsWith("class_340"))) {
                    try {
                        return m.invoke(mc);
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void collectModernDebugEntries(
            Object mc, Object overlay, Set<String> collected) {
        try {
            ClassLoader cl = mc.getClass().getClassLoader();
            Class<?> entriesClass;
            Class<?> displayerClass;
            Class<?> entryClass;
            boolean intermediary = false;
            try {
                entriesClass =
                        Class.forName(
                                "net.minecraft.client.gui.components.debug.DebugScreenEntries",
                                false,
                                cl);
                displayerClass =
                        Class.forName(
                                "net.minecraft.client.gui.components.debug.DebugScreenDisplayer",
                                false,
                                cl);
                entryClass =
                        Class.forName(
                                "net.minecraft.client.gui.components.debug.DebugScreenEntry",
                                false,
                                cl);
            } catch (ClassNotFoundException e) {
                entriesClass = Class.forName("net.minecraft.class_11631", false, cl);
                displayerClass = Class.forName("net.minecraft.class_11630", false, cl);
                entryClass = Class.forName("net.minecraft.class_11632", false, cl);
                intermediary = true;
            }

            Method allEntriesMethod =
                    findZeroArgMethod(entriesClass, "allEntries", "method_72761");
            if (allEntriesMethod == null) {
                return;
            }
            Object allEntriesObj = allEntriesMethod.invoke(null);
            if (!(allEntriesObj instanceof Map<?, ?>)) {
                return;
            }
            @SuppressWarnings("unchecked")
            Map<Object, Object> allEntries = (Map<Object, Object>) allEntriesObj;

            Object level = cachedLevelField != null ? cachedLevelField.get(mc) : null;
            Object clientChunk = invokeZeroArgAny(overlay, "getClientChunk", "method_1834");
            Object serverChunk = invokeZeroArgAny(overlay, "getServerChunk", "method_1836");

            final List<String> priorityLines = new ArrayList<>();
            final List<String> regularLines = new ArrayList<>();
            final List<String> groupLines = new ArrayList<>();

            Object displayerProxy =
                    Proxy.newProxyInstance(
                            cl,
                            new Class<?>[] {displayerClass},
                            (proxy, method, args) -> {
                                String name = method.getName();
                                if (args != null) {
                                    if (args.length == 1 && args[0] instanceof String) {
                                        if ("addPriorityLine".equals(name)
                                                || "method_72745".equals(name)) {
                                            priorityLines.add((String) args[0]);
                                        } else {
                                            regularLines.add((String) args[0]);
                                        }
                                    } else if (args.length == 2) {
                                        if (args[1] instanceof String) {
                                            groupLines.add((String) args[1]);
                                        } else if (args[1] instanceof Collection<?>) {
                                            for (Object item : (Collection<?>) args[1]) {
                                                if (item instanceof String) {
                                                    groupLines.add((String) item);
                                                }
                                            }
                                        }
                                    }
                                }
                                return null;
                            });

            Method displayMethod = null;
            String expectedDisplay = intermediary ? "method_72751" : "display";
            for (Method m : entryClass.getMethods()) {
                if (m.getParameterCount() == 4
                        && (expectedDisplay.equals(m.getName())
                                || "display".equals(m.getName())
                                || "method_72751".equals(m.getName()))) {
                    displayMethod = m;
                    break;
                }
            }
            if (displayMethod == null) {
                return;
            }

            List<Object> orderedEntries = new ArrayList<>();
            try {
                Field debugEntriesField =
                        findAccessibleField(mc.getClass(), "debugEntries", "field_61504");
                if (debugEntriesField != null) {
                    Object entryList = debugEntriesField.get(mc);
                    Object enabledIds =
                            invokeZeroArgAny(entryList, "getCurrentlyEnabled", "method_72771");
                    if (enabledIds instanceof Collection<?>) {
                        for (Object id : (Collection<?>) enabledIds) {
                            Object entry = allEntries.get(id);
                            if (entry != null) {
                                orderedEntries.add(entry);
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            if (orderedEntries.isEmpty()) {
                orderedEntries.addAll(allEntries.values());
            }

            for (Object entry : orderedEntries) {
                try {
                    displayMethod.invoke(entry, displayerProxy, level, clientChunk, serverChunk);
                } catch (Throwable ignored) {
                }
            }

            collected.addAll(priorityLines);
            collected.addAll(regularLines);
            collected.addAll(groupLines);
        } catch (Throwable ignored) {
        }
    }

    private static Object invokeZeroArgAny(Object target, String... methodNames) {
        if (target == null) {
            return null;
        }
        Method m = findZeroArgMethod(target.getClass(), methodNames);
        if (m == null) {
            return null;
        }
        try {
            return m.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findZeroArgMethod(Class<?> startCls, String... methodNames) {
        for (String methodName : methodNames) {
            Class<?> cls = startCls;
            while (cls != null) {
                try {
                    Method m = cls.getDeclaredMethod(methodName);
                    m.setAccessible(true);
                    return m;
                } catch (NoSuchMethodException ignored) {
                    cls = cls.getSuperclass();
                } catch (Throwable ignored) {
                    break;
                }
            }
            try {
                Method pub = startCls.getMethod(methodName);
                pub.setAccessible(true);
                return pub;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Method findOneArgMethod(Class<?> startCls, String... methodNames) {
        for (String methodName : methodNames) {
            Class<?> cls = startCls;
            while (cls != null) {
                try {
                    for (Method m : cls.getDeclaredMethods()) {
                        if (methodName.equals(m.getName()) && m.getParameterCount() == 1) {
                            try {
                                m.setAccessible(true);
                                return m;
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
                cls = cls.getSuperclass();
            }
        }
        return null;
    }

    private static Method findCommandMethod(
            Class<?> startCls, Object sourceStack, String... methodNames) {
        for (String methodName : methodNames) {
            Class<?> cls = startCls;
            while (cls != null) {
                try {
                    for (Method m : cls.getDeclaredMethods()) {
                        Class<?>[] pts = m.getParameterTypes();
                        if (methodName.equals(m.getName())
                                && pts.length == 2
                                && pts[0].isInstance(sourceStack)
                                && pts[1] == String.class) {
                            try {
                                m.setAccessible(true);
                                return m;
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
                cls = cls.getSuperclass();
            }
            try {
                for (Method m : startCls.getMethods()) {
                    Class<?>[] pts = m.getParameterTypes();
                    if (methodName.equals(m.getName())
                            && pts.length == 2
                            && pts[0].isInstance(sourceStack)
                            && pts[1] == String.class) {
                        try {
                            m.setAccessible(true);
                            return m;
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Field findAccessibleField(Class<?> cls, String... names) {
        for (String name : names) {
            try {
                Field pub = cls.getField(name);
                pub.setAccessible(true);
                return pub;
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable ignored) {
            }
            Class<?> cur = cls;
            while (cur != null) {
                try {
                    Field f = cur.getDeclaredField(name);
                    f.setAccessible(true);
                    return f;
                } catch (NoSuchFieldException ignored) {
                    cur = cur.getSuperclass();
                } catch (Throwable ignored) {
                    break;
                }
            }
        }
        return null;
    }

    private static void appendStringCollection(Set<String> target, Object maybeCollection) {
        if (!(maybeCollection instanceof Collection<?>)) {
            return;
        }
        for (Object item : (Collection<?>) maybeCollection) {
            if (item instanceof String) {
                target.add((String) item);
            }
        }
    }

    private static String stripMcFormattingCodes(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\u00A7' && i + 1 < s.length()) {
                i++;
                continue;
            }
            out.append(ch);
        }
        return out.toString();
    }

    private static String fmtOpt(Double val) {
        return val == null ? "null" : String.format(Locale.ROOT, "%.2f", val);
    }

    private static long getLatestLogSize(Object mc) {
        try {
            File baseDir = resolveGameDirectory(mc);
            Path logPath = baseDir.toPath().resolve("logs").resolve("latest.log");
            if (Files.isRegularFile(logPath)) {
                return Files.size(logPath);
            }
        } catch (Throwable ignored) {
        }
        return 0L;
    }

    private static boolean hasNewSparkUploadUrl(Object mc, long offset) {
        try {
            File baseDir = resolveGameDirectory(mc);
            Path logPath = baseDir.toPath().resolve("logs").resolve("latest.log");
            if (!Files.isRegularFile(logPath)) {
                return false;
            }
            long len = Files.size(logPath);
            if (len <= 0L) {
                return false;
            }
            long start = (offset >= 0L && offset <= len) ? offset : Math.max(0L, len - 65_536L);
            int toRead = (int) Math.min(262_144L, len - start);
            if (toRead <= 0) {
                return false;
            }
            byte[] buf = new byte[toRead];
            try (RandomAccessFile raf = new RandomAccessFile(logPath.toFile(), "r")) {
                raf.seek(start);
                raf.readFully(buf);
            }
            String chunk = new String(buf, StandardCharsets.UTF_8);
            return chunk.contains("https://spark.lucko.me/");
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String escapeJson(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\':
                    sb.append("\\\\");
                    break;
                case '"':
                    sb.append("\\\"");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        return sb.toString();
    }

    // -------------------------------------------------------------------------
    // Recorded benchmark command handler, recorder, and replay engine
    // -------------------------------------------------------------------------

    /**
     * Intercepts client-side {@code /diag ...} commands during recording mode.
     *
     * @return {@code true} when the command was handled locally and should not be sent to the
     *     server.
     */
    public static boolean handleClientCommand(Object listener, String rawCommand) {
        if (!isActive() || !isRecordMode() || rawCommand == null) {
            return false;
        }
        String trimmed = rawCommand.trim();
        if (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1).trim();
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (!lower.equals("diag") && !lower.startsWith("diag ")) {
            return false;
        }

        Object mc = lastMcRef;
        if (mc == null) {
            ClassLoader cl =
                    listener != null
                            ? listener.getClass().getClassLoader()
                            : BenchRuntime.class.getClassLoader();
            mc = resolveMinecraftSingleton(cl);
        }
        if (mc == null) {
            return true;
        }
        ensureMcReflectionInitialized(mc);

        if (resolveSingleplayerServer(mc) == null) {
            sendLocalChatMessage(
                    mc, "[OneClient-Diag] Recording only works in singleplayer worlds.");
            return true;
        }

        String rest = trimmed.length() > 4 ? trimmed.substring(4).trim() : "";
        String sub = "";
        String arg = "";
        int sp = rest.indexOf(' ');
        if (sp >= 0) {
            sub = rest.substring(0, sp).trim().toLowerCase(Locale.ROOT);
            arg = rest.substring(sp + 1).trim();
        } else {
            sub = rest.toLowerCase(Locale.ROOT);
        }

        if ("rec".equals(sub) || "record".equals(sub) || "start".equals(sub)) {
            String folder = resolveActiveWorldFolder(mc);
            if (folder == null || folder.trim().isEmpty()) {
                sendLocalChatMessage(
                        mc, "[OneClient-Diag] Could not determine the active world folder.");
                return true;
            }
            recordedTicks.clear();
            pendingHeadPressedKeys.clear();
            lastRecordedClickCounts.clear();
            recordedModifiedChunks.clear();
            Arrays.fill(recordedHotbarSlotItems, null);
            hotbarSnapshotInitialized = false;
            screenDirtyForHotbarSync = false;
            lastRecordedAttackAnim = 0.0f;
            recordingWorldFolder = folder.trim();
            recordingName = !arg.isEmpty() ? arg : recordingWorldFolder;
            recordingStartDayTime = readLevelDayTime(mc);
            recordingStartWeather = readLevelWeather(mc);
            initialSnapshotReady = snapshotInitialWorldForRecording(mc, recordingWorldFolder);
            recordingActive = true;
            sendLocalChatMessage(
                    mc,
                    "[OneClient-Diag] Recording started for '"
                            + recordingName
                            + (initialSnapshotReady
                                    ? "' (initial world snapshot saved)."
                                    : "' (warning: initial snapshot failed; will use end state).")
                            + " Move around, attack/mine, switch F5/slots, zoom, open GUIs, etc. Run /diag save or exit the world to save.");
            diagInfo(
                    "[OneClient-Diag] Started recording scenario='"
                            + recordingName
                            + "' world='"
                            + recordingWorldFolder
                            + "' initialSnapshot="
                            + initialSnapshotReady
                            + " dayTime="
                            + recordingStartDayTime
                            + " weather="
                            + recordingStartWeather);
            return true;
        }

        if ("save".equals(sub) || "stop".equals(sub)) {
            if (recordedTicks.isEmpty()) {
                recordingActive = false;
                sendLocalChatMessage(
                        mc,
                        "[OneClient-Diag] Nothing recorded yet. Run /diag rec [name] first.");
                return true;
            }
            if (!arg.isEmpty()) {
                recordingName = arg;
            }
            recordingActive = false;
            boolean ok = saveRecordedScenarioToStaging(mc);
            if (ok) {
                int secs = Math.max(1, (recordedTicks.size() + 19) / 20);
                sendLocalChatMessage(
                        mc,
                        "[OneClient-Diag] Saved '"
                                + recordingName
                                + "' ("
                                + recordedTicks.size()
                                + " ticks, ~"
                                + secs
                                + "s). Close Minecraft to import it into OneLauncher.");
            } else {
                sendLocalChatMessage(
                        mc, "[OneClient-Diag] Failed to write recording staging file; check logs.");
            }
            return true;
        }

        if ("cancel".equals(sub)) {
            recordingActive = false;
            recordedTicks.clear();
            sendLocalChatMessage(mc, "[OneClient-Diag] Recording cancelled.");
            return true;
        }

        if ("status".equals(sub)) {
            if (recordingActive) {
                int secs = (recordedTicks.size() + 19) / 20;
                sendLocalChatMessage(
                        mc,
                        "[OneClient-Diag] Recording '"
                                + recordingName
                                + "' ("
                                + recordedTicks.size()
                                + " ticks, ~"
                                + secs
                                + "s). Run /diag save or exit world to save.");
            } else if (!recordedTicks.isEmpty()) {
                sendLocalChatMessage(
                        mc,
                        "[OneClient-Diag] Last recording '"
                                + recordingName
                                + "' has "
                                + recordedTicks.size()
                                + " ticks saved.");
            } else {
                sendLocalChatMessage(
                        mc,
                        "[OneClient-Diag] Idle. Commands: /diag rec [name] | /diag save [name] | /diag cancel | /diag status");
            }
            return true;
        }

        sendLocalChatMessage(
                mc,
                "[OneClient-Diag] Usage: /diag rec [name] | /diag save [name] | /diag cancel | /diag status");
        return true;
    }

    private static void handleRecordModeTick(Object mc) {
        boolean inWorld = isWorldAndPlayerReady(mc);
        if (inWorld) {
            wasInWorldDuringRecord = true;
            if (recordingActive) {
                if (resolveSingleplayerServer(mc) == null) {
                    recordingActive = false;
                    return;
                }
                TickFrame frame = captureCurrentTickFrame(mc, recordedTicks.size());
                if (frame != null) {
                    recordedTicks.add(frame);
                }
                if (recordedTicks.size() >= MAX_RECORDING_TICKS) {
                    recordingActive = false;
                    if (saveRecordedScenarioToStaging(mc)) {
                        sendLocalChatMessage(
                                mc,
                                "[OneClient-Diag] Reached 5-minute limit and auto-saved '"
                                        + recordingName
                                        + "'. Close Minecraft to import it.");
                    }
                }
            }
        } else {
            if (wasInWorldDuringRecord && recordingActive && !recordedTicks.isEmpty()) {
                recordingActive = false;
                boolean ok = saveRecordedScenarioToStaging(mc);
                System.out.println(
                        "[OneClient-Diag] Auto-saved recording on world exit: ok="
                                + ok
                                + " name='"
                                + recordingName
                                + "' ticks="
                                + recordedTicks.size());
            }
            wasInWorldDuringRecord = false;
        }
    }

    private static void ensurePlayerReflectionInitialized(Object player, Object options) {
        if (player != null) {
            Class<?> cls = player.getClass();
            if (cachedPlayerClass != cls) {
                synchronized (BenchRuntime.class) {
                    if (cachedPlayerClass != cls) {
                        cachedGetXMethod = findZeroArgMethod(cls, "getX", "method_23317");
                        cachedGetYMethod = findZeroArgMethod(cls, "getY", "method_23318");
                        cachedGetZMethod = findZeroArgMethod(cls, "getZ", "method_23321");
                        cachedGetYRotMethod = findZeroArgMethod(cls, "getYRot", "method_36454");
                        cachedGetXRotMethod = findZeroArgMethod(cls, "getXRot", "method_36455");
                        cachedSetPosMethod =
                                findThreeDoubleArgMethod(cls, "setPos", "method_5814");
                        cachedSetDeltaMovementMethod =
                                findThreeDoubleArgMethod(
                                        cls, "setDeltaMovement", "method_18800");
                        cachedSetYRotMethod = findFloatArgMethod(cls, "setYRot", "method_36456");
                        cachedSetXRotMethod = findFloatArgMethod(cls, "setXRot", "method_36457");
                        cachedSetYHeadRotMethod =
                                findFloatArgMethod(cls, "setYHeadRot", "method_5847");
                        cachedYRotOField = findAccessibleField(cls, "yRotO", "field_5982");
                        cachedXRotOField = findAccessibleField(cls, "xRotO", "field_6004");
                        cachedYHeadRotOField =
                                findAccessibleField(cls, "yHeadRotO", "field_6259");
                        cachedYBodyRotField = findAccessibleField(cls, "yBodyRot", "field_6283");
                        cachedYBodyRotOField =
                                findAccessibleField(cls, "yBodyRotO", "field_6220");
                        cachedXOField = findAccessibleField(cls, "xo", "field_6014");
                        cachedYOField = findAccessibleField(cls, "yo", "field_6036");
                        cachedZOField = findAccessibleField(cls, "zo", "field_5969");
                        cachedIsSprintingMethod =
                                findZeroArgMethod(cls, "isSprinting", "method_5624");
                        cachedSetSprintingMethod =
                                findBooleanArgMethod(cls, "setSprinting", "method_5728");
                        cachedIsShiftKeyDownMethod =
                                findZeroArgMethod(cls, "isShiftKeyDown", "method_5715");
                        cachedSetShiftKeyDownMethod =
                                findBooleanArgMethod(cls, "setShiftKeyDown", "method_5660");
                        cachedCalculateEntityAnimationMethod =
                                findBooleanArgMethod(
                                        cls, "calculateEntityAnimation", "method_29242");
                        cachedSwingingField = findAccessibleField(cls, "swinging", "field_6252");
                        cachedSwingTimeField = findAccessibleField(cls, "swingTime", "field_6279");
                        cachedAttackAnimField =
                                findAccessibleField(cls, "attackAnim", "field_6251");
                        cachedSwingMethod = findOneArgMethod(cls, "swing", "method_6104");
                        if (cachedSwingMethod != null) {
                            Class<?> handType = cachedSwingMethod.getParameterTypes()[0];
                            if (handType.isEnum()) {
                                Object[] constants = handType.getEnumConstants();
                                if (constants != null && constants.length > 0) {
                                    cachedMainHandEnum = constants[0];
                                }
                            }
                        }
                        cachedGetInventoryMethod =
                                findZeroArgMethod(cls, "getInventory", "method_31548");
                        cachedInventoryField =
                                findAccessibleField(cls, "inventory", "field_7514");
                        cachedPlayerClass = cls;
                    }
                }
            }
        }

        if (options != null && cachedGetCameraTypeMethod == null) {
            Class<?> optCls = options.getClass();
            cachedHideGuiField = findAccessibleField(optCls, "hideGui", "field_1842");
            cachedKeyMappingsField = findAccessibleField(optCls, "keyMappings", "field_1839");
            cachedGetCameraTypeMethod = findZeroArgMethod(optCls, "getCameraType", "method_31044");
            cachedSetCameraTypeMethod = findOneArgMethod(optCls, "setCameraType", "method_31043");
            if (cachedSetCameraTypeMethod != null) {
                Class<?> camType = cachedSetCameraTypeMethod.getParameterTypes()[0];
                if (camType.isEnum()) {
                    cachedCameraTypeValues = camType.getEnumConstants();
                }
            }
        }
    }

    private static TickFrame captureCurrentTickFrame(Object mc, int tickIdx) {
        try {
            Object player = cachedPlayerField != null ? cachedPlayerField.get(mc) : null;
            Object options = cachedOptionsField != null ? cachedOptionsField.get(mc) : null;
            if (player == null) {
                return null;
            }
            ensurePlayerReflectionInitialized(player, options);

            double x = invokeDoubleZeroArg(player, cachedGetXMethod, 0.0);
            double y = invokeDoubleZeroArg(player, cachedGetYMethod, 0.0);
            double z = invokeDoubleZeroArg(player, cachedGetZMethod, 0.0);
            float yaw = invokeFloatZeroArg(player, cachedGetYRotMethod, 0.0f);
            float pitch = invokeFloatZeroArg(player, cachedGetXRotMethod, 0.0f);

            int perspective = 0;
            if (options != null && cachedGetCameraTypeMethod != null) {
                Object cam = cachedGetCameraTypeMethod.invoke(options);
                if (cam instanceof Enum<?>) {
                    perspective = ((Enum<?>) cam).ordinal();
                }
            }

            int flags = 0;
            if (invokeBooleanZeroArg(player, cachedIsSprintingMethod)) {
                flags |= TICK_FLAG_SPRINT;
            }
            if (invokeBooleanZeroArg(player, cachedIsShiftKeyDownMethod)) {
                flags |= TICK_FLAG_SNEAK;
            }

            boolean swingTriggered = false;
            if (cachedSwingingField != null && cachedSwingTimeField != null) {
                boolean swinging = cachedSwingingField.getBoolean(player);
                int swingTime = cachedSwingTimeField.getInt(player);
                if (swinging && swingTime <= 1) {
                    swingTriggered = true;
                }
            } else if (cachedAttackAnimField != null) {
                float anim = cachedAttackAnimField.getFloat(player);
                if (anim > 0.0f && (lastRecordedAttackAnim <= 0.0f || anim < lastRecordedAttackAnim)) {
                    swingTriggered = true;
                }
                lastRecordedAttackAnim = anim;
            }
            if (swingTriggered) {
                flags |= TICK_FLAG_SWING;
            }

            if (options != null && cachedHideGuiField != null && cachedHideGuiField.getBoolean(options)) {
                flags |= TICK_FLAG_HUD_HIDDEN;
            }
            boolean screenOpen = isNonPauseGameplayScreenOpen(mc);
            if (screenOpen) {
                flags |= TICK_FLAG_SCREEN_OPEN;
                screenDirtyForHotbarSync = true;
            }

            int hotbar = readSelectedHotbarSlot(player);
            List<String> slotItems = Collections.emptyList();
            if (!hotbarSnapshotInitialized) {
                for (int s = 0; s < 9; s++) {
                    recordedHotbarSlotItems[s] = readHotbarSlotItemId(mc, player, s);
                }
                hotbarSnapshotInitialized = true;
            } else if (screenOpen || screenDirtyForHotbarSync) {
                List<String> updates = null;
                for (int s = 0; s < 9; s++) {
                    String curId = readHotbarSlotItemId(mc, player, s);
                    if (curId != null && !curId.equals(recordedHotbarSlotItems[s])) {
                        recordedHotbarSlotItems[s] = curId;
                        if (updates == null) {
                            updates = new ArrayList<>();
                        }
                        updates.add(s + "=" + curId);
                    }
                }
                if (updates != null) {
                    slotItems = updates;
                }
                if (!screenOpen) {
                    screenDirtyForHotbarSync = false;
                }
            }

            List<String> keys =
                    pendingHeadPressedKeys.isEmpty()
                            ? Collections.emptyList()
                            : new ArrayList<>(pendingHeadPressedKeys);
            pendingHeadPressedKeys.clear();
            if (swingTriggered || keys.contains("key.attack") || keys.contains("key.use")) {
                int cx = ((int) Math.floor(x)) >> 4;
                int cz = ((int) Math.floor(z)) >> 4;
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        long packed = (((long) (cx + dx)) << 32) | ((cz + dz) & 0xFFFFFFFFL);
                        recordedModifiedChunks.add(packed);
                    }
                }
            }
            return new TickFrame(
                    tickIdx, x, y, z, yaw, pitch, perspective, flags, hotbar, keys, slotItems);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void applyReplayTick(
            Object mc, TickFrame prev, TickFrame curr, boolean applyActions) {
        if (mc == null || curr == null) {
            return;
        }
        if (prev == null) {
            prev = curr;
        }
        try {
            Object player = cachedPlayerField != null ? cachedPlayerField.get(mc) : null;
            Object options = cachedOptionsField != null ? cachedOptionsField.get(mc) : null;
            if (player == null) {
                return;
            }
            ensurePlayerReflectionInitialized(player, options);

            double dx = curr.x - prev.x;
            double dy = curr.y - prev.y;
            double dz = curr.z - prev.z;
            boolean teleportJump = (dx * dx + dy * dy + dz * dz) > 64.0;
            double ox = teleportJump ? curr.x : prev.x;
            double oy = teleportJump ? curr.y : prev.y;
            double oz = teleportJump ? curr.z : prev.z;

            float smoothYRotO = curr.yaw - wrapDegrees(curr.yaw - prev.yaw);
            float smoothXRotO = prev.pitch;

            if (cachedSetPosMethod != null) {
                cachedSetPosMethod.invoke(player, curr.x, curr.y, curr.z);
            }
            if (cachedSetDeltaMovementMethod != null) {
                cachedSetDeltaMovementMethod.invoke(player, 0.0, 0.0, 0.0);
            }
            if (cachedSetYRotMethod != null) {
                cachedSetYRotMethod.invoke(player, curr.yaw);
            }
            if (cachedSetXRotMethod != null) {
                cachedSetXRotMethod.invoke(player, curr.pitch);
            }
            if (cachedSetYHeadRotMethod != null) {
                cachedSetYHeadRotMethod.invoke(player, curr.yaw);
            }
            if (cachedXOField != null) {
                cachedXOField.setDouble(player, ox);
            }
            if (cachedYOField != null) {
                cachedYOField.setDouble(player, oy);
            }
            if (cachedZOField != null) {
                cachedZOField.setDouble(player, oz);
            }
            if (cachedYRotOField != null) {
                cachedYRotOField.setFloat(player, smoothYRotO);
            }
            if (cachedXRotOField != null) {
                cachedXRotOField.setFloat(player, smoothXRotO);
            }
            if (cachedYHeadRotOField != null) {
                cachedYHeadRotOField.setFloat(player, smoothYRotO);
            }
            if (cachedYBodyRotField != null) {
                cachedYBodyRotField.setFloat(player, curr.yaw);
            }
            if (cachedYBodyRotOField != null) {
                cachedYBodyRotOField.setFloat(player, smoothYRotO);
            }

            if (options != null) {
                if (cachedSetCameraTypeMethod != null
                        && cachedCameraTypeValues != null
                        && curr.perspective >= 0
                        && curr.perspective < cachedCameraTypeValues.length) {
                    cachedSetCameraTypeMethod.invoke(
                            options, cachedCameraTypeValues[curr.perspective]);
                }
                if (cachedHideGuiField != null) {
                    cachedHideGuiField.setBoolean(
                            options, (curr.flags & TICK_FLAG_HUD_HIDDEN) != 0);
                }
            }

            writeSelectedHotbarSlot(player, curr.hotbar);

            if (applyActions) {
                if (!teleportJump && cachedCalculateEntityAnimationMethod != null) {
                    cachedCalculateEntityAnimationMethod.invoke(player, Boolean.FALSE);
                }
                if (cachedSetSprintingMethod != null) {
                    cachedSetSprintingMethod.invoke(
                            player, Boolean.valueOf((curr.flags & TICK_FLAG_SPRINT) != 0));
                }
                if (cachedSetShiftKeyDownMethod != null) {
                    cachedSetShiftKeyDownMethod.invoke(
                            player, Boolean.valueOf((curr.flags & TICK_FLAG_SNEAK) != 0));
                }
                // Legacy recordings without KeyMapping data still fall back to visual swing.
                if ((curr.flags & TICK_FLAG_SWING) != 0
                        && !curr.keys.contains("key.attack")
                        && cachedSwingMethod != null
                        && cachedMainHandEnum != null) {
                    cachedSwingMethod.invoke(player, cachedMainHandEnum);
                }
                if (!curr.slotItems.isEmpty()) {
                    for (String entry : curr.slotItems) {
                        int eq = entry.indexOf('=');
                        if (eq <= 0 || eq + 1 >= entry.length()) {
                            continue;
                        }
                        try {
                            int slot = Integer.parseInt(entry.substring(0, eq));
                            String itemId = entry.substring(eq + 1).trim();
                            if (slot >= 0 && slot <= 8 && !itemId.isEmpty()) {
                                dispatchServerCommand(
                                        mc,
                                        "item replace entity @p hotbar."
                                                + slot
                                                + " with "
                                                + itemId);
                            }
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean isNonPauseGameplayScreenOpen(Object mc) {
        Object screen = getCurrentScreen(mc);
        if (screen == null) {
            return false;
        }
        String simple = screen.getClass().getSimpleName();
        return !"PauseScreen".equals(simple)
                && !"class_433".equals(simple)
                && !"C_55401126".equals(simple)
                && !"ChatScreen".equals(simple)
                && !"class_408".equals(simple);
    }

    private static Method findSetScreenMethod(Class<?> mcClass) {
        String[] names = {"setScreen", "method_1507", "m_52715402"};
        for (String name : names) {
            Class<?> cls = mcClass;
            while (cls != null) {
                try {
                    for (Method m : cls.getDeclaredMethods()) {
                        if (name.equals(m.getName()) && m.getParameterCount() == 1) {
                            String pName = m.getParameterTypes()[0].getName();
                            if (pName.contains("Screen")
                                    || pName.contains("class_437")
                                    || pName.contains("C_60530270")) {
                                try {
                                    m.setAccessible(true);
                                    return m;
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
                cls = cls.getSuperclass();
            }
        }
        return findOneArgMethod(mcClass, "setScreen", "method_1507", "m_52715402");
    }

    private static void closeCurrentScreen(Object mc) {
        if (mc == null) {
            return;
        }
        try {
            // Call screen.onClose() first so AbstractContainerScreen invokes
            // player.closeContainer() and sends ServerboundContainerClosePacket (closing
            // chest/barrel lid animations cleanly on the integrated server).
            Object screen = getCurrentScreen(mc);
            if (screen != null) {
                Method onClose = findZeroArgMethod(screen.getClass(), "onClose", "method_25419");
                if (onClose != null) {
                    try {
                        onClose.invoke(screen);
                        if (getCurrentScreen(mc) == null) {
                            return;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (cachedGuiField != null) {
                Object gui = cachedGuiField.get(mc);
                if (gui != null) {
                    if (cachedGuiSetScreenMethod == null) {
                        cachedGuiSetScreenMethod = findOneArgMethod(gui.getClass(), "setScreen");
                    }
                    if (cachedGuiSetScreenMethod != null) {
                        cachedGuiSetScreenMethod.invoke(gui, new Object[] {null});
                        return;
                    }
                }
            }
            if (cachedDirectSetScreenMethod != null) {
                cachedDirectSetScreenMethod.invoke(mc, new Object[] {null});
                return;
            }
            if (!screenCloseErrorLogged) {
                screenCloseErrorLogged = true;
                diagErr("[OneClient-Diag] closeCurrentScreen: setScreen method not resolved.");
            }
        } catch (Throwable err) {
            if (!screenCloseErrorLogged) {
                screenCloseErrorLogged = true;
                diagErr("[OneClient-Diag] closeCurrentScreen failed: " + err);
            }
        }
    }

    private static String readHotbarSlotItemId(Object mc, Object player, int slot) {
        try {
            Object inv =
                    cachedGetInventoryMethod != null
                            ? cachedGetInventoryMethod.invoke(player)
                            : (cachedInventoryField != null
                                    ? cachedInventoryField.get(player)
                                    : null);
            if (inv == null) {
                return null;
            }
            Method getItem = findIntArgMethod(inv.getClass(), "getItem", "method_5438");
            if (getItem == null) {
                return null;
            }
            Object stack = getItem.invoke(inv, Integer.valueOf(slot));
            if (stack == null) {
                return "minecraft:air";
            }
            Object empty = invokeZeroArgAny(stack, "isEmpty", "method_7960");
            if (Boolean.TRUE.equals(empty)) {
                return "minecraft:air";
            }
            // Path 1: BuiltInRegistries.ITEM.getKey(stack.getItem())
            Object item = invokeZeroArgAny(stack, "getItem", "method_7909");
            if (item != null) {
                String id = lookupItemRegistryKey(mc, item);
                if (id != null && !id.isEmpty()) {
                    return id;
                }
            }
            // Path 2: stack.getItemHolder().getRegisteredName() (MC 1.20.5 - 26.3)
            Object holder = invokeZeroArgAny(stack, "getItemHolder", "method_57353");
            if (holder != null) {
                Object regName = invokeZeroArgAny(holder, "getRegisteredName", "method_55840");
                if (regName instanceof String && !((String) regName).isEmpty()) {
                    return (String) regName;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String lookupItemRegistryKey(Object mc, Object item) {
        if (!itemRegistryResolved) {
            synchronized (BenchRuntime.class) {
                if (!itemRegistryResolved) {
                    ClassLoader cl =
                            mc != null
                                    ? mc.getClass().getClassLoader()
                                    : BenchRuntime.class.getClassLoader();
                    String[][] candidates = {
                        {"net.minecraft.core.registries.BuiltInRegistries", "ITEM", "getKey"},
                        {"net.minecraft.class_7923", "field_41178", "method_10221"}
                    };
                    for (String[] c : candidates) {
                        try {
                            Class<?> regHolder = Class.forName(c[0], false, cl);
                            Field f = regHolder.getField(c[1]);
                            Object reg = f.get(null);
                            if (reg != null) {
                                Method getKey = findOneArgMethod(reg.getClass(), c[2]);
                                if (getKey != null) {
                                    cachedItemRegistry = reg;
                                    cachedRegistryGetKeyMethod = getKey;
                                    break;
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                    itemRegistryResolved = true;
                }
            }
        }
        if (cachedItemRegistry != null && cachedRegistryGetKeyMethod != null) {
            try {
                Object key = cachedRegistryGetKeyMethod.invoke(cachedItemRegistry, item);
                if (key != null) {
                    return key.toString();
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Object[] resolveKeyMappingsArray(Object mc) {
        try {
            Object options = cachedOptionsField != null ? cachedOptionsField.get(mc) : null;
            if (options == null) {
                return null;
            }
            if (cachedKeyMappingsField == null) {
                cachedKeyMappingsField =
                        findAccessibleField(options.getClass(), "keyMappings", "field_1839");
            }
            if (cachedKeyMappingsField == null) {
                return null;
            }
            Object raw = cachedKeyMappingsField.get(options);
            return raw instanceof Object[] ? (Object[]) raw : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void ensureKeyMappingReflectionInitialized(Object km) {
        if (km == null) {
            return;
        }
        Class<?> cls = km.getClass();
        if (cachedKeyMappingClass != cls) {
            synchronized (BenchRuntime.class) {
                if (cachedKeyMappingClass != cls) {
                    cachedKeyGetNameMethod = findZeroArgMethod(cls, "getName", "method_1431");
                    cachedKeyIsDownMethod = findZeroArgMethod(cls, "isDown", "method_1434");
                    cachedKeySetDownMethod = findBooleanArgMethod(cls, "setDown", "method_23481");
                    cachedKeyClickCountField =
                            findAccessibleField(cls, "clickCount", "field_1661");
                    cachedKeyMappingClass = cls;
                }
            }
        }
    }

    private static void capturePressedKeyMappings(Object mc, List<String> out) {
        Object[] mappings = resolveKeyMappingsArray(mc);
        if (mappings == null || mappings.length == 0) {
            return;
        }
        for (Object km : mappings) {
            if (km == null) {
                continue;
            }
            ensureKeyMappingReflectionInitialized(km);
            if (cachedKeyGetNameMethod == null) {
                continue;
            }
            try {
                Object nameObj = cachedKeyGetNameMethod.invoke(km);
                if (!(nameObj instanceof String)) {
                    continue;
                }
                String name = (String) nameObj;
                if (EXCLUDED_KEY_MAPPINGS.contains(name)) {
                    continue;
                }
                boolean down = invokeBooleanZeroArg(km, cachedKeyIsDownMethod);
                int clicks =
                        cachedKeyClickCountField != null ? cachedKeyClickCountField.getInt(km) : 0;
                Integer prevObj = lastRecordedClickCounts.get(name);
                int prevClicks = prevObj != null ? prevObj.intValue() : 0;
                lastRecordedClickCounts.put(name, Integer.valueOf(clicks));
                // Use delta (clicks > prevClicks) instead of (clicks > 0) so hold-only mod keys
                // like Zoomify that poll isDown() without calling consumeClick() release cleanly.
                if ((down || clicks > prevClicks) && !out.contains(name)) {
                    out.add(name);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void clearPendingKeyClicksForScreenClose(Object mc, List<String> currKeys) {
        Object[] mappings = resolveKeyMappingsArray(mc);
        if (mappings == null || mappings.length == 0) {
            return;
        }
        for (Object km : mappings) {
            if (km == null) {
                continue;
            }
            ensureKeyMappingReflectionInitialized(km);
            if (cachedKeyGetNameMethod == null) {
                continue;
            }
            try {
                Object nameObj = cachedKeyGetNameMethod.invoke(km);
                if (!(nameObj instanceof String)) {
                    continue;
                }
                String name = (String) nameObj;
                if (EXCLUDED_KEY_MAPPINGS.contains(name)) {
                    continue;
                }
                if (currKeys != null && currKeys.contains(name)) {
                    continue;
                }
                if (cachedKeyClickCountField != null) {
                    cachedKeyClickCountField.setInt(km, 0);
                }
                if (cachedKeySetDownMethod != null
                        && (replayActiveKeys.contains(name) || "key.inventory".equals(name))) {
                    cachedKeySetDownMethod.invoke(km, Boolean.FALSE);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void applyReplayKeysAtTickHead(Object mc, TickFrame prev, TickFrame curr) {
        if (curr == null) {
            return;
        }
        // Level-triggered screen close: whenever the recording expects no gameplay screen open,
        // close any open screen and flush stale clickCount so handleKeybinds() in this same tick
        // cannot immediately re-open Inventory/mod menus.
        boolean currScreenOpen = (curr.flags & TICK_FLAG_SCREEN_OPEN) != 0;
        if (!currScreenOpen && isNonPauseGameplayScreenOpen(mc)) {
            closeCurrentScreen(mc);
            clearPendingKeyClicksForScreenClose(mc, curr.keys);
        }

        boolean sneakFlag = (curr.flags & TICK_FLAG_SNEAK) != 0;
        if (curr.keys.isEmpty() && !sneakFlag && replayActiveKeys.isEmpty()) {
            return;
        }
        Object[] mappings = resolveKeyMappingsArray(mc);
        if (mappings == null || mappings.length == 0) {
            return;
        }
        Set<String> targetKeys = new LinkedHashSet<>(curr.keys);
        if (sneakFlag) {
            targetKeys.add("key.sneak");
        }
        for (Object km : mappings) {
            if (km == null) {
                continue;
            }
            ensureKeyMappingReflectionInitialized(km);
            if (cachedKeyGetNameMethod == null || cachedKeySetDownMethod == null) {
                continue;
            }
            try {
                Object nameObj = cachedKeyGetNameMethod.invoke(km);
                if (!(nameObj instanceof String)) {
                    continue;
                }
                String name = (String) nameObj;
                if (EXCLUDED_KEY_MAPPINGS.contains(name)) {
                    continue;
                }
                boolean wantDown = targetKeys.contains(name);
                boolean wasDown = replayActiveKeys.contains(name);
                if (wantDown) {
                    cachedKeySetDownMethod.invoke(km, Boolean.TRUE);
                    if (!wasDown && cachedKeyClickCountField != null) {
                        int clicks = cachedKeyClickCountField.getInt(km);
                        cachedKeyClickCountField.setInt(km, clicks + 1);
                    }
                } else if (wasDown) {
                    cachedKeySetDownMethod.invoke(km, Boolean.FALSE);
                    if (cachedKeyClickCountField != null) {
                        cachedKeyClickCountField.setInt(km, 0);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        replayActiveKeys.clear();
        replayActiveKeys.addAll(targetKeys);
    }

    private static void releaseAllReplayedKeys(Object mc) {
        if (mc == null) {
            replayActiveKeys.clear();
            return;
        }
        if (!replayActiveKeys.isEmpty()) {
            Object[] mappings = resolveKeyMappingsArray(mc);
            if (mappings != null) {
                for (Object km : mappings) {
                    if (km == null) {
                        continue;
                    }
                    ensureKeyMappingReflectionInitialized(km);
                    if (cachedKeyGetNameMethod == null || cachedKeySetDownMethod == null) {
                        continue;
                    }
                    try {
                        Object nameObj = cachedKeyGetNameMethod.invoke(km);
                        if (nameObj instanceof String && replayActiveKeys.contains(nameObj)) {
                            cachedKeySetDownMethod.invoke(km, Boolean.FALSE);
                            if (cachedKeyClickCountField != null) {
                                cachedKeyClickCountField.setInt(km, 0);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            replayActiveKeys.clear();
        }
        if (isNonPauseGameplayScreenOpen(mc)) {
            closeCurrentScreen(mc);
        }
    }

    private static boolean snapshotInitialWorldForRecording(Object mc, String worldFolder) {
        try {
            Object server = resolveSingleplayerServer(mc);
            if (server == null) {
                return false;
            }
            File baseDir = resolveGameDirectory(mc);
            final Path srcWorld = baseDir.toPath().resolve("saves").resolve(worldFolder);
            final Path dstSnapshot = baseDir.toPath().resolve(INITIAL_WORLD_SNAPSHOT_DIR);
            if (!Files.isDirectory(srcWorld)) {
                return false;
            }

            final CountDownLatch latch = new CountDownLatch(1);
            final boolean[] okHolder = new boolean[] {false};
            Runnable snapshotTask =
                    () -> {
                        try {
                            flushIntegratedServerOnServerThread(server);
                            deleteDirectoryQuietly(dstSnapshot);
                            copyDirectorySkippingLock(srcWorld, dstSnapshot);
                            okHolder[0] = Files.isRegularFile(dstSnapshot.resolve("level.dat"));
                        } catch (Throwable err) {
                            diagErr("[OneClient-Diag] Initial world snapshot failed: " + err);
                        } finally {
                            latch.countDown();
                        }
                    };

            if (server instanceof Executor) {
                ((Executor) server).execute(snapshotTask);
                boolean finished = latch.await(15, TimeUnit.SECONDS);
                if (!finished) {
                    diagErr("[OneClient-Diag] Timed out waiting for initial world snapshot.");
                    return false;
                }
                return okHolder[0];
            }
            snapshotTask.run();
            return okHolder[0];
        } catch (Throwable err) {
            diagErr("[OneClient-Diag] snapshotInitialWorldForRecording error: " + err);
            return false;
        }
    }

    private static void flushIntegratedServerOnServerThread(Object server) {
        try {
            Class<?> cls = server.getClass();
            while (cls != null) {
                for (Method m : cls.getDeclaredMethods()) {
                    String n = m.getName();
                    Class<?>[] pts = m.getParameterTypes();
                    if (("saveEverything".equals(n) || "method_3723".equals(n))
                            && pts.length == 3
                            && pts[0] == boolean.class
                            && pts[1] == boolean.class
                            && pts[2] == boolean.class) {
                        m.setAccessible(true);
                        m.invoke(server, Boolean.FALSE, Boolean.TRUE, Boolean.TRUE);
                        return;
                    }
                }
                cls = cls.getSuperclass();
            }
        } catch (Throwable err) {
            diagErr("[OneClient-Diag] saveEverything invoke warning: " + err);
        }
        executeServerCommandOnServerThread(server, "save-all flush", false);
    }

    private static void deleteDirectoryQuietly(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> paths = new ArrayList<>();
            walk.forEach(paths::add);
            Collections.reverse(paths);
            for (Path p : paths) {
                try {
                    Files.deleteIfExists(p);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void copyDirectorySkippingLock(Path src, Path dst) throws Exception {
        try (Stream<Path> walk = Files.walk(src)) {
            List<Path> paths = new ArrayList<>();
            walk.forEach(paths::add);
            for (Path sourcePath : paths) {
                Path rel = src.relativize(sourcePath);
                if (rel.getFileName() != null
                        && "session.lock".equalsIgnoreCase(rel.getFileName().toString())) {
                    continue;
                }
                Path targetPath = dst.resolve(rel);
                if (Files.isDirectory(sourcePath)) {
                    Files.createDirectories(targetPath);
                } else {
                    if (targetPath.getParent() != null) {
                        Files.createDirectories(targetPath.getParent());
                    }
                    Files.copy(sourcePath, targetPath, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static long readLevelDayTime(Object mc) {
        try {
            Object level = cachedLevelField != null ? cachedLevelField.get(mc) : null;
            if (level == null) {
                return -1L;
            }
            Object res = invokeZeroArgAny(level, "getDayTime", "method_8532");
            return res instanceof Number ? ((Number) res).longValue() : -1L;
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    private static String readLevelWeather(Object mc) {
        try {
            Object level = cachedLevelField != null ? cachedLevelField.get(mc) : null;
            if (level == null) {
                return "clear";
            }
            Object thunder = invokeZeroArgAny(level, "isThundering", "method_8546");
            if (Boolean.TRUE.equals(thunder)) {
                return "thunder";
            }
            Object rain = invokeZeroArgAny(level, "isRaining", "method_8419");
            if (Boolean.TRUE.equals(rain)) {
                return "rain";
            }
        } catch (Throwable ignored) {
        }
        return "clear";
    }

    private static float wrapDegrees(float deg) {
        float d = deg % 360.0f;
        if (d >= 180.0f) {
            d -= 360.0f;
        }
        if (d < -180.0f) {
            d += 360.0f;
        }
        return d;
    }

    private static int readSelectedHotbarSlot(Object player) {
        try {
            Object inv =
                    cachedGetInventoryMethod != null
                            ? cachedGetInventoryMethod.invoke(player)
                            : (cachedInventoryField != null
                                    ? cachedInventoryField.get(player)
                                    : null);
            if (inv == null) {
                return 0;
            }
            Object getterRes = invokeZeroArgAny(inv, "getSelectedSlot", "method_67532");
            if (getterRes instanceof Number) {
                return Math.max(0, Math.min(8, ((Number) getterRes).intValue()));
            }
            Field selField = findAccessibleField(inv.getClass(), "selected", "field_7545");
            if (selField != null) {
                return Math.max(0, Math.min(8, selField.getInt(inv)));
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static void writeSelectedHotbarSlot(Object player, int slot) {
        int clamped = Math.max(0, Math.min(8, slot));
        try {
            Object inv =
                    cachedGetInventoryMethod != null
                            ? cachedGetInventoryMethod.invoke(player)
                            : (cachedInventoryField != null
                                    ? cachedInventoryField.get(player)
                                    : null);
            if (inv == null) {
                return;
            }
            Method setter = findIntArgMethod(inv.getClass(), "setSelectedSlot", "method_67531");
            if (setter != null) {
                setter.invoke(inv, Integer.valueOf(clamped));
                return;
            }
            Field selField = findAccessibleField(inv.getClass(), "selected", "field_7545");
            if (selField != null) {
                selField.setInt(inv, clamped);
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean saveRecordedScenarioToStaging(Object mc) {
        try {
            File baseDir = resolveGameDirectory(mc);
            Path outPath = baseDir.toPath().resolve("oneclient_diag_recording_staging.json");
            StringBuilder sb = new StringBuilder(recordedTicks.size() * 96 + 256);
            sb.append("{\n");
            sb.append("  \"version\": 1,\n");
            sb.append("  \"name\": \"").append(escapeJson(recordingName)).append("\",\n");
            sb.append("  \"world_folder\": \"")
                    .append(escapeJson(recordingWorldFolder))
                    .append("\",\n");
            sb.append("  \"mc_version\": \"").append(escapeJson(mcVersion)).append("\",\n");
            if (initialSnapshotReady) {
                sb.append("  \"initial_world_dir\": \"")
                        .append(INITIAL_WORLD_SNAPSHOT_DIR)
                        .append("\",\n");
            }
            if (recordingStartDayTime >= 0L) {
                sb.append("  \"start_day_time\": ").append(recordingStartDayTime).append(",\n");
            }
            sb.append("  \"start_weather\": \"")
                    .append(escapeJson(recordingStartWeather))
                    .append("\",\n");
            if (!recordedModifiedChunks.isEmpty()) {
                sb.append("  \"modified_chunks\": [");
                int ci = 0;
                for (Long packed : recordedModifiedChunks) {
                    if (ci++ > 0) {
                        sb.append(',');
                    }
                    int cx = (int) (packed.longValue() >> 32);
                    int cz = (int) packed.longValue();
                    sb.append('[').append(cx).append(',').append(cz).append(']');
                }
                sb.append("],\n");
            }
            sb.append("  \"ticks\": [\n");
            for (int i = 0; i < recordedTicks.size(); i++) {
                TickFrame f = recordedTicks.get(i);
                sb.append("    {\"t\":")
                        .append(f.tick)
                        .append(",\"x\":")
                        .append(String.format(Locale.ROOT, "%.4f", f.x))
                        .append(",\"y\":")
                        .append(String.format(Locale.ROOT, "%.4f", f.y))
                        .append(",\"z\":")
                        .append(String.format(Locale.ROOT, "%.4f", f.z))
                        .append(",\"yaw\":")
                        .append(String.format(Locale.ROOT, "%.3f", f.yaw))
                        .append(",\"pitch\":")
                        .append(String.format(Locale.ROOT, "%.3f", f.pitch))
                        .append(",\"p\":")
                        .append(f.perspective)
                        .append(",\"f\":")
                        .append(f.flags)
                        .append(",\"h\":")
                        .append(f.hotbar);
                if (f.keys != null && !f.keys.isEmpty()) {
                    sb.append(",\"k\":[");
                    for (int ki = 0; ki < f.keys.size(); ki++) {
                        if (ki > 0) {
                            sb.append(',');
                        }
                        sb.append('"').append(escapeJson(f.keys.get(ki))).append('"');
                    }
                    sb.append(']');
                }
                if (f.slotItems != null && !f.slotItems.isEmpty()) {
                    sb.append(",\"s\":[");
                    for (int si = 0; si < f.slotItems.size(); si++) {
                        if (si > 0) {
                            sb.append(',');
                        }
                        sb.append('"').append(escapeJson(f.slotItems.get(si))).append('"');
                    }
                    sb.append(']');
                }
                sb.append("}");
                if (i + 1 < recordedTicks.size()) {
                    sb.append(",");
                }
                sb.append("\n");
            }
            sb.append("  ]\n");
            sb.append("}\n");
            Files.write(outPath, sb.toString().getBytes(StandardCharsets.UTF_8));
            diagInfo(
                    "[OneClient-Diag] Wrote recording staging file to "
                            + outPath
                            + " ("
                            + recordedTicks.size()
                            + " ticks, initialSnapshot="
                            + initialSnapshotReady
                            + ", modifiedChunks="
                            + recordedModifiedChunks.size()
                            + ", dayTime="
                            + recordingStartDayTime
                            + ", weather="
                            + recordingStartWeather
                            + ")");
            return true;
        } catch (Throwable err) {
            diagErr("[OneClient-Diag] Failed to save recording staging file: " + err);
            return false;
        }
    }

    private static void loadReplayRecording() {
        replayTicks.clear();
        replayPregenChunks.clear();
        replayStartDayTime = -1L;
        replayStartWeather = "clear";
        try {
            Path recPath = Paths.get("config", "oneclient_diag_recording.json");
            if (!Files.isRegularFile(recPath)) {
                diagErr(
                        "[OneClient-Diag] Replay mode requested but config/oneclient_diag_recording.json not found.");
                return;
            }
            String json = new String(Files.readAllBytes(recPath), StandardCharsets.UTF_8);
            int ticksIdx = json.indexOf("\"ticks\"");
            if (ticksIdx < 0) {
                return;
            }
            String header = json.substring(0, ticksIdx);
            replayStartDayTime = matchJsonLongDefault(header, "start_day_time", -1L);
            replayStartWeather = matchJsonStringDefault(header, "start_weather", "clear");
            matchJsonChunkPairs(header, "pregen_chunks", replayPregenChunks);
            int arrStart = json.indexOf('[', ticksIdx);
            int arrEnd = json.lastIndexOf(']');
            if (arrStart < 0 || arrEnd <= arrStart) {
                return;
            }
            String arrBody = json.substring(arrStart + 1, arrEnd);
            Pattern objPat = Pattern.compile("\\{([^}]+)\\}");
            Matcher m = objPat.matcher(arrBody);
            while (m.find()) {
                String obj = m.group(1);
                int t = matchJsonIntDefault(obj, "t", replayTicks.size());
                double x = matchJsonDoubleDefault(obj, "x", 0.0);
                double y = matchJsonDoubleDefault(obj, "y", 0.0);
                double z = matchJsonDoubleDefault(obj, "z", 0.0);
                float yaw = (float) matchJsonDoubleDefault(obj, "yaw", 0.0);
                float pitch = (float) matchJsonDoubleDefault(obj, "pitch", 0.0);
                int p = matchJsonIntDefault(obj, "p", 0);
                int f = matchJsonIntDefault(obj, "f", 0);
                int h = matchJsonIntDefault(obj, "h", 0);
                List<String> keys = matchJsonStringArray(obj, "k");
                List<String> slotItems = matchJsonStringArray(obj, "s");
                replayTicks.add(new TickFrame(t, x, y, z, yaw, pitch, p, f, h, keys, slotItems));
            }
            diagInfo(
                    "[OneClient-Diag] Loaded "
                            + replayTicks.size()
                            + " replay ticks from "
                            + recPath
                            + " (dayTime="
                            + replayStartDayTime
                            + ", weather="
                            + replayStartWeather
                            + ", pregenChunks="
                            + replayPregenChunks.size()
                            + ")");
        } catch (Throwable err) {
            diagErr("[OneClient-Diag] Failed to load replay recording: " + err);
        }
    }

    private static void matchJsonChunkPairs(String header, String key, List<int[]> out) {
        int keyIdx = header.indexOf("\"" + key + "\"");
        if (keyIdx < 0) {
            return;
        }
        int outerStart = header.indexOf('[', keyIdx);
        if (outerStart < 0) {
            return;
        }
        int depth = 0;
        int outerEnd = -1;
        for (int i = outerStart; i < header.length(); i++) {
            char c = header.charAt(i);
            if (c == '[') {
                depth++;
            } else if (c == ']') {
                depth--;
                if (depth == 0) {
                    outerEnd = i;
                    break;
                }
            }
        }
        if (outerEnd <= outerStart) {
            return;
        }
        String body = header.substring(outerStart + 1, outerEnd);
        Pattern pairPat = Pattern.compile("\\[\\s*(-?\\d+)\\s*,\\s*(-?\\d+)\\s*\\]");
        Matcher m = pairPat.matcher(body);
        while (m.find()) {
            try {
                int cx = Integer.parseInt(m.group(1));
                int cz = Integer.parseInt(m.group(2));
                out.add(new int[] {cx, cz});
            } catch (NumberFormatException ignored) {
            }
        }
    }

    private static int matchJsonIntDefault(String obj, String key, int defVal) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+)");
        Matcher m = p.matcher(obj);
        if (!m.find()) {
            return defVal;
        }
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException ignored) {
            return defVal;
        }
    }

    private static long matchJsonLongDefault(String obj, String key, long defVal) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+)");
        Matcher m = p.matcher(obj);
        if (!m.find()) {
            return defVal;
        }
        try {
            return Long.parseLong(m.group(1));
        } catch (NumberFormatException ignored) {
            return defVal;
        }
    }

    private static String matchJsonStringDefault(String obj, String key, String defVal) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\\\"]*)\"");
        Matcher m = p.matcher(obj);
        if (!m.find()) {
            return defVal;
        }
        return m.group(1);
    }

    private static List<String> matchJsonStringArray(String obj, String key) {
        Pattern arrPat = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\\[([^\\]]*)\\]");
        Matcher arrMatcher = arrPat.matcher(obj);
        if (!arrMatcher.find()) {
            return Collections.emptyList();
        }
        String body = arrMatcher.group(1);
        if (body == null || body.trim().isEmpty()) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<>();
        Pattern itemPat = Pattern.compile("\"((?:\\\\.|[^\\\"\\n])*)\"");
        Matcher itemMatcher = itemPat.matcher(body);
        while (itemMatcher.find()) {
            out.add(itemMatcher.group(1).replace("\\\"", "\"").replace("\\\\", "\\"));
        }
        return out.isEmpty() ? Collections.emptyList() : out;
    }

    private static double matchJsonDoubleDefault(String obj, String key, double defVal) {
        Pattern p =
                Pattern.compile(
                        "\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)");
        Matcher m = p.matcher(obj);
        if (!m.find()) {
            return defVal;
        }
        try {
            return Double.parseDouble(m.group(1));
        } catch (NumberFormatException ignored) {
            return defVal;
        }
    }

    private static void sendLocalChatMessage(Object mc, String text) {
        System.out.println(text);
        if (mc == null) {
            return;
        }
        try {
            Object player = cachedPlayerField != null ? cachedPlayerField.get(mc) : null;
            if (player == null) {
                return;
            }
            ClassLoader cl = mc.getClass().getClassLoader();
            Object component = createLiteralComponent(cl, text);
            if (component == null) {
                return;
            }
            for (Method m : player.getClass().getMethods()) {
                String n = m.getName();
                Class<?>[] pts = m.getParameterTypes();
                if (("displayClientMessage".equals(n) || "method_7353".equals(n))
                        && pts.length == 2
                        && pts[0].isInstance(component)
                        && pts[1] == boolean.class) {
                    m.invoke(player, component, Boolean.FALSE);
                    return;
                }
                if (("sendSystemMessage".equals(n) || "method_43496".equals(n))
                        && pts.length == 1
                        && pts[0].isInstance(component)) {
                    m.invoke(player, component);
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static Object createLiteralComponent(ClassLoader cl, String text) {
        String[][] candidates = {
            {"net.minecraft.network.chat.Component", "literal"},
            {"net.minecraft.class_2561", "method_43470"}
        };
        for (String[] cand : candidates) {
            try {
                Class<?> cls = Class.forName(cand[0], false, cl);
                Method m = cls.getMethod(cand[1], String.class);
                return m.invoke(null, text);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static double invokeDoubleZeroArg(Object target, Method m, double defVal) {
        if (target == null || m == null) {
            return defVal;
        }
        try {
            Object res = m.invoke(target);
            return res instanceof Number ? ((Number) res).doubleValue() : defVal;
        } catch (Throwable ignored) {
            return defVal;
        }
    }

    private static float invokeFloatZeroArg(Object target, Method m, float defVal) {
        if (target == null || m == null) {
            return defVal;
        }
        try {
            Object res = m.invoke(target);
            return res instanceof Number ? ((Number) res).floatValue() : defVal;
        } catch (Throwable ignored) {
            return defVal;
        }
    }

    private static boolean invokeBooleanZeroArg(Object target, Method m) {
        if (target == null || m == null) {
            return false;
        }
        try {
            Object res = m.invoke(target);
            return Boolean.TRUE.equals(res);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Method findThreeDoubleArgMethod(Class<?> startCls, String... methodNames) {
        for (String methodName : methodNames) {
            Class<?> cls = startCls;
            while (cls != null) {
                try {
                    for (Method m : cls.getDeclaredMethods()) {
                        Class<?>[] pts = m.getParameterTypes();
                        if (methodName.equals(m.getName())
                                && pts.length == 3
                                && pts[0] == double.class
                                && pts[1] == double.class
                                && pts[2] == double.class) {
                            try {
                                m.setAccessible(true);
                                return m;
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
                cls = cls.getSuperclass();
            }
        }
        return null;
    }

    private static Method findFloatArgMethod(Class<?> startCls, String... methodNames) {
        for (String methodName : methodNames) {
            Class<?> cls = startCls;
            while (cls != null) {
                try {
                    for (Method m : cls.getDeclaredMethods()) {
                        Class<?>[] pts = m.getParameterTypes();
                        if (methodName.equals(m.getName())
                                && pts.length == 1
                                && pts[0] == float.class) {
                            try {
                                m.setAccessible(true);
                                return m;
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
                cls = cls.getSuperclass();
            }
        }
        return null;
    }

    private static Method findBooleanArgMethod(Class<?> startCls, String... methodNames) {
        for (String methodName : methodNames) {
            Class<?> cls = startCls;
            while (cls != null) {
                try {
                    for (Method m : cls.getDeclaredMethods()) {
                        Class<?>[] pts = m.getParameterTypes();
                        if (methodName.equals(m.getName())
                                && pts.length == 1
                                && pts[0] == boolean.class) {
                            try {
                                m.setAccessible(true);
                                return m;
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
                cls = cls.getSuperclass();
            }
        }
        return null;
    }

    private static Method findIntArgMethod(Class<?> startCls, String... methodNames) {
        for (String methodName : methodNames) {
            Class<?> cls = startCls;
            while (cls != null) {
                try {
                    for (Method m : cls.getDeclaredMethods()) {
                        Class<?>[] pts = m.getParameterTypes();
                        if (methodName.equals(m.getName())
                                && pts.length == 1
                                && pts[0] == int.class) {
                            try {
                                m.setAccessible(true);
                                return m;
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
                cls = cls.getSuperclass();
            }
        }
        return null;
    }
}
