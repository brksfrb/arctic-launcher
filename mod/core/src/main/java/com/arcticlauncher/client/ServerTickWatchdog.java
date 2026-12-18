package com.arcticlauncher.client;

import java.io.File;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Watches integrated-server ticks independently of the render heartbeat. */
final class ServerTickWatchdog {
    static final long LONG_TICK = TimeUnit.SECONDS.toNanos(10);
    private static final long COOLDOWN = TimeUnit.SECONDS.toNanos(30);
    private static final String FATAL_WARNING = "server watchdog warning"; // i18n-ignore
    private static Thread server;
    private static volatile long tick;
    private static FinishedTick finished;
    private static FreezeWatchdog.Freeze watchdogWarning;
    private static FreezeWatchdog.Watch warningOutput;
    private static final AtomicReference<Warning> warning = new AtomicReference<>();

    private ServerTickWatchdog() {}

    private static final class Warning {
        final Thread server;
        final String reason;

        Warning(Thread server, String reason) {
            this.server = server;
            this.reason = reason;
        }
    }

    private static final class FinishedTick {
        final Thread server;
        final long start, end;

        FinishedTick(Thread server, long start, long end) {
            this.server = server;
            this.start = start;
            this.end = end;
        }
    }

    static synchronized void tickStart() {
        finishWarning(System.nanoTime());
        server = Thread.currentThread();
        tick = System.nanoTime();
    }

    static synchronized void tickEnd() {
        if (server != Thread.currentThread()) return;
        long now = System.nanoTime();
        if (longTick(tick, now)) finished = new FinishedTick(server, tick, now);
        tick = 0;
        finishWarning(now);
    }

    private static void finishWarning(long now) {
        if (watchdogWarning == null) return;
        watchdogWarning.end = now;
        warningOutput.write(watchdogWarning, true);
        watchdogWarning = null;
        warningOutput = null;
    }

    static boolean longTick(long start, long now) {
        return start != 0 && now - start >= LONG_TICK;
    }

    static void warn(String message, FreezeWatchdog.Watch output) {
        String reason = warningReason(message);
        if (reason == null) return;
        Thread target;
        long active;
        synchronized (ServerTickWatchdog.class) {
            target = server;
            active = tick;
        }
        if (!FATAL_WARNING.equals(reason)) {
            warning.compareAndSet(null, new Warning(target, reason));
            return;
        }

        // This log call may be followed immediately by Runtime.halt.
        long now = System.nanoTime();
        FreezeWatchdog.Freeze sample = output.begin(active == 0 ? now : active, false);
        // Keep the fatal capture independent of any concurrent sampler rewrite.
        sample.name = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss-SSS")
                .format(new java.util.Date()) + "-" + Thread.currentThread().getId() + "-watchdog-server";
        sample.serverTrigger = reason;
        captureThreads(sample, target, output.client, true);
        synchronized (ServerTickWatchdog.class) {
            if (active == 0 || target != server || active != tick || !target.isAlive()) {
                sample.end = System.nanoTime();
                output.write(sample, true);
            } else {
                if (watchdogWarning != null) sample.name = watchdogWarning.name;
                if (output.write(sample, false)) {
                    watchdogWarning = sample;
                    warningOutput = output;
                    output.prune();
                }
            }
        }
    }

    static String warningReason(String message) {
        // Keep a fixed diagnostic label, never copy arbitrary log content into the snapshot.
        if (message.startsWith("Can't keep up!")) return "server fell behind"; // i18n-ignore
        if (message.startsWith("A single server tick took ") || message.startsWith("A single server tick has taken ")) {
            return FATAL_WARNING;
        }
        return null;
    }

    static void start(Thread client, File dir) {
        FreezeWatchdog.Watch output = new FreezeWatchdog.Watch(client, dir);
        try {
            ServerWarningAppender.install(output);
        } catch (LinkageError unavailable) {
            // Tick timing is independent of Log4j.
        }
        Thread watcher = new Thread(() -> watch(output), "Arctic server tick watchdog"); // i18n-ignore
        watcher.setDaemon(true);
        watcher.start();
    }

