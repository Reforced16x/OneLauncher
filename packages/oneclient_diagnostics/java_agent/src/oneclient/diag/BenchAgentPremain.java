package oneclient.diag;

import java.io.File;
import java.io.RandomAccessFile;
import java.lang.instrument.Instrumentation;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure Java 8 (classfile v52) premain entry point for non-Fabric loaders and legacy Java 8/17+
 * instances (e.g. Forge 1.8.9, NeoForge, Vanilla). Zero external library dependencies.
 */
public final class BenchAgentPremain {
    private static final String BENCHMARK_WORLD_MARKER = ".oneclient_diag_temp";

    private BenchAgentPremain() {}

    public static void premain(String agentArgs, final Instrumentation inst) {
        final Config cfg = loadConfig();
        if (!cfg.active) {
            return;
        }

        System.out.println(
                "[OneClient-Diag] Java8-compatible premain active pass="
                        + cfg.passId
                        + " warmup="
                        + cfg.warmupSecs
                        + "s duration="
                        + cfg.durationSecs
                        + "s (java="
                        + System.getProperty("java.version", "unknown")
                        + ")");

        Thread runner =
                new Thread(
                        new Runnable() {
                            @Override
                            public void run() {
                                runMonitor(cfg, inst);
                            }
                        },
                        "oneclient-diag-premain-monitor");
        runner.setDaemon(true);
        runner.start();
    }

