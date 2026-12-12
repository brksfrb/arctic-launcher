package com.arcticlauncher.client;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ServerTickWatchdogTest {
    @Test
    void longTickRequiresAnActiveTickAtTheThreshold() {
        long start = 123;
        assertFalse(ServerTickWatchdog.longTick(0, start + ServerTickWatchdog.LONG_TICK));
        assertFalse(ServerTickWatchdog.longTick(start, start + ServerTickWatchdog.LONG_TICK - 1));
        assertTrue(ServerTickWatchdog.longTick(start, start + ServerTickWatchdog.LONG_TICK));
    }

    @Test
    void recognizesVanillaAndModernFixWarnings() {
        assertEquals("server fell behind", ServerTickWatchdog.warningReason("Can't keep up! Running 30530ms behind"));
        assertEquals("server watchdog warning", ServerTickWatchdog.warningReason("A single server tick took 60.00 seconds"));
        assertEquals("server watchdog warning", ServerTickWatchdog.warningReason("A single server tick has taken 44448, more than 40000 milliseconds"));
        assertNull(ServerTickWatchdog.warningReason("Parsing error loading recipe"));
    }

    @Test
    void watchdogSnapshotIsPrunedAndCompletedOnTickEnd(@TempDir Path directory) throws Exception {
        for (int i = 0; i < 100; i++) {
            Files.createFile(directory.resolve("freeze-20000101-placeholder-" + i + ".txt"));
        }
        FreezeWatchdog.Watch output = new FreezeWatchdog.Watch(Thread.currentThread(), directory.toFile());
        ServerTickWatchdog.tickStart();
        Path snapshot;
        try {
            ServerTickWatchdog.warn("A single server tick took 60.00 seconds", output);
            try (Stream<Path> files = Files.list(directory)) {
                Path[] remaining = files.toArray(Path[]::new);
                assertTrue(remaining.length < 100);
                snapshot = Stream.of(remaining).filter(p -> p.toString().endsWith("-watchdog-server.txt"))
                        .findFirst().orElseThrow(AssertionError::new);
            }
            assertTrue(read(snapshot).contains("(still frozen when written)"));
        } finally {
            ServerTickWatchdog.tickEnd();
        }
        assertFalse(read(snapshot).contains("(still frozen when written)"));
    }

    @Test
    void unfinishedSnapshotSurvivesAHaltWhileFramesContinue(@TempDir Path directory) throws Exception {
        String classpath = String.join(File.pathSeparator, location(CrashDiagnostics.class),
                location(Probe.class), location(LogManager.class), location(AbstractAppender.class));
        Path output = directory.resolve("probe.log");
        Process child = new ProcessBuilder(java.nio.file.Paths.get(System.getProperty("java.home"), "bin", "java").toString(),
                "-Darctic.diagnostics.hangFile=" + directory.resolve("arctic-hang.txt"),
                "-cp", classpath, Probe.class.getName())
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(child.waitFor(10, TimeUnit.SECONDS));
            String log = read(output);
            assertEquals(77, child.exitValue(), log);
            assertTrue(log.contains("client watchdogs started"), log);
            assertTrue(log.contains("exit trace installed"), log);
            assertFalse(log.contains("shutdown hook ran"), log);
            Path dir = directory.resolve("logs/arctic-freezes");
            try (Stream<Path> files = Files.list(dir)) {
                Path[] snapshots = files.filter(p -> p.toString().endsWith("-server.txt")).toArray(Path[]::new);
                assertEquals(4, snapshots.length);
                String warning = findSnapshot(snapshots, "server evidence: server fell behind");
                assertFalse(warning.contains("(still frozen when written)"), warning);
                String finished = findSnapshot(snapshots, "server evidence: server tick took ");
                assertTrue(finished.contains("duration: 12."), finished);
                assertTrue(finished.contains("samples: 0 server-thread stacks"), finished);
                assertFalse(finished.contains("== Server and client threads =="), finished);
                assertFalse(finished.contains("(still frozen when written)"), finished);
                String snapshot = findSnapshot(snapshots, "server evidence: server watchdog warning");
                assertTrue(snapshot.contains("(still frozen when written)"), snapshot);
                assertTrue(snapshot.contains("thread \"Server thread\" BLOCKED"), snapshot);
                assertTrue(snapshot.contains("thread \"Render thread\""), snapshot);
                assertTrue(snapshot.contains("Owner \"Render thread\""), snapshot);
            }
            assertFalse(Files.exists(directory.resolve("arctic-hang.txt")));
        } finally {
            child.destroyForcibly();
        }
    }

    private static String findSnapshot(Path[] snapshots, String evidence) throws Exception {
        for (Path file : snapshots) {
            String text = read(file);
            if (text.contains(evidence)) return text;
        }
        throw new AssertionError("Missing " + evidence);
    }

    private static String location(Class<?> type) throws Exception {
        return new File(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    private static String read(Path file) throws Exception {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    public static class Probe {
        public static void main(String[] args) throws Exception {
            Thread.currentThread().setName("Render thread");
            CrashDiagnostics.frame();
            Field tick = ServerTickWatchdog.class.getDeclaredField("tick");
            tick.setAccessible(true);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            Path directory = java.nio.file.Paths.get(System.getProperty("arctic.diagnostics.hangFile"))
                    .resolveSibling("logs").resolve("arctic-freezes");
            Thread completed = new Thread(() -> {
                synchronized (ServerTickWatchdog.class) {
                    CrashDiagnostics.serverTickStart();
                    try {
                        tick.setLong(null, System.nanoTime() - TimeUnit.SECONDS.toNanos(12));
                    } catch (IllegalAccessException e) {
                        throw new AssertionError(e);
                    }
                    CrashDiagnostics.serverTickEnd();
                }
            }, "Server thread");
            completed.start();
            completed.join();
            if (!awaitSnapshots(directory, 1, deadline)) throw new AssertionError("finished tick not captured");

            Object lock = new Object();
            Thread server = new Thread(() -> {
                CrashDiagnostics.serverTickStart();
                try {
                    Thread.sleep(60_000);
                } catch (InterruptedException stopped) {
                    synchronized (lock) {
                        CrashDiagnostics.serverTickEnd();
                    }
                }
            }, "Server thread");
            server.start();
            while (tick.getLong(null) == 0 && System.nanoTime() < deadline) Thread.yield();
            if (tick.getLong(null) == 0) throw new AssertionError("tick did not start");
            org.apache.logging.log4j.core.Logger root =
                    (org.apache.logging.log4j.core.Logger) LogManager.getRootLogger();
            root.setLevel(Level.WARN);
            root.warn("Can't keep up! Running 30530ms behind");
            if (!awaitSnapshots(directory, 2, deadline)) throw new AssertionError("warning not captured");

            // The warning starts a cooldown, but a long tick must still be captured immediately.
            tick.setLong(null, System.nanoTime() - ServerTickWatchdog.LONG_TICK);
            if (!awaitSnapshots(directory, 3, deadline)) throw new AssertionError("long tick not captured");
            synchronized (lock) {
                server.interrupt();
                while (server.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.yield();
                if (server.getState() != Thread.State.BLOCKED) throw new AssertionError("server did not block");
                root.error("A single server tick has taken 44448, more than 40000 milliseconds");
                // The parent checks the file after the immediate halt, with no polling window.
                Runtime.getRuntime().halt(77);
            }
        }

        private static boolean awaitSnapshots(Path directory, int count, long deadline) throws Exception {
            do {
                CrashDiagnostics.frame();
                if (Files.isDirectory(directory)) {
                    try (Stream<Path> files = Files.list(directory)) {
                        if (files.filter(p -> p.toString().endsWith("-server.txt")).count() >= count) return true;
                    }
                }
                Thread.sleep(20);
            } while (System.nanoTime() < deadline);
            return false;
        }
    }
}
