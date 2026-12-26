package com.arcticlauncher.client;

import static org.junit.jupiter.api.Assertions.*;
import java.io.File;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FreezeWatchdogTest {
	@TempDir Path dir;

	@Test void aFreezeMostlyLostToJvmPausesIsLabelledAsAWholeGamePause() {
		assertFalse(FreezeWatchdog.wholeJvmStalled(0, 8_000_000_000L));
		assertFalse(FreezeWatchdog.wholeJvmStalled(3_000_000_000L, 8_000_000_000L));
		assertTrue(FreezeWatchdog.wholeJvmStalled(4_000_000_000L, 8_000_000_000L));
		assertFalse(FreezeWatchdog.wholeJvmStalled(1, 0));

		FreezeWatchdog.Freeze f = new FreezeWatchdog.Freeze();
		f.beat = 1_000_000_000L;
		f.end = 9_000_000_000L; // 8 s
		f.uptimeStartMs = 12_345;
		f.add(new StackTraceElement[] {new StackTraceElement("com.example.Mod", "tick", "Mod.java", 7)}, Thread.State.RUNNABLE);
		f.stalled(0, 0);
		f.stalled(1_000_000_000L, 100_000_000L); // a normal 500 ms sample interval is not a stall
		assertFalse(f.wholeJvmStalled(0));
		assertTrue(f.summary().contains("mostly in com.example.Mod.tick"), f.summary());
		f.stalled(6_500_000_000L, 0); // the watchdog thread itself was stopped for 6 s
		assertTrue(f.wholeJvmStalled(0));
		String summary = f.summary();
		assertTrue(summary.contains("whole game paused (JVM-wide stall)"), summary);
		assertFalse(summary.contains("mostly in"), summary);
		String report = f.render(true, 0);
		assertTrue(report.contains("jvm stall: 6.5s of 8.0s"), report);
		assertTrue(report.contains("jvm uptime at start: 12.345s"), report);
	}

	@Test void freezesThatMayBeNormalAreNotesNotWarnings() {
		final java.util.List<String> warnings = new java.util.ArrayList<String>();
		final java.util.List<String> notes = new java.util.ArrayList<String>();
		FreezeWatchdog.logTo(warnings::add, notes::add);
		try {
			FreezeWatchdog.Freeze loading = new FreezeWatchdog.Freeze();
			loading.focused = true;
			loading.inWorld = false; // world loading screen, menus
			FreezeWatchdog.report(loading);
			FreezeWatchdog.Freeze unfocused = new FreezeWatchdog.Freeze();
			unfocused.focused = false;
			unfocused.inWorld = true;
			FreezeWatchdog.report(unfocused);
			assertTrue(warnings.isEmpty(), warnings.toString());
			assertEquals(2, notes.size());
			assertTrue(notes.get(0).contains("may be normal"), notes.get(0));
			FreezeWatchdog.Freeze playing = new FreezeWatchdog.Freeze();
			playing.focused = true;
			playing.inWorld = true;
			FreezeWatchdog.report(playing);
			assertEquals(1, warnings.size());
			assertTrue(warnings.get(0).startsWith("Arctic: game froze for "), warnings.get(0));
		} finally {
			FreezeWatchdog.logTo(null);
		}
	}

	@Test void theSamplerLoopFeedsStallTimeThroughSampled() {
		FreezeWatchdog.Freeze f = new FreezeWatchdog.Freeze();
		f.beat = 1_000_000_000L;
		f.end = 9_000_000_000L;
		f.sampled(0, 1_000_000L);
		f.sampled(500_000_000L, 2_000_000L); // ordinary sample
		assertEquals(0, f.stallNanos);
		f.sampled(7_000_000_000L, 3_000_000_000L); // JVM-wide pause during a sample
		assertTrue(f.stallNanos >= 3_000_000_000L, "" + f.stallNanos);
		assertEquals(3_000_000_000L, f.maxSampleNanos);
		assertEquals(7_000_000_000L, f.maxGapNanos);
		assertTrue(f.wholeJvmStalled(0));
	}

	@Test void aStalledClientLeavesEvidenceBeforeRecoveryAndRewritesTheSameFile() throws Exception {
		final java.util.List<String> lines = new java.util.concurrent.CopyOnWriteArrayList<String>();
		FreezeWatchdog.logTo(new java.util.function.Consumer<String>() {
			public void accept(String line) { lines.add(line); }
		});
		File out = dir.resolve("logs/arctic-freezes").toFile();
		FreezeWatchdog.state(true, false, "example.OptionsScreen");
		FreezeWatchdog.start(Thread.currentThread(), out);
		FreezeWatchdog.note("test event", 7);
		CrashDiagnostics.frame();
		// Windows may kill a non-responding window before the old 10 s first write.
		Path snapshot = awaitSnapshot(out, 3.0, 5000);
		String first = read(snapshot);
		assertTrue(first.contains("still frozen when written"), first);
		assertTrue(first.contains("screen: example.OptionsScreen"), first);
		assertTrue(first.contains("Thread.sleep"), first);
		assertTrue(first.contains("test event 7"), first);
		assertFalse(first.contains("== All other threads"), first); // The all-threads dump waits for a 10 s freeze.
		assertTrue(lines.isEmpty(), lines.toString());
		assertEquals(snapshot, awaitSnapshot(out, 6.0, 4500));
		assertTrue(read(snapshot).contains("still frozen when written"));
		assertEquals(1, out.listFiles((d, n) -> n.endsWith(".txt")).length);
		assertTrue(lines.isEmpty(), lines.toString());
		CrashDiagnostics.frame();
		File[] files = null;
		for (int i = 0; i < 40 && (files == null || files.length == 0 || lines.isEmpty()); i++) {
			Thread.sleep(100);
			files = out.listFiles();
		}
		assertNotNull(files);
		assertEquals(1, files.length);
		String text = new String(Files.readAllBytes(files[0].toPath()), StandardCharsets.UTF_8);
		assertTrue(text.contains("game froze for "), text);
		assertFalse(text.contains("still frozen when written"), text);
		assertEquals(snapshot, files[0].toPath());
		assertTrue(text.contains("Thread.sleep"), text);
		assertTrue(text.contains("test event 7"), text);
		// The real watchdog (not hand-set fields) must record the JVM uptime at freeze start.
		assertTrue(text.contains("jvm uptime at start: "), text);
		assertFalse(text.contains("jvm uptime at start: 0.000s"), text);
		assertEquals(1, lines.size());
		assertTrue(lines.get(0).startsWith("Arctic: game froze for "), lines.get(0));
	}

	@Test void blockedClientNamesTheLockAndOwnerWithItsFullStackAndMonitors() throws Exception {
		final Object lock = new Object();
		final CountDownLatch held = new CountDownLatch(1);
		final CountDownLatch release = new CountDownLatch(1);
		Thread owner = new Thread(() -> {
			synchronized (lock) {
				holdLock(16, held, release);
			}
		}, "synthetic sound owner");
		Thread client = new Thread(() -> { synchronized (lock) { } }, "synthetic client");
		owner.setDaemon(true);
		client.setDaemon(true);
		owner.start();
		try {
			assertTrue(held.await(5, TimeUnit.SECONDS));
			client.start();
			awaitState(client, Thread.State.BLOCKED);
			String details = FreezeWatchdog.blockedOn(client.getId());
			String identity = lock.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(lock));
			assertTrue(details.contains("Waiting on " + identity), details);
			assertTrue(details.contains("Owner \"synthetic sound owner\" id=" + owner.getId() + " state=WAITING"), details);
			assertTrue(details.contains("- locked " + identity), details);
			assertTrue(details.contains("Deadlocks: none detected"), details);
			// ThreadInfo.toString() only prints eight frames; the bottom of this deep stack must survive.
			assertTrue(details.contains("FreezeWatchdogTest.lambda$blockedClient"), details);
			assertTrue(details.split("FreezeWatchdogTest.holdLock", -1).length > 16, details);
			FreezeWatchdog.Freeze freeze = new FreezeWatchdog.Freeze();
			freeze.blocked = details;
			freeze.screenClass = "example.OptionsScreen";
			String rendered = freeze.render(false, System.nanoTime());
			assertTrue(rendered.contains("screen: example.OptionsScreen"), rendered);
			assertTrue(rendered.indexOf("== Blocked on ==") < rendered.indexOf("== Where the time went"));
			assertTrue(rendered.indexOf("== Blocked on ==") < rendered.indexOf("== Distinct"));
		} finally {
			release.countDown();
			owner.join(5000);
			client.join(5000);
		}
		assertFalse(owner.isAlive());
		assertFalse(client.isAlive());
	}

	@Test void waitingClientReportsTheDeadlockCycleAndBothOwners() throws Exception {
		ReentrantLock first = new ReentrantLock();
		ReentrantLock second = new ReentrantLock();
		CountDownLatch held = new CountDownLatch(2);
		Thread a = deadlockingThread("cycle a", first, second, held);
		Thread b = deadlockingThread("cycle b", second, first, held);
		a.start();
		b.start();
		try {
			assertTrue(held.await(5, TimeUnit.SECONDS));
			awaitState(a, Thread.State.WAITING);
			awaitState(b, Thread.State.WAITING);
			// A thread can briefly be WAITING on the rendezvous latch before reaching its second lock.
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
			while (ManagementFactory.getThreadMXBean().findDeadlockedThreads() == null
					&& System.nanoTime() < deadline) Thread.sleep(10);
			String details = FreezeWatchdog.blockedOn(a.getId());
			assertTrue(details.contains("Sampled \"cycle a\" id=" + a.getId() + " state=WAITING"), details);
			assertTrue(details.contains("Owner \"cycle b\" id=" + b.getId() + " state=WAITING"), details);
			assertTrue(details.contains("Deadlocks: cycle(s) detected"), details);
			assertTrue(details.contains("-> owner \"cycle a\" id=" + a.getId()), details);
			assertTrue(details.contains("-> owner \"cycle b\" id=" + b.getId()), details);
			assertTrue(details.indexOf("-> owner") < details.indexOf("Owner stack"), details);
			assertTrue(details.contains("locked synchronizer"), details);
		} finally {
			a.interrupt();
			b.interrupt();
			a.join(5000);
			b.join(5000);
		}
		assertFalse(a.isAlive());
		assertFalse(b.isAlive());
	}

	@Test void unsupportedManagementFeaturesFallBackAndAccessFailuresStayInTheReport() {
		ThreadMXBean real = ManagementFactory.getThreadMXBean();
		ThreadMXBean limited = (ThreadMXBean) Proxy.newProxyInstance(
				ThreadMXBean.class.getClassLoader(), new Class<?>[] {ThreadMXBean.class}, (proxy, method, args) -> {
					if (method.getName().equals("findDeadlockedThreads")
							|| (method.getName().equals("getThreadInfo") && args.length == 3)) {
						throw new UnsupportedOperationException();
					}
					return method.invoke(real, args);
				});
		String details = FreezeWatchdog.blockedOn(limited, Thread.currentThread().getId());
		assertTrue(details.contains("using basic thread info"), details);
		assertTrue(details.contains("Sampled \"" + Thread.currentThread().getName()), details);
		assertTrue(details.contains("Deadlocks (monitors only): none detected"), details);
		ThreadMXBean denied = (ThreadMXBean) Proxy.newProxyInstance(
				ThreadMXBean.class.getClassLoader(), new Class<?>[] {ThreadMXBean.class}, (proxy, method, args) -> {
					throw new SecurityException();
				});
		details = FreezeWatchdog.blockedOn(denied, Thread.currentThread().getId());
		assertTrue(details.contains("Lock diagnostics unavailable: SecurityException"), details);
		assertTrue(details.contains("Deadlock detection unavailable: SecurityException"), details);
	}

	private static Thread deadlockingThread(String name, ReentrantLock own, ReentrantLock other, CountDownLatch held) {
		Thread thread = new Thread(() -> {
			own.lock();
			try {
				held.countDown();
				held.await();
				other.lockInterruptibly();
				try { } finally { other.unlock(); }
			} catch (InterruptedException expected) {
				Thread.currentThread().interrupt();
			} finally {
				own.unlock();
			}
		}, name);
		thread.setDaemon(true);
		return thread;
	}

	private static void holdLock(int depth, CountDownLatch held, CountDownLatch release) {
		if (depth > 0) {
			holdLock(depth - 1, held, release);
		} else {
			held.countDown();
			try {
				release.await();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
	}

	private static void awaitState(Thread thread, Thread.State state) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (thread.getState() != state && System.nanoTime() < deadline) Thread.sleep(10);
		assertEquals(state, thread.getState());
	}

	private static String read(Path path) throws Exception {
		return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
	}

	private static Path awaitSnapshot(File out, double seconds, long timeoutMs) throws Exception {
		long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
		while (System.nanoTime() < deadline) {
			File[] files = out.listFiles((d, n) -> n.endsWith(".txt"));
			if (files != null && files.length == 1) {
				for (String line : read(files[0].toPath()).split("\n")) {
					if (line.startsWith("duration: ")) {
						double duration = Double.parseDouble(line.substring(10, line.indexOf('s', 10)));
						if (duration >= seconds) return files[0].toPath();
					}
				}
			}
			Thread.sleep(50);
		}
		throw new AssertionError("No in-progress freeze snapshot after " + seconds + " s");
	}

	/** Runs one freeze's samples against a counting all-threads dump instead of a real freeze. */
	private int[] dumpsAfter(long[] elapsedSeconds, boolean crashing, FreezeWatchdog.Freeze f) {
		final int[] dumps = {0};
		java.util.function.Supplier<java.util.Map<Thread, StackTraceElement[]>> saved = CrashDiagnostics.allThreads;
		CrashDiagnostics.allThreads = new java.util.function.Supplier<java.util.Map<Thread, StackTraceElement[]>>() {
			public java.util.Map<Thread, StackTraceElement[]> get() {
				dumps[0]++;
				return java.util.Collections.singletonMap(new Thread("other"), new StackTraceElement[0]);
			}
		};
		try {
			if (crashing) CrashDiagnostics.crashing();
			FreezeWatchdog.Watch watch = new FreezeWatchdog.Watch(Thread.currentThread(), dir.toFile());
			for (long s : elapsedSeconds) watch.sample(f, s * 1_000_000_000L, 500_000_000L);
		} finally {
			CrashDiagnostics.allThreads = saved;
			System.clearProperty("arctic.diagnostics.crashing");
			CrashDiagnosticsTest.resetCrashing();
		}
		return dumps;
	}

	@Test void aTwoSecondFreezeNeverDumpsAllThreads() {
		FreezeWatchdog.Freeze f = new FreezeWatchdog.Freeze();
		int[] dumps = dumpsAfter(new long[] {2, 3, 5, 9}, false, f);
		assertEquals(0, dumps[0]);
		assertEquals(4, f.samples);
		assertTrue(f.others.isEmpty());
		assertFalse(f.deepDone);
		assertFalse(f.blocked.contains("Deadlocks:"), f.blocked); // no all-thread deadlock scan yet
	}

	@Test void aTenSecondFreezeDumpsAllThreadsExactlyOnce() {
		FreezeWatchdog.Freeze f = new FreezeWatchdog.Freeze();
		int[] dumps = dumpsAfter(new long[] {2, 3, 10, 11, 12, 30}, false, f);
		assertEquals(1, dumps[0]);
		assertTrue(f.deepDone);
		assertTrue(f.others.contains("thread \"other\""), f.others);
		assertTrue(f.blocked.contains("Deadlocks:"), f.blocked);
		assertTrue(f.render(false, 0).contains("== All other threads"));
	}

	@Test void aNewFreezeGetsItsOwnLateDump() {
		FreezeWatchdog.Freeze first = new FreezeWatchdog.Freeze();
		FreezeWatchdog.Freeze second = new FreezeWatchdog.Freeze();
		assertEquals(1, dumpsAfter(new long[] {10, 11}, false, first)[0]);
		assertEquals(1, dumpsAfter(new long[] {10, 11}, false, second)[0]);
	}

	@Test void noThreadQueryRunsWhileTheGameIsCrashing() {
		FreezeWatchdog.Freeze f = new FreezeWatchdog.Freeze();
		final int[] stackCalls = {0};
		java.util.function.Function<Thread, StackTraceElement[]> savedSource = FreezeWatchdog.stackSource;
		FreezeWatchdog.stackSource = t -> {
			stackCalls[0]++;
			return t.getStackTrace();
		};
		int[] dumps;
		try {
			dumps = dumpsAfter(new long[] {2, 3, 10, 20}, true, f);
			assertEquals(0, dumps[0]);
			assertEquals(0, stackCalls[0]); // not even the render thread's own stack
			assertTrue(f.deepDone); // this episode never gets the late dump
			assertTrue(f.others.isEmpty());
			assertEquals(4, f.samples);
			assertTrue(f.blocked.contains("Skipped"), f.blocked);

			// Outside the crashing state the stack is captured as before.
			FreezeWatchdog.Freeze g = new FreezeWatchdog.Freeze();
			dumpsAfter(new long[] {2}, false, g);
			assertEquals(1, stackCalls[0]);
		} finally {
			FreezeWatchdog.stackSource = savedSource;
		}

		final int[] beanCalls = {0};
		ThreadMXBean bean = (ThreadMXBean) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {ThreadMXBean.class},
				(proxy, method, args) -> {
					beanCalls[0]++;
					return null;
				});
		CrashDiagnostics.crashing();
		try {
			assertTrue(FreezeWatchdog.blockedOn(bean, 1L).contains("Skipped"));
			assertEquals("", FreezeWatchdog.otherThreads(Thread.currentThread()));
		} finally {
			System.clearProperty("arctic.diagnostics.crashing");
			CrashDiagnosticsTest.resetCrashing();
		}
		assertEquals(0, beanCalls[0]);
	}

	@Test void aFreezeThatSawCrashingNeverDumpsLaterEvenAfterTheWindowExpires() {
		FreezeWatchdog.Freeze f = new FreezeWatchdog.Freeze();
		final int[] dumps = {0};
		java.util.function.Supplier<java.util.Map<Thread, StackTraceElement[]>> saved = CrashDiagnostics.allThreads;
		CrashDiagnostics.allThreads = () -> {
			dumps[0]++;
			return java.util.Collections.singletonMap(new Thread("other"), new StackTraceElement[0]);
		};
		try {
			FreezeWatchdog.Watch watch = new FreezeWatchdog.Watch(Thread.currentThread(), dir.toFile());
			CrashDiagnostics.crashing();
			watch.sample(f, 11_000_000_000L, 500_000_000L);
			CrashDiagnosticsTest.resetCrashing(); // the crashing window expired, the freeze goes on
			watch.sample(f, 130_000_000_000L, 500_000_000L);
			assertEquals(0, dumps[0]);
			assertTrue(f.others.isEmpty());
		} finally {
			CrashDiagnostics.allThreads = saved;
			System.clearProperty("arctic.diagnostics.crashing");
			CrashDiagnosticsTest.resetCrashing();
		}
	}

	/** Drives the real freeze loop on a virtual clock: 500 ms per pause, the freeze ends after {@code endAfterMs}. */
	private String runLoop(String sub, long endAfterMs, java.util.List<Long> dumpTimesMs, long crashAtMs) throws Exception {
		final long beat = System.nanoTime();
		final long[] now = {beat};
		final long[] progress = {beat};
		java.util.function.Supplier<java.util.Map<Thread, StackTraceElement[]>> saved = CrashDiagnostics.allThreads;
		java.util.function.LongSupplier savedClock = CrashDiagnostics.clock;
		CrashDiagnostics.clock = new java.util.function.LongSupplier() {
			public long getAsLong() { return now[0]; }
		};
		CrashDiagnostics.allThreads = new java.util.function.Supplier<java.util.Map<Thread, StackTraceElement[]>>() {
			public java.util.Map<Thread, StackTraceElement[]> get() {
				dumpTimesMs.add((now[0] - beat) / 1_000_000L);
				return java.util.Collections.singletonMap(new Thread("other"), new StackTraceElement[0]);
			}
		};
		FreezeWatchdog.Watch watch = new FreezeWatchdog.Watch(Thread.currentThread(), dir.resolve(sub).toFile()) {
			@Override long progress() { return progress[0]; }
			@Override long nanoTime() { return now[0]; }
			@Override void pause(long ms) {
				now[0] += ms * 1_000_000L;
				long elapsedMs = (now[0] - beat) / 1_000_000L;
				if (crashAtMs >= 0 && elapsedMs >= crashAtMs) CrashDiagnostics.crashing();
				if (elapsedMs >= endAfterMs) progress[0] = now[0];
			}
		};
		try {
			watch.freeze(beat);
			File[] files = dir.resolve(sub).toFile().listFiles((d, n) -> n.startsWith("freeze-") && n.endsWith(".txt"));
			assertEquals(1, files.length);
			return read(files[0].toPath());
		} finally {
			CrashDiagnostics.allThreads = saved;
			CrashDiagnostics.clock = savedClock;
			CrashDiagnosticsTest.resetCrashing();
		}
	}

	@Test void theFreezeLoopSamplesAtTwoSecondsAndDumpsAllThreadsOnceAtTenSeconds() throws Exception {
		java.util.List<Long> dumps = new java.util.ArrayList<Long>();
		String shortFreeze = runLoop("short", 6_000, dumps, -1);
		assertTrue(dumps.isEmpty(), dumps.toString());
		assertFalse(shortFreeze.contains("== All other threads"), shortFreeze);

		String longFreeze = runLoop("long", 25_000, dumps, -1);
		assertEquals(1, dumps.size(), dumps.toString());
		assertTrue(dumps.get(0) >= 10_000 && dumps.get(0) < 11_000, dumps.toString());
		assertTrue(longFreeze.contains("== All other threads"), longFreeze);
	}

	@Test void theFreezeLoopNeverDumpsOnceTheGameStartsCrashing() throws Exception {
		java.util.List<Long> dumps = new java.util.ArrayList<Long>();
		String text = runLoop("crash", 25_000, dumps, 4_000); // a crash report is built 4 s into the freeze
		assertTrue(dumps.isEmpty(), dumps.toString());
		assertFalse(text.contains("== All other threads"), text);
	}

	@Test void aFreezeThatEndsBeforeTheFirstLoopSampleStillRecordsOneStack() throws Exception {
		java.util.function.Function<Thread, StackTraceElement[]> saved = FreezeWatchdog.stackSource;
		FreezeWatchdog.stackSource = t -> new StackTraceElement[] {new StackTraceElement("net.minecraft.Foo", "bar", "Foo.java", 1)};
		final long beat = System.nanoTime() - 2_300_000_000L;
		FreezeWatchdog.Watch watch = new FreezeWatchdog.Watch(Thread.currentThread(), dir.resolve("zero").toFile()) {
			@Override long progress() { return beat + 2_300_000_000L; } // recovered before the loop looked
		};
		try {
			watch.freeze(beat);
			File[] files = dir.resolve("zero").toFile().listFiles((d, n) -> n.startsWith("freeze-") && n.endsWith(".txt"));
			assertEquals(1, files.length);
			String text = read(files[0].toPath());
			assertTrue(text.contains("samples: 1 "), text);
			assertTrue(text.contains("mostly in net.minecraft.Foo.bar"), text);
			assertFalse(text.contains("no stack captured"), text);
		} finally {
			FreezeWatchdog.stackSource = saved;
		}
	}

	@Test void aFreezeKilledRightAfterDetectionHasASnapshotOnDisk() throws Exception {
		java.util.function.Function<Thread, StackTraceElement[]> saved = FreezeWatchdog.stackSource;
		FreezeWatchdog.stackSource = t -> new StackTraceElement[] {new StackTraceElement("net.minecraft.Foo", "bar", "Foo.java", 1)};
		final long beat = System.nanoTime();
		FreezeWatchdog.Watch watch = new FreezeWatchdog.Watch(Thread.currentThread(), dir.resolve("killed").toFile()) {
			@Override long progress() { return beat; }
			@Override void pause(long ms) { throw new IllegalStateException("killed"); }
		};
		try {
			try {
				watch.freeze(beat);
			} catch (IllegalStateException expected) { }
			File[] files = dir.resolve("killed").toFile().listFiles((d, n) -> n.startsWith("freeze-") && n.endsWith(".txt"));
			assertEquals(1, files.length);
			String text = read(files[0].toPath());
			assertTrue(text.contains("samples: 1 "), text);
			assertTrue(text.contains("net.minecraft.Foo.bar"), text);
		} finally {
			FreezeWatchdog.stackSource = saved;
		}
	}
}
