package com.arcticlauncher.client;

import java.io.File;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Watches integrated-server ticks independently of the render heartbeat. */
final class ServerTickWatchdog {
    static final long LONG_TICK = TimeUnit.SECONDS.toNanos(10);
    private static final long COOLDOWN = TimeUnit.SECONDS.toNanos(30);
    private static final String FATAL_WARNING = "server watchdog warning"; // i18n-ignore
    private static volatile Thread server;
    private static volatile long tick;
    private static final AtomicReference<Warning> warning = new AtomicReference<>();

    private ServerTickWatchdog() {}

    private static final class Warning {
        final Thread server;
        final String reason;

        Warning(Thread server, String reason) {
            this.server = server;
            this.reason = reason;
        }

        boolean fatal() {
            return FATAL_WARNING.equals(reason);
        }
    }

    static synchronized void tickStart() {
        Thread current = Thread.currentThread();
        if (server != current) {
            tick = 0;
            warning.set(null);
            server = current;
        }
        tick = System.nanoTime();
    }

    static synchronized void tickEnd() {
        if (server == Thread.currentThread()) tick = 0;
    }

    static boolean longTick(long start, long now) {
        return start != 0 && now - start >= LONG_TICK;
    }

    static void warn(String message) {
        String reason = warningReason(message);
        if (reason != null) queueWarning(reason);
    }

    private static synchronized void queueWarning(String reason) {
        Thread target = server;
        if (target == null || !target.isAlive()) return;
        Warning signal = new Warning(target, reason);
        warning.getAndUpdate(pending -> pending == null || (signal.fatal() && !pending.fatal())
                ? signal : pending);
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
        try {
            ServerWarningAppender.install();
        } catch (LinkageError unavailable) {
            // Tick timing is independent of Log4j.
        }
        Thread watcher = new Thread(() -> watch(client, dir), "Arctic server tick watchdog"); // i18n-ignore
        watcher.setDaemon(true);
        watcher.start();
    }

    private static void watch(Thread client, File dir) {
        FreezeWatchdog.Watch output = new FreezeWatchdog.Watch(client, dir);
        FreezeWatchdog.Freeze freeze = null;
        long watchedTick = 0;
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
                Thread target = server;
                long active = tick;
                long now = System.nanoTime();
                Warning signal = warning.get();
                if (signal != null && (signal.server != server || !signal.server.isAlive())) {
                    warning.compareAndSet(signal, null);
                    signal = null;
                }
                if (target != server) continue;
                if (freeze != null && (target != watchedServer || active != watchedTick || !target.isAlive())) {
                    freeze.end = now;
                    freeze.gcAfter = output.gc();
                    freeze.heapAfter = output.heap();
                    output.write(freeze, true);
                    freeze = null;
                }
                if (target == null || !target.isAlive()) continue;
                if (signal != null && signal.server != target) signal = null;
                if (signal != null && !signal.fatal() && (freeze != null
                        || (lastWarningServer == target && now - lastWarningCapture < COOLDOWN))) {
                    warning.compareAndSet(signal, null);
                    signal = null;
                }
                if (freeze != null) {
                    if (signal != null || now >= nextWrite) {
                        if (signal != null) freeze.serverTrigger = signal.reason;
                        freeze.add(target.getStackTrace(), target.getState());
                        if (output.write(freeze, false) && signal != null) warning.compareAndSet(signal, null);
                        nextWrite = now + FreezeWatchdog.REWRITE_NANOS;
                    }
                    continue;
                }
                boolean slow = longTick(active, now);
                if (!slow && signal == null) continue;
                StackTraceElement[] stack = target.getStackTrace();
                // A tick can finish while the JVM is collecting our stack.
                boolean ongoing = slow && active == tick && target == server && target.isAlive();
                if (target != server || !target.isAlive() || (!ongoing && signal == null)) continue;
                FreezeWatchdog.Freeze sample = output.begin(ongoing ? active : now);
                sample.name += "-server";
                sample.serverTrigger = signal != null && (!ongoing || signal.fatal())
                        ? signal.reason : "server tick exceeded 10 seconds"; // i18n-ignore
                sample.add(stack, target.getState());
                sample.pairedThreads = pairedThreads(target, stack, client);
                sample.blocked = FreezeWatchdog.blockedOn(target.getId());
                if (!output.write(sample, !ongoing)) continue;
                if (signal != null) {
                    warning.compareAndSet(signal, null);
                    if (!ongoing && !signal.fatal()) {
                        lastWarningCapture = now;
                        lastWarningServer = target;
                    }
                }
                if (ongoing) {
                    freeze = sample;
                    watchedTick = active;
                    watchedServer = target;
                    nextWrite = now + FreezeWatchdog.REWRITE_NANOS;
                }
            } catch (RuntimeException ignored) {
                // Diagnostics must not interfere with the game.
            }
        }
    }

    static String pairedThreads(Thread server, StackTraceElement[] stack, Thread client) {
        StringBuilder text = new StringBuilder();
        appendStack(text, server, stack, 60);
        appendStack(text, client, client.getStackTrace(), 60);
        return text.toString();
    }

    private static void appendStack(StringBuilder text, Thread thread, StackTraceElement[] stack, int depth) {
        text.append("thread \"").append(thread.getName()).append("\" ").append(thread.getState()).append('\n');
        for (int i = 0; i < stack.length && i < depth; i++) text.append("    at ").append(stack[i]).append('\n');
    }
}
