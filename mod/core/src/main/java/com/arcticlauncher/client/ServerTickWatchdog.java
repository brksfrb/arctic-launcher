package com.arcticlauncher.client;

import java.io.File;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Watches integrated-server ticks independently of the render heartbeat. */
final class ServerTickWatchdog {
    static final long LONG_TICK = TimeUnit.SECONDS.toNanos(10);
    private static final long COOLDOWN = TimeUnit.SECONDS.toNanos(30);
    private static volatile Thread server;
    private static volatile long tick;
    private static final AtomicReference<String> warning = new AtomicReference<>();

    private ServerTickWatchdog() {}

    static void tickStart() {
        server = Thread.currentThread();
        tick = System.nanoTime();
    }

    static void tickEnd() {
        tick = 0;
    }

    static boolean longTick(long start, long now) {
        return start != 0 && now - start >= LONG_TICK;
    }

    static void warn(String message) {
        String reason = warningReason(message);
        if (reason != null) warning.compareAndSet(null, reason);
    }

    static String warningReason(String message) {
        // Keep a fixed diagnostic label, never copy arbitrary log content into the snapshot.
        if (message.startsWith("Can't keep up!")) return "server fell behind"; // i18n-ignore
        if (message.startsWith("A single server tick took ") || message.startsWith("A single server tick has taken ")) {
            return "server watchdog warning"; // i18n-ignore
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
                long active = tick;
                long now = System.nanoTime();
                if (freeze != null && (active != watchedTick || !server.isAlive())) {
                    freeze.end = now;
                    freeze.gcAfter = output.gc();
                    freeze.heapAfter = output.heap();
                    output.write(freeze, true);
                    freeze = null;
                }
                if (freeze != null) {
                    if (now >= nextWrite) {
                        freeze.add(server.getStackTrace(), server.getState());
                        output.write(freeze, false);
                        nextWrite = now + FreezeWatchdog.REWRITE_NANOS;
                    }
                    continue;
                }
                boolean slow = longTick(active, now);
                String signal = warning.get();
                if (lastWarningCapture != 0 && now - lastWarningCapture < COOLDOWN) signal = null;
                if (!slow && signal == null) continue;
                Thread target = server;
                if (target == null || !target.isAlive()) target = findServer();
                if (target == null) continue;
                StackTraceElement[] stack = target.getStackTrace();
                // A tick can finish while the JVM is collecting our stack.
                boolean ongoing = slow && active == tick && target == server && target.isAlive();
                if (!ongoing && signal == null) continue;
                FreezeWatchdog.Freeze sample = output.begin(ongoing ? active : now);
                sample.name += "-server";
                sample.serverTrigger = ongoing ? "server tick exceeded 10 seconds" : signal; // i18n-ignore
                sample.add(stack, target.getState());
                sample.pairedThreads = pairedThreads(target, stack, client);
                sample.blocked = FreezeWatchdog.blockedOn(target.getId());
                if (!output.write(sample, !ongoing)) continue;
                if (!ongoing) {
                    // Coalesce warnings while a capture is pending. A long tick has its own sample.
                    warning.compareAndSet(signal, null);
                    lastWarningCapture = now;
                }
                if (ongoing) {
                    freeze = sample;
                    watchedTick = active;
                    nextWrite = now + FreezeWatchdog.REWRITE_NANOS;
                }
            } catch (RuntimeException ignored) {
                // Diagnostics must not interfere with the game.
            }
        }
    }

    private static Thread findServer() {
        for (Thread candidate : Thread.getAllStackTraces().keySet()) {
            if ("Server thread".equals(candidate.getName())) return candidate; // i18n-ignore: vanilla thread name
        }
        return null;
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
