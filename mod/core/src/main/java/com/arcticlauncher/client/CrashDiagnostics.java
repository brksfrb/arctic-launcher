package com.arcticlauncher.client;

import java.util.Map;
import java.util.logging.*;

/** Java 8 compatible: never replaces the security manager or intercepts game control flow. */
public final class CrashDiagnostics {
    // Minecraft redirects System.err into Log4j, which shuts down concurrently with hooks.
    // Keep the original OS stderr so shutdown stacks cannot disappear with the logger.
    private static final java.io.PrintStream OUT = new java.io.PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.err), true);
    private static final String PREFIX = "[Arctic diagnostics] "; // i18n-ignore: log
    private static final java.nio.file.Path HANG_FILE = java.nio.file.Paths.get(System.getProperty("arctic.diagnostics.hangFile", "arctic-hang.txt")).toAbsolutePath();
    private static volatile long progress;
    private static long startProgress;
    private static volatile boolean started;
    private static volatile boolean stopped;
    private static volatile boolean hung;
    /** nanoTime of the latest crash report; 0 when none (a real nanoTime of exactly 0 is not worth handling). */
    private static volatile long crashingAt;
    /** How long after a crash report the game counts as crashing; a non-fatal report must not end freeze dumps for good. */
    static final long CRASHING_WINDOW_NANOS = 120_000_000_000L;
    /** Holds the nanoTime of the latest crash report; a javaagent and Fabric can see separate copies of this class. */
    static final String CRASHING_PROPERTY = "arctic.diagnostics.crashing";
    /** Test seam: the clock. */
    static volatile java.util.function.LongSupplier clock = new java.util.function.LongSupplier() {
        public long getAsLong() {
            return System.nanoTime();
        }
    };
    /** Test seam: the all-threads dump. */
    static volatile java.util.function.Supplier<Map<Thread, StackTraceElement[]>> allThreads = new java.util.function.Supplier<Map<Thread, StackTraceElement[]>>() {
        public Map<Thread, StackTraceElement[]> get() {
            return Thread.getAllStackTraces();
        }
    };
    private static Logger logger;
    private CrashDiagnostics() {}

    /**
     * Minecraft has started handling a crash (a crash report is being built). Every thread dump
     * is a JVM safepoint operation, and one taken while the game is crashing and gathering system
     * info has crashed the JVM natively (crash #1085), hiding the real Java exception. For
     * {@link #CRASHING_WINDOW_NANOS} after the latest report no all-threads dump or all-thread
     * query runs. Never throws.
     */
    public static void crashing() {
        long now = clock.getAsLong();
        crashingAt = now;
        try {
            System.setProperty(CRASHING_PROPERTY, Long.toString(now));
        } catch (Throwable ignored) { }
    }

    public static boolean isCrashing() {
        long at = crashingAt;
        try {
            String shared = System.getProperty(CRASHING_PROPERTY);
            if (shared != null) {
                long other = Long.parseLong(shared);
                // Same JVM, same clock; the copy that saw the report last wins.
                if (at == 0 || other - at > 0) at = other;
            }
        } catch (Throwable ignored) { }
        return at != 0 && clock.getAsLong() - at < CRASHING_WINDOW_NANOS;
    }

    /** Test hook: forget any crash report. */
    static void resetCrashing() {
        crashingAt = 0;
        System.clearProperty(CRASHING_PROPERTY);
    }

    /** The hang dump's other-threads section; a note instead while the game is crashing. */
    static void otherThreads(java.io.PrintWriter dump, Thread clientThread) {
        Map<Thread, StackTraceElement[]> all = null;
        try {
            all = allStackTraces();
        } catch (Throwable ignored) { }
        if (all == null) {
            dump.println(PREFIX + "other threads skipped (game is crashing or dump failed)"); // i18n-ignore
            return;
        }
        for (Map.Entry<Thread, StackTraceElement[]> entry : all.entrySet()) {
            if (entry.getKey() == clientThread) continue;
            dump.println(PREFIX + "thread \"" + entry.getKey().getName() + "\" " + entry.getKey().getState());
            for (StackTraceElement frame : entry.getValue()) dump.println("    at " + frame);
        }
    }

    /** Every thread's stack, or null while the game is crashing (see {@link #crashing()}). */
    static Map<Thread, StackTraceElement[]> allStackTraces() {
        if (isCrashing()) return null;
        return allThreads.get();
    }

    public static synchronized void install() {
        // A javaagent and Fabric can see separate copies of core classes.
        if (System.getProperty("arctic.diagnostics.installed") != null) return;
        System.setProperty("arctic.diagnostics.installed", "true");
        final String identity = identity();
        // Written at install so a missing "shutdown hook ran" line later means the hook was armed
        // and the JVM ended without a normal shutdown (native abort or an external kill).
        OUT.println(PREFIX + "exit trace installed; " + identity + "; max heap=" + (Runtime.getRuntime().maxMemory() / (1024 * 1024)) + " MB"); // i18n-ignore
        OUT.flush();
        Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
            public void run() {
                OUT.println(PREFIX + "shutdown hook ran; " + identity + "; minecraft stop started=" + System.getProperty("arctic.diagnostics.stopping", "false") + "; minecraft stop complete=" + System.getProperty("arctic.diagnostics.stopped", "false")); // i18n-ignore
                Map<Thread, StackTraceElement[]> all = allStackTraces();
                if (all == null) {
                    OUT.println(PREFIX + "game was crashing; thread dump skipped"); // i18n-ignore
                    all = java.util.Collections.emptyMap();
                }
                for (Map.Entry<Thread, StackTraceElement[]> entry : all.entrySet()) {
                    boolean exiting = false;
                    for (StackTraceElement frame : entry.getValue()) {
                        if ((frame.getClassName().equals("java.lang.Runtime") && frame.getMethodName().equals("exit"))
                                || frame.getClassName().equals("java.lang.Shutdown")) exiting = true;
                    }
                    if (exiting) printStack("exit thread " + entry.getKey().getName(), entry.getValue()); // i18n-ignore
                }
                OUT.flush();
            }
        }, "Arctic exit trace"));
        try {
            logger = Logger.getLogger("java.lang.Runtime");
            logger.setLevel(Level.FINE);
            logger.addHandler(new Handler() {
                { setLevel(Level.ALL); }
                public void publish(LogRecord record) {
                    OUT.println(PREFIX + "exit " + java.text.MessageFormat.format(record.getMessage(), record.getParameters() == null ? new Object[0] : record.getParameters()));
                    if (record.getThrown() != null) {
                        OUT.println(PREFIX + record.getThrown());
                        printStack("exit stack", record.getThrown().getStackTrace()); // i18n-ignore
                    }
                    OUT.flush();
                }
                public void flush() { OUT.flush(); }
                public void close() {}
            });
        } catch (RuntimeException ignored) { }
    }

    /** "pid=N launch=ID": which process and which launch printed a line. Never contains account data. */
    static String identity() {
        String launch = System.getProperty("arctic.launch.id", "unknown");
        return "pid=" + pid() + " launch=" + launch.replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    private static String pid() {
        try {
            Object handle = Class.forName("java.lang.ProcessHandle").getMethod("current").invoke(null);
            return String.valueOf(handle.getClass().getMethod("pid").invoke(handle));
        } catch (Throwable ignored) { }
        try {
            String name = java.lang.management.ManagementFactory.getRuntimeMXBean().getName();
            int at = name.indexOf('@');
            if (at > 0) return name.substring(0, at);
        } catch (Throwable ignored) { }
        return "unknown";
    }

    private static void printStack(String label, StackTraceElement[] stack) {
        OUT.println(PREFIX + label);
        if (label.startsWith("exit")) {
            for (StackTraceElement frame : stack) {
                String name = frame.getClassName();
                if (name.startsWith("java.") || name.startsWith("sun.") || name.startsWith("jdk.")) continue;
                OUT.println(PREFIX + "exit caller " + (name.startsWith("net.minecraft.") ? "vanilla " : "other ") + frame); // i18n-ignore
                break;
            }
        }
        for (StackTraceElement frame : stack) OUT.println(PREFIX + "    at " + frame);
    }

    /** Called once when the client starts; no watchdog work runs on the render thread. */
    public static synchronized void start() {
        if (started) return;
        started = true;
        install();
        progress = System.nanoTime();
        startProgress = progress;
        final Thread clientThread = Thread.currentThread();
        Thread watcher = new Thread(new Runnable() {
            public void run() {
                long dumped = 0;
                long dumpedProgress = 0;
                boolean hasDump = false;
                while (!stopped) {
                    try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
                    long last = progress;
                    long now = System.nanoTime();
                    if (hasDump && last != dumpedProgress) hasDump = false;
                    synchronized (CrashDiagnostics.class) {
                        if (last == progress && last != 0 && now - last >= 30_000_000_000L && (!hasDump || now - dumped >= 300_000_000_000L)) {
                            hung = true;
                            dumped = now;
                            dumpedProgress = last;
                            hasDump = true;
                            java.io.StringWriter buffer = new java.io.StringWriter();
                            java.io.PrintWriter dump = new java.io.PrintWriter(buffer);
                            dump.println(PREFIX + "hang begin; no render progress for " + ((now - last) / 1_000_000) + " ms"); // i18n-ignore
                            dump.println(PREFIX + "thread \"" + clientThread.getName() + "\" " + clientThread.getState());
                            if (isCrashing()) dump.println(PREFIX + "stack skipped while the game is crashing"); // i18n-ignore
                            else for (StackTraceElement frame : clientThread.getStackTrace()) dump.println("    at " + frame);
                            otherThreads(dump, clientThread);
                            dump.println(PREFIX + "hang end"); // i18n-ignore
                            dump.flush();
                            OUT.print(buffer.toString());
                            OUT.flush();
                            try {
                                java.nio.file.Path target = HANG_FILE;
                                java.nio.file.Path temporary = target.resolveSibling(target.getFileName().toString() + ".tmp");
                                java.nio.file.Files.write(temporary, buffer.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                                java.nio.file.Files.move(temporary, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                            } catch (java.io.IOException ignored) { }

                        }
                    }
                }
            }
        }, "Arctic hang watchdog"); // i18n-ignore
        watcher.setDaemon(true);
        watcher.start();
        java.io.File freezeDir = HANG_FILE.resolveSibling("logs").resolve("arctic-freezes").toFile();
        FreezeWatchdog.start(clientThread, freezeDir);
        ServerTickWatchdog.start(clientThread, freezeDir);
        OUT.println(PREFIX + "client watchdogs started; " + identity()); // i18n-ignore: diagnostics
    }

    public static void serverTickStart() {
        ServerTickWatchdog.tickStart();
    }

    public static void serverTickEnd() {
        ServerTickWatchdog.tickEnd();
    }

    static boolean stopped() {
        return stopped;
    }

    /** The client thread's last frame timestamp (System.nanoTime), 0 before the first frame. */
    static long progressNanos() {
        // Before the first frame (game still loading) there is no client heartbeat to judge.
        long p = progress;
        return p == startProgress ? 0 : p;
    }

    /** One timestamp write per frame, including paused menus. */
    public static void frame() {
        if (!started) start();
        progress = System.nanoTime();
        FreezeWatchdog.devFrame();
        if (hung) {
            synchronized (CrashDiagnostics.class) {
                if (hung) {
                    hung = false;
                    String recovered = PREFIX + "hang recovered; render progress resumed\n";
                    OUT.print(recovered);
                    try {
                        java.nio.file.Files.write(HANG_FILE,
                                recovered.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                                java.nio.file.StandardOpenOption.APPEND);
                    } catch (java.io.IOException ignored) { }
                    OUT.flush();
                }
            }
        }
    }

    public static void stopStarted() {
        System.setProperty("arctic.diagnostics.stopping", "true");
        OUT.println(PREFIX + "minecraft stop started");
    }

    public static void stopComplete() {
        stopped = true;
        System.setProperty("arctic.diagnostics.stopped", "true");
        OUT.println(PREFIX + "minecraft stop complete");
    }
}