    private static void runMonitor(Config cfg, Instrumentation inst) {
        try {
            Object mc = waitForWorldOrBoot(cfg, inst, 150_000L);
            if (mc != null) {
                lockForgeLegacyScene(mc);
            }
            if (cfg.warmupSecs > 0) {
                Thread.sleep(cfg.warmupSecs * 1000L);
            }

            boolean sparkStarted = false;
            if (mc != null && isSparkPresent(inst, mc)) {
                sparkStarted =
                        dispatchForgeSparkCommand(mc, "profiler start --thread *");
                System.out.println(
                        "[OneClient-Diag] Premain dispatched Spark start (ok="
                                + sparkStarted
                                + ")");
                if (sparkStarted) {
                    Thread.sleep(250L);
                }
            }

            long durationMs = Math.max(1L, cfg.durationSecs) * 1000L;
            long endMs = System.currentTimeMillis() + durationMs;
            long peakHeapBytes = 0L;
            long lastGcMs = readTotalGcMillis();
            long maxGcDeltaMs = 0L;
            double fpsSum = 0.0;
            long fpsCount = 0L;
            double msptSum = 0.0;
            long msptCount = 0L;

            while (System.currentTimeMillis() < endMs) {
                if (mc == null && inst != null) {
                    mc = resolveMinecraftInstance(inst);
                }
                if (mc != null) {
                    int fps = readDebugFps(mc);
                    if (fps > 0) {
                        fpsSum += (double) fps;
                        fpsCount++;
                    }
                    Double mspt = readServerMspt(mc);
                    if (mspt != null && mspt.doubleValue() >= 0.0 && mspt.doubleValue() < 10_000.0) {
                        msptSum += mspt.doubleValue();
                        msptCount++;
                    }
                }

                try {
                    MemoryUsage usage = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
                    if (usage.getUsed() > peakHeapBytes) {
                        peakHeapBytes = usage.getUsed();
                    }
                } catch (Throwable ignored) {
                }

                long curGc = readTotalGcMillis();
                if (lastGcMs >= 0L && curGc >= lastGcMs) {
                    long delta = curGc - lastGcMs;
                    if (delta > maxGcDeltaMs) {
                        maxGcDeltaMs = delta;
                    }
                }
                lastGcMs = curGc;

                Thread.sleep(250L);
            }

            Double avgFps = fpsCount > 0L ? Double.valueOf(fpsSum / fpsCount) : null;
            Double msptAvg = msptCount > 0L ? Double.valueOf(msptSum / msptCount) : null;
            writeFallbackTelemetry(cfg, mc, peakHeapBytes, maxGcDeltaMs, avgFps, msptAvg);

            if (sparkStarted && mc != null) {
                long logOffset = getLatestLogSize(mc);
                dispatchForgeSparkCommand(mc, "profiler stop");
                System.out.println(
                        "[OneClient-Diag] Premain capture complete; waiting up to 20s for Spark upload...");
                long waitDeadline = System.currentTimeMillis() + 20_000L;
                while (System.currentTimeMillis() < waitDeadline) {
                    if (hasNewSparkUploadUrl(mc, logOffset)) {
                        System.out.println(
                                "[OneClient-Diag] Premain detected Spark upload URL; stopping after 500ms settle window...");
                        Thread.sleep(500L);
                        break;
                    }
                    Thread.sleep(250L);
                }
                dispatchForgeSparkCommand(mc, "profiler cancel");
            }

            System.out.println(
                    "[OneClient-Diag] Premain monitor finishing pass="
                            + cfg.passId
                            + " (avgFps="
                            + (avgFps == null ? "null" : String.format(Locale.ROOT, "%.2f", avgFps))
                            + ", mspt="
                            + (msptAvg == null ? "null" : String.format(Locale.ROOT, "%.2f", msptAvg))
                            + "); shutting down.");

            Thread watchdog =
                    new Thread(
                            new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        Thread.sleep(5000L);
                                        Runtime.getRuntime().halt(0);
                                    } catch (InterruptedException ignored) {
                                    }
                                }
                            },
                            "oneclient-diag-premain-halt");
            watchdog.setDaemon(true);
            watchdog.start();

            if (!tryShutdownMinecraftOnClientThread(mc)) {
                System.exit(0);
            }
        } catch (InterruptedException ignored) {
        } catch (Throwable err) {
            System.err.println("[OneClient-Diag] Premain monitor error: " + err);
        }
    }

    private static Object waitForWorldOrBoot(
            Config cfg, Instrumentation inst, long maxWaitMs) throws InterruptedException {
        Path latestLog = Paths.get("logs", "latest.log");
        long start = System.currentTimeMillis();
        long stableFallbackDeadline = start + 90_000L;
        long lastOffset = 0L;
        boolean autoJoinAttempted = false;
        boolean skyClientDismissed = false;
        int screenReadyPolls = 0;
        Object mc = null;

        while (System.currentTimeMillis() - start < maxWaitMs) {
            if (mc == null && inst != null) {
                mc = resolveMinecraftInstance(inst);
            }
            if (!skyClientDismissed && inst != null) {
                skyClientDismissed = tryDismissSkyClientOverlay(inst);
            }

            if (mc != null) {
                Object world = readFieldValue(mc, "field_71441_e", "theWorld");
                Object player = readFieldValue(mc, "field_71439_g", "thePlayer");
                if (world != null && player != null) {
                    disablePauseOnLostFocus(mc);
                    System.out.println(
                            "[OneClient-Diag] Premain detected world entered for pass="
                                    + cfg.passId);
                    return mc;
                }

                Object screen = readFieldValue(mc, "field_71462_r", "currentScreen");
                if (screen != null) {
                    screenReadyPolls++;
                }
                if (!autoJoinAttempted
                        && screen != null
                        && screenReadyPolls >= 3
                        && cfg.autoJoinWorld != null
                        && !cfg.autoJoinWorld.isEmpty()) {
                    File gameDir = resolveGameDir(mc);
                    File worldDir = new File(new File(gameDir, "saves"), cfg.autoJoinWorld);
                    if (!new File(worldDir, "level.dat").isFile()
                            || !new File(worldDir, BENCHMARK_WORLD_MARKER).isFile()) {
                        File cwdWorldDir =
                                new File(new File(new File("."), "saves"), cfg.autoJoinWorld);
                        if (new File(cwdWorldDir, "level.dat").isFile()
                                && new File(cwdWorldDir, BENCHMARK_WORLD_MARKER).isFile()) {
                            worldDir = cwdWorldDir;
                        }
                    }
                    if (new File(worldDir, "level.dat").isFile()
                            && new File(worldDir, BENCHMARK_WORLD_MARKER).isFile()) {
                        autoJoinAttempted = true;
                        tryAutoJoinForgeWorld(mc, cfg.autoJoinWorld);
                        stableFallbackDeadline = System.currentTimeMillis() + 60_000L;
                    }
                }
            }

            if (mc == null && Files.isRegularFile(latestLog)) {
                try {
                    long len = Files.size(latestLog);
                    if (len < lastOffset) {
                        lastOffset = 0L;
                    }
                    if (len > lastOffset) {
                        long readFrom = Math.max(0L, lastOffset - 64L);
                        int toRead = (int) Math.min(262_144L, len - readFrom);
                        if (toRead > 0) {
                            byte[] buf = new byte[toRead];
                            try (RandomAccessFile raf = new RandomAccessFile(latestLog.toFile(), "r")) {
                                raf.seek(readFrom);
                                raf.readFully(buf);
                            }
                            lastOffset = readFrom + toRead;
                            String chunk =
                                    new String(buf, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                            if (chunk.contains("logged in")
                                    || chunk.contains("joined game")
                                    || chunk.contains("changing view distance")) {
                                return mc;
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }

            if (mc == null && System.currentTimeMillis() >= stableFallbackDeadline) {
                if (findLoadedMinecraftClass(inst) != null || isModdedLaunchLoaderPresent(inst)) {
                    stableFallbackDeadline = System.currentTimeMillis() + 15_000L;
                } else {
                    return null;
                }
            }
            Thread.sleep(500L);
        }
        return mc;
    }

    private static boolean isModdedLaunchLoaderPresent(Instrumentation inst) {
        if (inst == null) {
            return false;
        }
        try {
            Class<?>[] loaded = inst.getAllLoadedClasses();
            for (int i = 0; i < loaded.length; i++) {
                Class<?> c = loaded[i];
                if (c == null) {
                    continue;
                }
                String name = c.getName();
                if ("net.minecraft.launchwrapper.LaunchClassLoader".equals(name)
                        || "cpw.mods.modlauncher.Launcher".equals(name)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean tryDismissSkyClientOverlay(Instrumentation inst) {
        if (inst == null) {
            return false;
        }
        try {
            Class<?>[] loaded = inst.getAllLoadedClasses();
            for (int i = 0; i < loaded.length; i++) {
                Class<?> c = loaded[i];
                if (c != null
                        && "cc.polyfrost.oneconfig.internal.hacks.ByeSkyClientHack"
                                .equals(c.getName())) {
                    Field instField = findAccessibleField(c, "INSTANCE");
                    Object hack = instField != null ? instField.get(null) : null;
                    if (hack == null) {
                        return false;
                    }
                    Field dismissedField = findAccessibleField(c, "dismissed");
                    if (dismissedField != null) {
                        dismissedField.setBoolean(hack, true);
                        System.out.println(
                                "[OneClient-Diag] Dismissed SkyClient migration overlay for automated benchmark");
                        return true;
                    }
                }
            }
        } catch (Throwable err) {
            System.err.println("[OneClient-Diag] Could not dismiss SkyClient overlay: " + err);
        }
        return false;
    }

    private static boolean isSparkPresent(Instrumentation inst, Object mc) {
        try {
            ClassLoader cl = mc != null ? mc.getClass().getClassLoader() : null;
            if (cl != null
                    && cl.getResource("me/lucko/spark/common/SparkPlatform.class") != null) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        if (inst != null) {
            try {
                Class<?>[] loaded = inst.getAllLoadedClasses();
                for (int i = 0; i < loaded.length; i++) {
                    Class<?> c = loaded[i];
                    if (c != null && "me.lucko.spark.common.SparkPlatform".equals(c.getName())) {
                        return true;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    /**
     * Legacy Forge 1.8.9 Spark registers {@code /sparkc} on {@code ClientCommandHandler.instance}
     * (even in singleplayer), while newer Forge/NeoForge builds register {@code /spark} on the
     * integrated server. Try direct {@code SparkPlatform.executeCommand} via FML's loaded Spark
     * mod first (immune to {@code ClientCommandHandler} SRG/mixin issues), then
     * {@code ClientCommandHandler}, and finally the integrated server.
     */
    private static boolean dispatchForgeSparkCommand(final Object mc, final String subcommand) {
        if (mc == null || subcommand == null || subcommand.length() == 0) {
            return false;
        }
        if (tryDispatchDirectForgeSparkMod(mc, subcommand)) {
            return true;
        }
        try {
            ClassLoader cl = mc.getClass().getClassLoader();
            Class<?> cchCls =
                    Class.forName("net.minecraftforge.client.ClientCommandHandler", false, cl);
            Field instField = findAccessibleField(cchCls, "instance");
            final Object handler = instField != null ? instField.get(null) : null;
            final Object player = readFieldValue(mc, "field_71439_g", "thePlayer");
            final Method exec =
                    (handler != null && player != null)
                            ? findCommandMethod(
                                    handler.getClass(), player, "func_71556_a", "executeCommand", "a")
                            : null;
            if (handler != null && player != null && exec != null) {
                final String clientCmd = "/sparkc " + subcommand;
                Runnable task =
                        new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    Object res =
                                            exec.invoke(handler, new Object[] {player, clientCmd});
                                    if (res instanceof Integer
                                            && ((Integer) res).intValue() == 0) {
                                        System.err.println(
                                                "[OneClient-Diag] Premain ClientCommandHandler returned 0 matches: "
                                                        + clientCmd);
                                        dispatchForgeServerCommands(mc, "spark " + subcommand);
                                    }
                                } catch (Throwable err) {
                                    System.err.println(
                                            "[OneClient-Diag] Premain client Spark command threw: "
                                                    + err);
                                    dispatchForgeServerCommands(mc, "spark " + subcommand);
                                }
                            }
                        };
                if (scheduleOnClientThread(mc, task)) {
                    return true;
                }
                System.err.println(
                        "[OneClient-Diag] Premain ClientCommandHandler skipped: scheduleOnClientThread returned false");
            } else {
                System.err.println(
                        "[OneClient-Diag] Premain ClientCommandHandler lookup incomplete: handler="
                                + (handler != null)
                                + " player="
                                + (player != null)
                                + " exec="
                                + (exec != null));
            }
        } catch (Throwable err) {
            System.err.println(
                    "[OneClient-Diag] Premain ClientCommandHandler Spark dispatch failed: " + err);
        }
        return dispatchForgeServerCommands(mc, "spark " + subcommand);
    }

    private static boolean tryDispatchDirectForgeSparkMod(
            final Object mc, final String subcommand) {
        try {
            ClassLoader cl = mc.getClass().getClassLoader();
            Class<?> loaderCls =
                    Class.forName("net.minecraftforge.fml.common.Loader", false, cl);
            Method instanceMethod = loaderCls.getMethod("instance", new Class<?>[0]);
            Object loader = instanceMethod.invoke(null, new Object[0]);
            if (loader == null) {
                System.err.println(
                        "[OneClient-Diag] Premain direct Spark mod lookup skipped: Loader.instance() is null");
                return false;
            }
            Method getModList = findZeroArgMethod(loader.getClass(), "getIndexedModList");
            if (getModList == null) {
                System.err.println(
                        "[OneClient-Diag] Premain direct Spark mod lookup skipped: getIndexedModList not found");
                return false;
            }
            Object rawMap = getModList.invoke(loader, new Object[0]);
            if (!(rawMap instanceof java.util.Map)) {
                System.err.println(
                        "[OneClient-Diag] Premain direct Spark mod lookup skipped: indexed mod list is not a Map");
                return false;
            }
            Object container = ((java.util.Map<?, ?>) rawMap).get("spark");
            if (container == null) {
                System.err.println(
                        "[OneClient-Diag] Premain direct Spark mod lookup skipped: spark mod container not found");
                return false;
            }
            Method getMod = findZeroArgMethod(container.getClass(), "getMod");
            if (getMod == null) {
                System.err.println(
                        "[OneClient-Diag] Premain direct Spark mod lookup skipped: ModContainer.getMod not found");
                return false;
            }
            Object mod = getMod.invoke(container, new Object[0]);
            if (mod == null) {
                System.err.println(
                        "[OneClient-Diag] Premain direct Spark mod lookup skipped: spark mod instance is null");
                return false;
            }
            Field pluginField = findAccessibleField(mod.getClass(), "plugin");
            if (pluginField == null) {
                System.err.println(
                        "[OneClient-Diag] Premain direct Spark mod lookup skipped: plugin field not found on "
                                + mod.getClass().getName());
                return false;
            }
            Object plugin = pluginField.get(mod);
            if (plugin == null) {
                System.err.println(
                        "[OneClient-Diag] Premain direct Spark mod lookup skipped: plugin field is null");
                return false;
            }
            Method getPlatform = findZeroArgMethod(plugin.getClass(), "getPlatform");
            if (getPlatform == null) {
                System.err.println(
                        "[OneClient-Diag] Premain direct Spark mod lookup skipped: getPlatform not found on "
                                + plugin.getClass().getName());
                return false;
            }
            final Object platform = getPlatform.invoke(plugin, new Object[0]);
            if (platform == null) {
                System.err.println(
                        "[OneClient-Diag] Premain direct Spark mod lookup skipped: SparkPlatform is null");
                return false;
            }
            Object player = readFieldValue(mc, "field_71439_g", "thePlayer");
            if (player == null) {
                System.err.println(
                        "[OneClient-Diag] Premain direct Spark mod lookup skipped: player is null");
                return false;
            }
            Method getSender =
                    findOneArgMethod(plugin.getClass(), "getCommandSender", player);
            if (getSender == null) {
                System.err.println(
                        "[OneClient-Diag] Premain direct Spark mod lookup skipped: getCommandSender not found on "
                                + plugin.getClass().getName());
                return false;
            }
            final Object sender = getSender.invoke(plugin, new Object[] {player});
            if (sender == null) {
                System.err.println(
                        "[OneClient-Diag] Premain direct Spark mod lookup skipped: CommandSender is null");
                return false;
            }
            final Method exec =
                    findSparkExecuteCommandMethod(platform.getClass(), sender);
            if (exec == null) {
                System.err.println(
                        "[OneClient-Diag] Premain direct Spark mod lookup skipped: executeCommand(CommandSender, String[]) not found on "
                                + platform.getClass().getName());
                return false;
            }
            final String[] args = subcommand.trim().split("\\s+");
            Runnable task =
                    new Runnable() {
                        @Override
                        public void run() {
                            try {
                                exec.invoke(platform, new Object[] {sender, args});
                                System.out.println(
                                        "[OneClient-Diag] Premain invoked SparkPlatform.executeCommand directly: "
                                                + subcommand);
                            } catch (Throwable err) {
                                System.err.println(
                                        "[OneClient-Diag] Premain direct SparkPlatform.executeCommand failed: "
                                                + err);
                            }
                        }
                    };
            if (!scheduleOnClientThread(mc, task)) {
                task.run();
            }
            return true;
        } catch (Throwable err) {
            System.err.println(
                    "[OneClient-Diag] Premain direct Spark mod lookup skipped: " + err);
            return false;
        }
    }

    private static Method findOneArgMethod(Class<?> startCls, String methodName, Object arg) {
        Class<?> cur = startCls;
        while (cur != null) {
            try {
                Method[] methods = cur.getDeclaredMethods();
                for (int i = 0; i < methods.length; i++) {
                    Method m = methods[i];
                    Class<?>[] pts = m.getParameterTypes();
                    if (methodName.equals(m.getName())
                            && pts.length == 1
                            && pts[0].isInstance(arg)) {
                        try {
                            m.setAccessible(true);
                            return m;
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            cur = cur.getSuperclass();
        }
        try {
            Method[] methods = startCls.getMethods();
            for (int i = 0; i < methods.length; i++) {
                Method m = methods[i];
                Class<?>[] pts = m.getParameterTypes();
                if (methodName.equals(m.getName())
                        && pts.length == 1
                        && pts[0].isInstance(arg)) {
                    try {
                        m.setAccessible(true);
                        return m;
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Method findSparkExecuteCommandMethod(Class<?> startCls, Object sender) {
        Class<?> cur = startCls;
        while (cur != null) {
            try {
                Method[] methods = cur.getDeclaredMethods();
                for (int i = 0; i < methods.length; i++) {
                    Method m = methods[i];
                    Class<?>[] pts = m.getParameterTypes();
                    if ("executeCommand".equals(m.getName())
                            && pts.length == 2
                            && pts[0].isInstance(sender)
                            && pts[1] == String[].class) {
                        try {
                            m.setAccessible(true);
                            return m;
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            cur = cur.getSuperclass();
        }
        try {
            Method[] methods = startCls.getMethods();
            for (int i = 0; i < methods.length; i++) {
                Method m = methods[i];
                Class<?>[] pts = m.getParameterTypes();
                if ("executeCommand".equals(m.getName())
                        && pts.length == 2
                        && pts[0].isInstance(sender)
                        && pts[1] == String[].class) {
                    try {
                        m.setAccessible(true);
                        return m;
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void lockForgeLegacyScene(Object mc) {
        dispatchForgeServerCommands(
                mc,
                "gamemode creative @a",
                "gamerule doDaylightCycle false",
                "time set 6000",
                "weather clear 6000",
                "tp @a 0.5 200 0.5 0 15");
    }

    private static boolean dispatchForgeServerCommands(Object mc, final String... commands) {
        if (mc == null || commands == null || commands.length == 0) {
            return false;
        }
        final Object server = resolveForgeIntegratedServer(mc);
        if (server == null) {
            if (commands[0] != null && commands[0].startsWith("spark ")) {
                System.err.println(
                        "[OneClient-Diag] Premain Spark command failed: integrated server is null");
            }
            return false;
        }
        final Method sched =
                findRunnableOneArgMethod(server.getClass(), "func_152344_a", "addScheduledTask");
        if (sched == null) {
            if (commands[0] != null && commands[0].startsWith("spark ")) {
                System.err.println(
                        "[OneClient-Diag] Premain Spark command failed: addScheduledTask not found on "
                                + server.getClass().getName());
            }
            return false;
        }
        Runnable task =
                new Runnable() {
                    @Override
                    public void run() {
                        try {
                            Object cmdMgr = null;
                            Method getCmdMgr =
                                    findZeroArgMethod(
                                            server.getClass(), "func_71187_D", "getCommandManager");
                            if (getCmdMgr != null) {
                                cmdMgr = getCmdMgr.invoke(server, new Object[0]);
                            }
                            if (cmdMgr == null) {
                                cmdMgr =
                                        readFieldValue(
                                                server, "field_71321_q", "commandManager");
                            }
                            if (cmdMgr == null) {
                                if (commands[0] != null && commands[0].startsWith("spark ")) {
                                    System.err.println(
                                            "[OneClient-Diag] Premain Spark command failed: command manager is null");
                                }
                                return;
                            }
                            Method exec =
                                    findCommandMethod(
                                            cmdMgr.getClass(),
                                            server,
                                            "func_71556_a",
                                            "executeCommand");
                            if (exec == null) {
                                if (commands[0] != null && commands[0].startsWith("spark ")) {
                                    System.err.println(
                                            "[OneClient-Diag] Premain Spark command failed: executeCommand not found on "
                                                    + cmdMgr.getClass().getName());
                                }
                                return;
                            }
                            for (int i = 0; i < commands.length; i++) {
                                Object res = exec.invoke(cmdMgr, new Object[] {server, commands[i]});
                                if (commands[i] != null
                                        && commands[i].startsWith("spark ")
                                        && res instanceof Integer
                                        && ((Integer) res).intValue() == 0) {
                                    System.err.println(
                                            "[OneClient-Diag] Premain Spark command returned 0 matches: "
                                                    + commands[i]);
                                }
                            }
                        } catch (Throwable err) {
                            if (commands[0] != null && commands[0].startsWith("spark ")) {
                                System.err.println(
                                        "[OneClient-Diag] Premain Spark command threw: " + err);
                            }
                        }
                    }
                };
        try {
            sched.invoke(server, new Object[] {task});
            return true;
        } catch (Throwable err) {
            if (commands[0] != null && commands[0].startsWith("spark ")) {
                System.err.println(
                        "[OneClient-Diag] Premain Spark command schedule failed: " + err);
            }
            return false;
        }
    }

    private static Path resolveLatestLogPath(Object mc) {
        File baseDir = mc != null ? resolveGameDir(mc) : new File(".");
        Path primary = baseDir.toPath().resolve("logs").resolve("latest.log");
        if (Files.isRegularFile(primary)) {
            return primary;
        }
        return Paths.get("logs", "latest.log");
    }

    private static long getLatestLogSize(Object mc) {
        try {
            Path logPath = resolveLatestLogPath(mc);
            if (Files.isRegularFile(logPath)) {
                return Files.size(logPath);
            }
        } catch (Throwable ignored) {
        }
        return 0L;
    }

    private static boolean hasNewSparkUploadUrl(Object mc, long offset) {
        try {
            Path logPath = resolveLatestLogPath(mc);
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
            RandomAccessFile raf = new RandomAccessFile(logPath.toFile(), "r");
            try {
                raf.seek(start);
                raf.readFully(buf);
            } finally {
                raf.close();
            }
            String chunk = new String(buf, StandardCharsets.UTF_8);
            int pos = chunk.indexOf("https://spark.lucko.me/");
            while (pos >= 0) {
                int after = pos + "https://spark.lucko.me/".length();
                if (after < chunk.length()) {
                    char next = chunk.charAt(after);
                    if (!Character.isWhitespace(next)) {
                        return true;
                    }
                }
                pos = chunk.indexOf("https://spark.lucko.me/", pos + 1);
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static Object resolveForgeIntegratedServer(Object mc) {
        try {
            Method getSrv = findZeroArgMethod(mc.getClass(), "func_71401_C", "getIntegratedServer");
            if (getSrv != null) {
                Object srv = getSrv.invoke(mc, new Object[0]);
                if (srv != null) {
                    return srv;
                }
            }
        } catch (Throwable ignored) {
        }
        return readFieldValue(mc, "field_71437_Z", "theIntegratedServer");
    }

    private static Method findCommandMethod(
            Class<?> startCls, Object sender, String... methodNames) {
        for (int i = 0; i < methodNames.length; i++) {
            boolean requireIntReturn = "a".equals(methodNames[i]);
            Class<?> cur = startCls;
            while (cur != null) {
                try {
                    Method[] methods = cur.getDeclaredMethods();
                    for (int j = 0; j < methods.length; j++) {
                        Method m = methods[j];
                        Class<?>[] pts = m.getParameterTypes();
                        if (methodNames[i].equals(m.getName())
                                && pts.length == 2
                                && pts[0].isInstance(sender)
                                && pts[1] == String.class
                                && (!requireIntReturn || m.getReturnType() == int.class)) {
                            try {
                                m.setAccessible(true);
                                return m;
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
                cur = cur.getSuperclass();
            }
            try {
                Method[] methods = startCls.getMethods();
                for (int j = 0; j < methods.length; j++) {
                    Method m = methods[j];
                    Class<?>[] pts = m.getParameterTypes();
                    if (methodNames[i].equals(m.getName())
                            && pts.length == 2
                            && pts[0].isInstance(sender)
                            && pts[1] == String.class
                            && (!requireIntReturn || m.getReturnType() == int.class)) {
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

    private static Class<?> findLoadedMinecraftClass(Instrumentation inst) {
        if (inst == null) {
            return null;
        }
        try {
            Class<?>[] loaded = inst.getAllLoadedClasses();
            for (int i = 0; i < loaded.length; i++) {
                Class<?> c = loaded[i];
                if (c != null && "net.minecraft.client.Minecraft".equals(c.getName())) {
                    return c;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Object resolveMinecraftInstance(Instrumentation inst) {
        Class<?> mcCls = findLoadedMinecraftClass(inst);
        if (mcCls == null) {
            return null;
        }
        String[] getters = {"func_71410_x", "getMinecraft", "getInstance"};
        for (int i = 0; i < getters.length; i++) {
            try {
                Method m = mcCls.getMethod(getters[i]);
                Object val = m.invoke(null);
                if (val != null) {
                    return val;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static void tryAutoJoinForgeWorld(final Object mc, final String worldFolder) {
        final Method launchMethod =
                findLaunchIntegratedServerMethod(
                        mc.getClass(), "func_71371_a", "launchIntegratedServer");
        if (launchMethod == null) {
            System.err.println(
                    "[OneClient-Diag] Premain could not locate launchIntegratedServer on "
                            + mc.getClass().getName());
            return;
        }

        Runnable task =
                new Runnable() {
                    @Override
                    public void run() {
                        try {
                            System.out.println(
                                    "[OneClient-Diag] Premain auto-joining Forge world: "
                                            + worldFolder);
                            launchMethod.invoke(mc, new Object[] {worldFolder, worldFolder, null});
                        } catch (Throwable err) {
                            System.err.println(
                                    "[OneClient-Diag] Premain auto-join failed: " + err);
                        }
                    }
                };
        scheduleOnClientThread(mc, task);
    }

    private static boolean tryShutdownMinecraftOnClientThread(final Object mc) {
        if (mc == null) {
            return false;
        }
        final Method stopMethod = findZeroArgMethod(mc.getClass(), "func_71400_g", "shutdown");
        if (stopMethod == null) {
            return false;
        }
        Runnable task =
                new Runnable() {
                    @Override
                    public void run() {
                        try {
                            stopMethod.invoke(mc, new Object[0]);
                        } catch (Throwable ignored) {
                            System.exit(0);
                        }
                    }
                };
        return scheduleOnClientThread(mc, task);
    }

    private static boolean scheduleOnClientThread(Object mc, Runnable task) {
        Method sched = findRunnableOneArgMethod(mc.getClass(), "func_152344_a", "addScheduledTask");
        if (sched == null) {
            return false;
        }
        try {
            sched.invoke(mc, new Object[] {task});
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void disablePauseOnLostFocus(Object mc) {
        try {
            Object settings = readFieldValue(mc, "field_71474_y", "gameSettings");
            if (settings == null) {
                return;
            }
            Field pauseField = findAccessibleField(settings.getClass(), "field_82881_y", "pauseOnLostFocus");
            if (pauseField != null && pauseField.getBoolean(settings)) {
                pauseField.setBoolean(settings, false);
            }
        } catch (Throwable ignored) {
        }
    }

    private static File resolveGameDir(Object mc) {
        Object val = readFieldValue(mc, "field_71412_D", "mcDataDir");
        if (val instanceof File) {
            return (File) val;
        }
        return new File(".");
    }

    private static int readDebugFps(Object mc) {
        try {
            Method m = findZeroArgMethod(mc.getClass(), "func_175610_ah", "getDebugFPS");
            if (m != null) {
                Object val = m.invoke(null, new Object[0]);
                if (val instanceof Number) {
                    return ((Number) val).intValue();
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            Field f = findAccessibleField(mc.getClass(), "field_71470_ab", "debugFPS");
            if (f != null) {
                Object val = Modifier.isStatic(f.getModifiers()) ? f.get(null) : f.get(mc);
                if (val instanceof Number) {
                    return ((Number) val).intValue();
                }
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static Double readServerMspt(Object mc) {
        try {
            Object server = null;
            Method getSrv = findZeroArgMethod(mc.getClass(), "func_71401_C", "getIntegratedServer");
            if (getSrv != null) {
                server = getSrv.invoke(mc, new Object[0]);
            }
            if (server == null) {
                server = readFieldValue(mc, "field_71437_Z", "theIntegratedServer");
            }
            if (server == null) {
                return null;
            }
            Object raw = readFieldValue(server, "field_71311_j", "tickTimeArray");
            if (raw instanceof long[]) {
                long[] ticks = (long[]) raw;
                double sum = 0.0;
                int count = 0;
                for (int i = 0; i < ticks.length; i++) {
                    if (ticks[i] > 0L) {
                        sum += (double) ticks[i];
                        count++;
                    }
                }
                if (count > 0) {
                    return Double.valueOf((sum / count) / 1_000_000.0);
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Object readFieldValue(Object target, String... names) {
        Field f = findAccessibleField(target.getClass(), names);
        if (f == null) {
            return null;
        }
        try {
            return f.get(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field findAccessibleField(Class<?> cls, String... names) {
        for (int i = 0; i < names.length; i++) {
            try {
                Field pub = cls.getField(names[i]);
                pub.setAccessible(true);
                return pub;
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable ignored) {
            }
            Class<?> cur = cls;
            while (cur != null) {
                try {
                    Field f = cur.getDeclaredField(names[i]);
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

    private static Method findZeroArgMethod(Class<?> startCls, String... methodNames) {
        for (int i = 0; i < methodNames.length; i++) {
            Class<?> cur = startCls;
            while (cur != null) {
                try {
                    Method m = cur.getDeclaredMethod(methodNames[i], new Class<?>[0]);
                    m.setAccessible(true);
                    return m;
                } catch (NoSuchMethodException ignored) {
                    cur = cur.getSuperclass();
                } catch (Throwable ignored) {
                    break;
                }
            }
        }
        return null;
    }

    private static Method findRunnableOneArgMethod(Class<?> startCls, String... methodNames) {
        for (int i = 0; i < methodNames.length; i++) {
            Class<?> cur = startCls;
            while (cur != null) {
                Method[] methods = cur.getDeclaredMethods();
                for (int j = 0; j < methods.length; j++) {
                    Method m = methods[j];
                    Class<?>[] pts = m.getParameterTypes();
                    if (methodNames[i].equals(m.getName())
                            && pts.length == 1
                            && pts[0] == Runnable.class) {
                        try {
                            m.setAccessible(true);
                            return m;
                        } catch (Throwable ignored) {
                        }
                    }
                }
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    private static Method findLaunchIntegratedServerMethod(
            Class<?> startCls, String... methodNames) {
        for (int i = 0; i < methodNames.length; i++) {
            Class<?> cur = startCls;
            while (cur != null) {
                Method[] methods = cur.getDeclaredMethods();
                for (int j = 0; j < methods.length; j++) {
                    Method m = methods[j];
                    Class<?>[] pts = m.getParameterTypes();
                    if (methodNames[i].equals(m.getName())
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
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    private static void writeFallbackTelemetry(
            Config cfg,
            Object mc,
            long peakHeapBytes,
            long maxGcDeltaMs,
            Double avgFps,
            Double msptAvg) {
        try {
            File baseDir = mc != null ? resolveGameDir(mc) : new File(".");
            Path outPath = baseDir.toPath().resolve("oneclient_diag_telemetry.json");
            if (Files.isRegularFile(outPath)) {
                return;
            }

            Long peakHeapMb =
                    peakHeapBytes > 0L ? Long.valueOf(peakHeapBytes / (1024L * 1024L)) : null;

            List<String> f3Lines = new ArrayList<String>();
            f3Lines.add(
                    "Java: "
                            + System.getProperty("java.version", "unknown")
                            + " ("
                            + System.getProperty("os.arch", "unknown")
                            + ")");
            try {
                MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
                long usedMb = heap.getUsed() / (1024L * 1024L);
                long maxMb = heap.getMax() / (1024L * 1024L);
                f3Lines.add(
                        "Mem: "
                                + usedMb
                                + " / "
                                + maxMb
                                + " MiB (Peak: "
                                + (peakHeapMb == null ? usedMb : peakHeapMb.longValue())
                                + " MiB)");
            } catch (Throwable ignored) {
            }
            if (avgFps != null) {
                f3Lines.add(String.format(Locale.ROOT, "Debug FPS Avg: %.1f", avgFps));
            }
            if (msptAvg != null) {
                f3Lines.add(
                        String.format(
                                Locale.ROOT, "Integrated Server Avg MSPT: %.2f ms", msptAvg));
            }

            StringBuilder sb = new StringBuilder();
            sb.append("{\n");
            sb.append("  \"pass_id\": \"").append(escapeJson(cfg.passId)).append("\",\n");
            sb.append("  \"frames_sampled\": null,\n");
            sb.append("  \"avg_fps\": ")
                    .append(avgFps == null ? "null" : String.format(Locale.ROOT, "%.2f", avgFps))
                    .append(",\n");
            sb.append("  \"one_percent_low_fps\": null,\n");
            sb.append("  \"zero_point_one_percent_low_fps\": null,\n");
            sb.append("  \"frame_time_p95_ms\": null,\n");
            sb.append("  \"frame_time_p99_ms\": null,\n");
            sb.append("  \"stutter_count_33ms\": null,\n");
            sb.append("  \"stutter_count_50ms\": null,\n");
            sb.append("  \"mspt_avg\": ")
                    .append(msptAvg == null ? "null" : String.format(Locale.ROOT, "%.2f", msptAvg))
                    .append(",\n");
            sb.append("  \"gc_pause_ms_max\": ")
                    .append(String.format(Locale.ROOT, "%.2f", Double.valueOf((double) maxGcDeltaMs)))
                    .append(",\n");
            sb.append("  \"peak_heap_mb\": ")
                    .append(peakHeapMb == null ? "null" : peakHeapMb.toString())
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
        } catch (Throwable err) {
            System.err.println("[OneClient-Diag] Premain telemetry write failed: " + err);
        }
    }

    private static long readTotalGcMillis() {
        long sum = 0L;
        try {
            for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
                long t = bean.getCollectionTime();
                if (t > 0L) {
                    sum += t;
                }
            }
        } catch (Throwable ignored) {
        }
        return sum;
    }

    private static final class Config {
        boolean active;
        String passId = "unknown";
        int warmupSecs = 15;
        int durationSecs = 30;
        String autoJoinWorld = "";
    }

    private static Config loadConfig() {
        Config cfg = new Config();
        String propActive = System.getProperty("oneclient.diag.active", "");
        String propPass = System.getProperty("oneclient.diag.passId", "");
        String propWarmup = System.getProperty("oneclient.diag.warmupSecs", "");
        String propDuration = System.getProperty("oneclient.diag.durationSecs", "");
        String propAutoJoin = System.getProperty("oneclient.diag.autoJoinWorld", "");

        if ("true".equalsIgnoreCase(propActive.trim())) {
            cfg.active = true;
        }
        if (!propPass.trim().isEmpty()) {
            cfg.passId = propPass.trim();
        }
        if (!propAutoJoin.trim().isEmpty()) {
            cfg.autoJoinWorld = propAutoJoin.trim();
        }
        cfg.warmupSecs = parsePositiveInt(propWarmup, cfg.warmupSecs);
        cfg.durationSecs = parsePositiveInt(propDuration, cfg.durationSecs);

        try {
            Path cfgFile = Paths.get("config", "oneclient_diag_bench.json");
            if (Files.isRegularFile(cfgFile)) {
                String json = new String(Files.readAllBytes(cfgFile), StandardCharsets.UTF_8);
                if (!cfg.active && json.contains("\"active\": true")) {
                    cfg.active = true;
                }
                if ("unknown".equals(cfg.passId)) {
                    String parsedPass = matchJsonString(json, "pass_id");
                    if (parsedPass != null && !parsedPass.isEmpty()) {
                        cfg.passId = parsedPass;
                    }
                }
                if (propWarmup.isEmpty()) {
                    Integer w = matchJsonInt(json, "warmup_secs");
                    if (w != null && w.intValue() >= 0) {
                        cfg.warmupSecs = w.intValue();
                    }
                }
                if (propDuration.isEmpty()) {
                    Integer d = matchJsonInt(json, "sample_duration_secs");
                    if (d != null && d.intValue() > 0) {
                        cfg.durationSecs = d.intValue();
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        if (cfg.autoJoinWorld.isEmpty()) {
            try {
                Path ajFile = Paths.get("config", "oneclient_diag_autojoin.json");
                if (Files.isRegularFile(ajFile)) {
                    String json = new String(Files.readAllBytes(ajFile), StandardCharsets.UTF_8);
                    String wf = matchJsonString(json, "world_folder");
                    if (wf != null && !wf.trim().isEmpty()) {
                        cfg.autoJoinWorld = wf.trim();
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return cfg;
    }

    private static int parsePositiveInt(String raw, int fallback) {
        if (raw == null || raw.trim().isEmpty()) {
            return fallback;
        }
        try {
            int val = Integer.parseInt(raw.trim());
            return val > 0 ? val : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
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
                    if (c >= 0x20) {
                        sb.append(c);
                    }
                    break;
            }
        }
        return sb.toString();
    }
}