    private static void watch(FreezeWatchdog.Watch output) {
        FreezeWatchdog.Freeze freeze = null;
        Thread watchedServer = null;
        Thread lastWarningServer = null;
        long lastWarningCapture = 0;
        long nextWrite = 0;
        while (!CrashDiagnostics.stopped()) {
            try {
                Thread.sleep(250);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return;
            }
            try {
                Thread target;
                long active;
                FinishedTick ended;
                synchronized (ServerTickWatchdog.class) {
                    target = server;
                    active = tick;
                    ended = finished;
                    finished = null;
                }
                long now = System.nanoTime();
                Warning signal = warning.getAndSet(null);
                if (freeze != null && (target != watchedServer || active != freeze.beat || !target.isAlive())) {
                    if (ended != null && ended.server == watchedServer && ended.start == freeze.beat) {
                        freeze.end = ended.end;
                        ended = null;
                    } else {
                        freeze.end = now;
                    }
                    freeze.gcAfter = output.gc();
                    freeze.heapAfter = output.heap();
                    output.write(freeze, true);
                    freeze = null;
                }
                if (ended != null) {
                    writeFinished(output, ended);
                }
                Thread warned = signal != null && signal.server != null ? signal.server : target;
                if (freeze != null) {
                    if (signal != null && warned == watchedServer) {
                        freeze.serverTrigger = signal.reason;
                        captureThreads(freeze, watchedServer, output.client, false);
                        output.write(freeze, false);
                        nextWrite = now + FreezeWatchdog.REWRITE_NANOS;
                        signal = null;
                    } else if (now >= nextWrite) {
                        freeze.add(FreezeWatchdog.stackOf(watchedServer), watchedServer.getState());
                        output.write(freeze, false);
                        nextWrite = now + FreezeWatchdog.REWRITE_NANOS;
                    }
                } else if (longTick(active, now) && target.isAlive()) {
                    FreezeWatchdog.Freeze sample = output.begin(active);
                    sample.name += "-server";
                    sample.serverTrigger = "server tick exceeded 10 seconds"; // i18n-ignore
                    captureThreads(sample, target, output.client, false);
                    if (warned == target) signal = null;
                    synchronized (ServerTickWatchdog.class) {
                        if (finished != null && finished.server == target && finished.start == active) {
                            ended = finished;
                            finished = null;
                        } else {
                            ended = null;
                        }
                    }
                    if (ended != null) {
                        writeFinished(output, ended);
                    } else if (output.write(sample, false)) {
                        freeze = sample;
                        watchedServer = target;
                        nextWrite = now + FreezeWatchdog.REWRITE_NANOS;
                    }
                }
                if (signal != null) {
                    if (lastWarningCapture != 0 && lastWarningServer == warned
                            && now - lastWarningCapture < COOLDOWN) continue;
                    FreezeWatchdog.Freeze sample = output.begin(now);
                    sample.name += "-server";
                    sample.serverTrigger = signal.reason;
                    captureThreads(sample, warned, output.client, false);
                    if (output.write(sample, true)) {
                        lastWarningCapture = now;
                        lastWarningServer = warned;
                    }
                }
            } catch (RuntimeException ignored) {
                // Diagnostics must not interfere with the game.
            }
        }
    }

    private static void writeFinished(FreezeWatchdog.Watch output, FinishedTick ended) {
        FreezeWatchdog.Freeze sample = output.begin(ended.start, false);
        sample.name += "-server";
        sample.end = ended.end;
        sample.serverTrigger = String.format(java.util.Locale.ROOT, "server tick took %.2f s", // i18n-ignore
                (ended.end - ended.start) / 1e9);
        output.write(sample, true);
    }

    private static void captureThreads(FreezeWatchdog.Freeze sample, Thread target, Thread client,
                                       boolean fatal) {
        StackTraceElement[] stack = target == null ? new StackTraceElement[0] : FreezeWatchdog.stackOf(target);
        if (target != null) sample.add(stack, target.getState());
        sample.pairedThreads = pairedThreads(target, stack, client);
        if (target != null) {
            sample.blocked = fatal ? FreezeWatchdog.waitedOn(target.getId())
                    : FreezeWatchdog.blockedOn(target.getId());
        }
    }

    static String pairedThreads(Thread server, StackTraceElement[] stack, Thread client) {
        StringBuilder text = new StringBuilder();
        if (server == null) {
            text.append("thread \"Server thread\" unavailable\n"); // i18n-ignore
        } else {
            appendStack(text, server, stack, 60);
        }
        appendStack(text, client, FreezeWatchdog.stackOf(client), 60);
        return text.toString();
    }

    private static void appendStack(StringBuilder text, Thread thread, StackTraceElement[] stack, int depth) {
        text.append("thread \"").append(thread.getName()).append("\" ").append(thread.getState()).append('\n');
        for (int i = 0; i < stack.length && i < depth; i++) text.append("    at ").append(stack[i]).append('\n');
    }
}
