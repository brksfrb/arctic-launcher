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
                assertEquals(2, snapshots.length);
                String first = read(snapshots[0]);
                String second = read(snapshots[1]);
                boolean firstIsWarning = first.contains("server evidence: server fell behind");
                String warning = firstIsWarning ? first : second;
                assertTrue(warning.contains("server evidence: server fell behind"), warning);
                assertFalse(warning.contains("(still frozen when written)"), warning);
                String snapshot = firstIsWarning ? second : first;
                assertTrue(snapshot.contains("server evidence: server watchdog warning"), snapshot);
                assertTrue(snapshot.contains("(still frozen when written)"), snapshot);
                assertTrue(snapshot.contains("thread \"Server thread\""), snapshot);
                assertTrue(snapshot.contains("thread \"Render thread\""), snapshot);
                assertTrue(snapshot.contains("Deadlocks:"), snapshot);
            }
            assertFalse(Files.exists(directory.resolve("arctic-hang.txt")));
        } finally {
            child.destroyForcibly();
        }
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
            Thread server = new Thread(() -> {
                CrashDiagnostics.serverTickStart();
                try {
                    Thread.sleep(60_000);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
            }, "Server thread");
            server.start();
            Field tick = ServerTickWatchdog.class.getDeclaredField("tick");
            tick.setAccessible(true);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (tick.getLong(null) == 0 && System.nanoTime() < deadline) Thread.yield();
            if (tick.getLong(null) == 0) throw new AssertionError("tick did not start");
            Path directory = java.nio.file.Paths.get(System.getProperty("arctic.diagnostics.hangFile"))
                    .resolveSibling("logs").resolve("arctic-freezes");
            org.apache.logging.log4j.core.Logger root =
                    (org.apache.logging.log4j.core.Logger) LogManager.getRootLogger();
            root.setLevel(Level.WARN);
            root.warn("Can't keep up! Running 30530ms behind");
            if (!awaitSnapshots(directory, 1, deadline)) throw new AssertionError("warning not captured");

            // The warning starts a cooldown, but a long tick must still be captured immediately.
            tick.setLong(null, System.nanoTime() - ServerTickWatchdog.LONG_TICK);
            if (!awaitSnapshots(directory, 2, deadline)) throw new AssertionError("long tick not captured");
            root.warn("Can't keep up! Running 30530ms behind");
            root.error("A single server tick has taken 44448, more than 40000 milliseconds");
            do {
                CrashDiagnostics.frame();
                try (Stream<Path> files = Files.list(directory)) {
                    for (Path file : (Iterable<Path>) files::iterator) {
                        if (file.toString().endsWith("-server.txt")
                                && read(file).contains("server evidence: server watchdog warning")) {
                            Runtime.getRuntime().halt(77);
                        }
                    }
                }
                Thread.sleep(20);
            } while (System.nanoTime() < deadline);
            throw new AssertionError("fatal warning not captured");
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
