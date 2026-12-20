package com.arcticlauncher.client;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class CrashDiagnosticsTest {
    @Test
    void noThreadDumpRunsWhileTheGameIsCrashing() {
        final int[] dumps = {0};
        java.util.function.Supplier<java.util.Map<Thread, StackTraceElement[]>> saved = CrashDiagnostics.allThreads;
        CrashDiagnostics.allThreads = new java.util.function.Supplier<java.util.Map<Thread, StackTraceElement[]>>() {
            public java.util.Map<Thread, StackTraceElement[]> get() {
                dumps[0]++;
                return java.util.Collections.singletonMap(new Thread("other"), new StackTraceElement[0]);
            }
        };
        try {
            java.io.StringWriter before = new java.io.StringWriter();
            CrashDiagnostics.otherThreads(new java.io.PrintWriter(before), Thread.currentThread());
            assertEquals(1, dumps[0]);
            assertTrue(before.toString().contains("thread \"other\""), before.toString());

            CrashDiagnostics.crashing();
            assertTrue(CrashDiagnostics.isCrashing());
            java.io.StringWriter during = new java.io.StringWriter();
            CrashDiagnostics.otherThreads(new java.io.PrintWriter(during), Thread.currentThread());
            assertNull(CrashDiagnostics.allStackTraces());
            assertEquals(1, dumps[0], "the hang watchdog must not dump while crashing");
            assertTrue(during.toString().contains("skipped (game is crashing"), during.toString());
        } finally {
            CrashDiagnostics.allThreads = saved;
            System.clearProperty("arctic.diagnostics.crashing");
            resetCrashing();
        }
        assertFalse(CrashDiagnostics.isCrashing());
    }

    static void resetCrashing() {
        CrashDiagnostics.resetCrashing();
    }

    @Test
    void crashingExpiresSoANonFatalReportDoesNotDisableDumpsForTheSession() {
        final long[] now = {5_000_000_000L};
        java.util.function.LongSupplier saved = CrashDiagnostics.clock;
        CrashDiagnostics.clock = new java.util.function.LongSupplier() {
            public long getAsLong() { return now[0]; }
        };
        try {
            assertFalse(CrashDiagnostics.isCrashing());
            CrashDiagnostics.crashing();
            assertTrue(CrashDiagnostics.isCrashing());
            now[0] += CrashDiagnostics.CRASHING_WINDOW_NANOS - 1;
            assertTrue(CrashDiagnostics.isCrashing());
            now[0] += 1;
            assertFalse(CrashDiagnostics.isCrashing(), "window over");
            assertNotNull(CrashDiagnostics.allStackTraces());
            CrashDiagnostics.crashing(); // a later report starts a new window
            assertTrue(CrashDiagnostics.isCrashing());
            assertNull(CrashDiagnostics.allStackTraces());
        } finally {
            CrashDiagnostics.clock = saved;
            resetCrashing();
        }
    }

    @Test
    void anotherClassLoadersStampCountsAndTheNewestStampWins() {
        final long[] now = {1_000_000_000_000L};
        java.util.function.LongSupplier saved = CrashDiagnostics.clock;
        CrashDiagnostics.clock = new java.util.function.LongSupplier() {
            public long getAsLong() { return now[0]; }
        };
        try {
            System.setProperty(CrashDiagnostics.CRASHING_PROPERTY, Long.toString(now[0])); // e.g. the javaagent hook
            assertTrue(CrashDiagnostics.isCrashing());
            now[0] += CrashDiagnostics.CRASHING_WINDOW_NANOS + 1;
            assertFalse(CrashDiagnostics.isCrashing());
            System.setProperty(CrashDiagnostics.CRASHING_PROPERTY, "not a number");
            assertFalse(CrashDiagnostics.isCrashing());
        } finally {
            CrashDiagnostics.clock = saved;
            resetCrashing();
        }
    }

    @Test
    void recoverySurvivesOutsideTheLogBuffer(@TempDir Path directory) throws Exception {
        String classpath = new File(CrashDiagnostics.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                + File.pathSeparator
                + new File(Probe.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path instance = Files.createDirectory(directory.resolve("portal instance"));
        Path sidecar = instance.resolve("arctic-hang.txt");
        Process child = new ProcessBuilder(new File(System.getProperty("java.home"), "bin/java").toString(),
                "-Darctic.diagnostics.hangFile=" + sidecar, "-cp", classpath, Probe.class.getName()).directory(directory.toFile())
                .redirectErrorStream(true).redirectOutput(directory.resolve("output.log").toFile()).start();
        try {
            assertTrue(child.waitFor(10, TimeUnit.SECONDS), "diagnostic probe did not finish");
            assertEquals(0, child.exitValue(), new String(Files.readAllBytes(directory.resolve("output.log")), StandardCharsets.UTF_8));
            String dump = new String(Files.readAllBytes(sidecar), StandardCharsets.UTF_8);
            assertFalse(Files.exists(directory.resolve("arctic-hang.txt")));
            assertTrue(dump.indexOf("hang recovered") > dump.indexOf("hang end"));
        } finally {
            child.destroyForcibly();
        }
    }

    @Test
    void installLineTagsPidAndLaunchAndHookLineOnlyAppearsOnNormalShutdown(@TempDir Path directory) throws Exception {
        String normal = run(directory, "exit");
        String halted = run(directory, "halt");
        assertTrue(normal.contains("exit trace installed; pid="), normal);
        assertTrue(normal.contains(" launch=test-launch.1;"), normal);
        assertTrue(normal.contains("shutdown hook ran; pid="), normal);
        assertTrue(halted.contains("exit trace installed; pid="), halted);
        assertTrue(halted.contains(" launch=test-launch.1;"), halted);
        assertFalse(halted.contains("shutdown hook ran"), halted);
        assertTrue(halted.matches("(?s).*installed; pid=\\d+ .*"), halted);
    }

    private static String run(Path directory, String mode) throws Exception {
        String classpath = new File(CrashDiagnostics.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                + File.pathSeparator
                + new File(Probe.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path output = directory.resolve(mode + ".log");
        Process child = new ProcessBuilder(new File(System.getProperty("java.home"), "bin/java").toString(),
                "-Darctic.launch.id=test-launch.1", "-cp", classpath, ExitProbe.class.getName(), mode)
                .directory(directory.toFile()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(child.waitFor(10, TimeUnit.SECONDS), "probe did not finish");
            return new String(Files.readAllBytes(output), StandardCharsets.UTF_8);
        } finally {
            child.destroyForcibly();
        }
    }

    public static class ExitProbe {
        public static void main(String[] args) {
            CrashDiagnostics.install();
            if (args[0].equals("halt")) Runtime.getRuntime().halt(77);
            System.exit(77);
        }
    }

    /** The simulated stall stays in test sources, never in the production jar. */
    public static class Probe {
        public static void main(String[] args) throws Exception {
            CrashDiagnostics.start();
            Field progress = CrashDiagnostics.class.getDeclaredField("progress");
            progress.setAccessible(true);
            progress.setLong(null, System.nanoTime() - TimeUnit.SECONDS.toNanos(31));
            Path dump = new File(System.getProperty("arctic.diagnostics.hangFile")).toPath();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!Files.exists(dump) && System.nanoTime() < deadline) Thread.sleep(20);
            if (!Files.exists(dump)) throw new AssertionError("hang was not captured");
            CrashDiagnostics.frame();
        }
    }
}
