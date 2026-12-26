package com.arcticlauncher.client;

import java.io.File;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.lang.management.MonitorInfo;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Finds short freezes (over 2 s, where the 30 s hang watchdog in {@link CrashDiagnostics} is silent).
 * The client thread only writes a timestamp per frame ({@link CrashDiagnostics#frame()}) and a few
 * volatile fields per tick; everything else runs on a daemon thread. While the client thread is
 * stuck, its stack is sampled every 500 ms. One file per freeze is written to
 * {@code <game dir>/logs/arctic-freezes/} after about 3 s, then overwritten every 3 s so a killed
 * process leaves evidence. Recovery finishes that same file and logs one summary line.
 * Java 8 compatible.
 */
public final class FreezeWatchdog {
	static final long THRESHOLD_NANOS = 2_000_000_000L;
	private static final long POLL_MS = 250;
	static final long REWRITE_NANOS = 3_000_000_000L;
	/**
	 * The all-threads dump (a JVM safepoint operation) waits until a freeze has lasted this long: at
	 * 2 s a freeze may be the game crashing, and a dump then crashed the JVM natively (crash #1085).
	 */
	static final long DEEP_DUMP_NANOS = 10_000_000_000L;
	private static final int MAX_SAMPLES = 2000;
	private static final int MAX_DEPTH = 60;
	private static final int KEEP_FILES = 30;
	private static final int ACTIVITY = 64;
	private static final long SAMPLE_INTERVAL_NANOS = 500_000_000L;
	private static final long STALL_SLOW_NANOS = 400_000_000L;
	private static final long STALL_GAP_NANOS = 900_000_000L;

	// Dev only: -Darctic.dev.freezeSleepMs=5000 [-Darctic.dev.freezeAfterMs=20000] sleeps once on the client thread.
	private static final long DEV_SLEEP_MS = Long.getLong("arctic.dev.freezeSleepMs", 0L);
	private static final long DEV_AFTER_NANOS = Long.getLong("arctic.dev.freezeAfterMs", 20000L) * 1_000_000L;

	private static volatile boolean focused = true;
	private static volatile boolean inWorld;
	private static volatile String screenClass = "unknown";
	private static volatile boolean started;
	private static volatile java.util.function.Consumer<String> logger;
	private static volatile java.util.function.Consumer<String> notesLogger;
	private static volatile boolean devDone;
	private static long startedAt;

	// Recent feature activity: preallocated slots, no allocation per event (labels are constants).
	private static final long[] actAt = new long[ACTIVITY];
	private static final String[] actLabel = new String[ACTIVITY];
	private static final long[] actValue = new long[ACTIVITY];
	private static int actNext;

	private FreezeWatchdog() {}

	/** Records a feature event for the freeze file. Safe from any thread; {@code label} must be a constant. */
	public static void note(String label, long value) {
		synchronized (actAt) {
			actAt[actNext] = System.nanoTime();
			actLabel[actNext] = label;
			actValue[actNext] = value;
			actNext = (actNext + 1) % ACTIVITY;
		}
	}

	/** Per tick on the client thread: what a freeze right now would be happening during. */
	public static void state(boolean windowFocused, boolean world, String screen) {
		focused = windowFocused;
		inWorld = world;
		screenClass = screen;
	}

	/** One-line summaries go here (the game log). */
	public static void logTo(java.util.function.Consumer<String> sink) {
		logTo(sink, sink);
	}

	/**
	 * Summaries of freezes that may be normal (window unfocused, menu or loading screen, see
	 * {@link Freeze#tag()}) go to {@code notes} instead of {@code warnings}: a slow world load on a slow PC
	 * is not worth a warning in every log.
	 */
	public static void logTo(java.util.function.Consumer<String> warnings, java.util.function.Consumer<String> notes) {
		logger = warnings;
		notesLogger = notes;
	}

	/** Hands the finished freeze's summary to the right sink (stderr before the game set one). */
	static void report(Freeze f) {
		String line = f.summary();
		java.util.function.Consumer<String> sink = f.tag().isEmpty() ? logger : notesLogger;
		if (sink != null) {
			sink.accept(line);
		} else {
			System.err.println("[Arctic] " + line);
		}
	}

	/** Per frame on the client thread; only does anything with the dev flag. */
	static void devFrame() {
		if (DEV_SLEEP_MS > 0 && !devDone && System.nanoTime() - startedAt > DEV_AFTER_NANOS) {
			devDone = true;
			devInjectedSleep();
		}
	}

	private static void devInjectedSleep() {
		try {
			Thread.sleep(DEV_SLEEP_MS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	static synchronized void start(final Thread client, final File dir) {
		if (started) return;
		started = true;
		startedAt = System.nanoTime();
		Thread t = new Thread(new Runnable() {
			public void run() {
				new Watch(client, dir).loop();
			}
		}, "Arctic freeze watchdog");
		t.setDaemon(true);
		t.setPriority(Thread.NORM_PRIORITY + 1);
		t.start();
	}

	static class Watch {
		final Thread client;
		final File dir;
		final List<GarbageCollectorMXBean> gcs = new ArrayList<GarbageCollectorMXBean>();

		Watch(Thread client, File dir) {
			this.client = client;
			this.dir = dir;
			try {
				gcs.addAll(ManagementFactory.getGarbageCollectorMXBeans());
			} catch (Throwable ignored) { }
		}

		void loop() {
			while (!CrashDiagnostics.stopped()) {
				try {
					Thread.sleep(POLL_MS);
				} catch (InterruptedException e) {
					return;
				}
				long beat = CrashDiagnostics.progressNanos();
				if (beat != 0 && System.nanoTime() - beat > THRESHOLD_NANOS) {
					try {
						freeze(beat);
					} catch (Throwable e) {
						// Never take the game down for a diagnostic.
					}
				}
			}
		}

		/** Test seams: the loop's progress beat, clock and sleep. */
		long progress() {
			return CrashDiagnostics.progressNanos();
		}

		long nanoTime() {
			return System.nanoTime();
		}

		void pause(long ms) throws InterruptedException {
			Thread.sleep(ms);
		}

		void freeze(long beat) throws InterruptedException {
			Freeze f = begin(beat);
			long nextWrite = beat + REWRITE_NANOS;
			long lastSample = 0;
			// Sample right at detection, before looking at progress(): a freeze that ends (or whose
			// process is killed) before the loop's first sample must not be recorded with 0 samples
			// (crash #1230). One client-thread stack only; the all-threads dump still waits 10 s.
			long first = nanoTime();
			lastSample = first;
			sample(f, first - beat, 0);
			f.end = 0;
			write(f, false); // evidence on disk immediately, in case Windows kills the process next
			while (true) {
				long current = progress();
				if (current != beat) {
					f.end = current;
					break;
				}
				long now = nanoTime();
				if (f.samples < MAX_SAMPLES || (!f.deepDone && now - beat >= DEEP_DUMP_NANOS)) {
					long gap = lastSample == 0 ? 0 : now - lastSample;
					lastSample = now;
					if (sample(f, now - beat, gap)) nextWrite = 0;
					now = nanoTime();
				}
				if (now >= nextWrite) {
					nextWrite = now + REWRITE_NANOS;
					f.end = 0;
					write(f, false);
				}
				pause(500);
			}
			f.gcAfter = gc();
			f.heapAfter = heap();
			write(f, true);
			report(f);
		}

		/**
		 * One sample of the client thread. Early on only that thread is touched (its own stack and
		 * lock info); the dump of every thread comes once, after {@link #DEEP_DUMP_NANOS}, never while
		 * the game is crashing. Returns true when that late dump ran and the file should be rewritten.
		 */
		boolean sample(Freeze f, long elapsedNanos, long gapNanos) {
			if (CrashDiagnostics.isCrashing()) {
				// Crashing was seen during this freeze: the late all-threads dump must never run for
				// this episode, even once the crashing window expires while the freeze goes on.
				f.deepDone = true;
				if (f.blocked.isEmpty()) f.blocked = CRASHING_NOTE;
			}
			if (f.samples < MAX_SAMPLES) {
				long before = System.nanoTime();
				StackTraceElement[] stack = stackOf(client); // empty while the game is crashing
				long took = System.nanoTime() - before;
				Thread.State state = client.getState();
				boolean first = f.samples == 0;
				f.add(stack, state);
				if (!f.deepDone && (first || state == Thread.State.BLOCKED || state == Thread.State.WAITING
						|| state == Thread.State.TIMED_WAITING)) {
					String blocked = blockedOn(client.getId(), false);
					if (!blocked.isEmpty()) f.blocked = blocked;
				}
				f.sampled(gapNanos, took);
			}
			if (f.deepDone || elapsedNanos < DEEP_DUMP_NANOS || CrashDiagnostics.isCrashing()) return false;
			f.deepDone = true; // once per freeze, even when it fails
			try {
				f.others = otherThreads(client);
				String blocked = blockedOn(client.getId(), true);
				if (!blocked.isEmpty()) f.blocked = blocked;
				return true;
			} catch (Throwable e) {
				return false;
			}
		}

		Freeze begin(long beat) {
			return begin(beat, true);
		}

		Freeze begin(long beat, boolean includeContext) {
			Freeze f = new Freeze();
			long elapsedMs = (System.nanoTime() - beat) / 1_000_000L;
			f.uptimeStartMs = Math.max(0, jvmUptimeMs() - elapsedMs);
			f.beat = beat;
			f.wallStart = System.currentTimeMillis() - elapsedMs;
			f.focused = focused;
			f.inWorld = inWorld;
			f.screenClass = screenClass;
			if (includeContext) {
				f.gcBefore = gc();
				f.heapBefore = heap();
				f.activity = activity();
			}
			f.name = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS").format(new Date(f.wallStart));
			return f;
		}

		long[] gc() {
			long count = 0, ms = 0;
			for (GarbageCollectorMXBean g : gcs) {
				long c = g.getCollectionCount(), t = g.getCollectionTime();
				if (c > 0) count += c;
				if (t > 0) ms += t;
			}
			return new long[] {count, ms};
		}

		MemoryUsage heap() {
			try {
				return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
			} catch (Throwable e) {
				return null;
			}
		}

		boolean write(Freeze f, boolean last) {
			try {
				File out = new File(dir, "freeze-" + f.name + ".txt");
				Files.createDirectories(dir.toPath());
				File tmp = new File(dir, "freeze-" + f.name + ".tmp");
				Files.write(tmp.toPath(), f.render(last, System.nanoTime()).getBytes(StandardCharsets.UTF_8));
				Files.move(tmp.toPath(), out.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
				if (last) prune();
				return true;
			} catch (Exception ignored) {
				return false;
			}
		}

		void prune() {
			File[] files = dir.listFiles((parent, name) -> name.startsWith("freeze-") && name.endsWith(".txt"));
			if (files == null || files.length <= KEEP_FILES) return;
			java.util.Arrays.sort(files, new Comparator<File>() {
				public int compare(File a, File b) {
					return a.getName().compareTo(b.getName());
				}
			});
			for (int i = 0; i < files.length - KEEP_FILES; i++) {
				files[i].delete();
			}
		}
	}

	/** Milliseconds since JVM start (the clock the GC log's uptime decorator uses), or 0. */
	private static long jvmUptimeMs() {
		try {
			return ManagementFactory.getRuntimeMXBean().getUptime();
		} catch (Throwable e) {
			return 0L;
		}
	}

	private static String activity() {
		StringBuilder sb = new StringBuilder();
		long now = System.nanoTime();
		synchronized (actAt) {
			for (int i = 0; i < ACTIVITY; i++) {
				int at = (actNext + i) % ACTIVITY;
				if (actLabel[at] == null) continue;
				sb.append(String.format("  %7.2fs ago  %s %d%n", (now - actAt[at]) / 1e9, actLabel[at], actValue[at])); // i18n-ignore
			}
		}
		return sb.toString();
	}

	/** Empty while the game is crashing: no all-threads dump then. */
	static String otherThreads(Thread client) {
		StringBuilder sb = new StringBuilder();
		Map<Thread, StackTraceElement[]> all = CrashDiagnostics.allStackTraces();
		if (all == null) return "";
		for (Map.Entry<Thread, StackTraceElement[]> e : all.entrySet()) {
			if (e.getKey() == client) continue;
			Thread th = e.getKey();
			sb.append("thread \"").append(th.getName()).append("\" ").append(th.getState()).append('\n');
			StackTraceElement[] s = e.getValue();
			for (int i = 0; i < s.length && i < 25; i++) sb.append("    at ").append(s[i]).append('\n');
		}
		return sb.toString();
	}

	/** Read only the sampled thread's lock details on the fatal logging path. */
	static String waitedOn(long id) {
		if (CrashDiagnostics.isCrashing()) return CRASHING_NOTE;
		try {
			ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(id, 0);
			if (info == null) return "  Sampled thread exited before lock capture.\n"; // i18n-ignore
			if (info.getLockInfo() == null) return "  No waited-on lock reported by JVM.\n"; // i18n-ignore
			StringBuilder text = new StringBuilder("  Waiting on ").append(info.getLockInfo()).append('\n'); // i18n-ignore
			if (info.getLockOwnerId() >= 0) {
				text.append("  Owner \"").append(info.getLockOwnerName()).append("\" id=") // i18n-ignore
						.append(info.getLockOwnerId()).append('\n');
			}
			return text.toString();
		} catch (Throwable unavailable) {
			return "  Lock diagnostics unavailable.\n"; // i18n-ignore
		}
	}

	/** Best effort: unsupported management features must never prevent the freeze file. */
	static String blockedOn(long clientId) {
		return blockedOn(clientId, true);
	}

	static String blockedOn(long clientId, boolean scanDeadlocks) {
		try {
			return blockedOn(ManagementFactory.getThreadMXBean(), clientId, scanDeadlocks);
		} catch (Throwable unavailable) {
			return "  Lock diagnostics unavailable: " + unavailable.getClass().getSimpleName() + '\n'; // i18n-ignore: diagnostics
		}
	}

	static String blockedOn(ThreadMXBean bean, long clientId) {
		return blockedOn(bean, clientId, true);
	}

	/** {@code scanDeadlocks} asks the JVM about every thread, so only the late dump does it. */
	static String blockedOn(ThreadMXBean bean, long clientId, boolean scanDeadlocks) {
		if (CrashDiagnostics.isCrashing()) return CRASHING_NOTE;
		StringBuilder sb = new StringBuilder();
		ThreadInfo owner = null;
		try {
			ThreadInfo client = threadInfo(bean, new long[] {clientId}, sb)[0];
			if (client == null) {
				sb.append("  Sampled thread exited before lock capture.\n"); // i18n-ignore: diagnostics
			} else {
				sb.append("  Sampled "); // i18n-ignore: diagnostics
				threadLabel(sb, client);
				if (client.getLockInfo() != null) {
					sb.append("  Waiting on ").append(client.getLockInfo()).append('\n'); // i18n-ignore: diagnostics
					if (client.getLockOwnerId() >= 0) {
						try {
							owner = threadInfo(bean, new long[] {client.getLockOwnerId()}, sb)[0];
						} catch (Throwable ignored) { }
						sb.append("  Owner \"").append(client.getLockOwnerName()).append("\" id=") // i18n-ignore: diagnostics
								.append(client.getLockOwnerId());
						sb.append(" state=").append(owner == null ? "unavailable (exited or access denied)" : owner.getThreadState()).append('\n'); // i18n-ignore: diagnostics
					} else {
						sb.append("  Owner unavailable (unowned wait/park or JVM did not report one).\n"); // i18n-ignore: diagnostics
					}
				} else {
					sb.append("  No waited-on lock reported by JVM.\n"); // i18n-ignore: diagnostics
				}
			}
		} catch (Crashing crashing) {
			return CRASHING_NOTE;
		} catch (Throwable unavailable) {
			sb.append("  Lock diagnostics unavailable: ").append(unavailable.getClass().getSimpleName()).append('\n'); // i18n-ignore: diagnostics
		}
		// Keep cycle edges ahead of potentially long stacks for bounded upload snapshots.
		// Try this independently even when the client/owner information was denied or disappeared.
		if (scanDeadlocks) {
			deadlocks(sb, bean);
		} else {
			sb.append("  Deadlock scan: only if the freeze lasts 10 s\n"); // i18n-ignore: diagnostics
		}
		if (owner != null) {
			sb.append("  Owner stack (full, with locked monitors when supported):\n"); // i18n-ignore: diagnostics
			try {
				threadStack(sb, owner);
			} catch (Throwable unavailable) {
				sb.append("  Owner stack unavailable: ").append(unavailable.getClass().getSimpleName()).append('\n'); // i18n-ignore: diagnostics
			}
		}
		return sb.toString();
	}

	/**
	 * Another thread's stack, or empty while the game is crashing: on JDK 8-17 even a single-thread
	 * getStackTrace() is a VM_ThreadDump safepoint operation, the kind that killed the JVM in #1085.
	 */
	static StackTraceElement[] stackOf(Thread t) {
		if (CrashDiagnostics.isCrashing()) return new StackTraceElement[0];
		return stackSource.apply(t);
	}

	/** Test seam for the real stack capture. */
	static java.util.function.Function<Thread, StackTraceElement[]> stackSource = Thread::getStackTrace;

	private static final String CRASHING_NOTE = "  Skipped: the game is crashing, no thread queries.\n"; // i18n-ignore: diagnostics

	/** Thrown right before a thread query when the game started crashing meanwhile. */
	private static final class Crashing extends RuntimeException {
		Crashing() { super(null, null, false, false); }
	}

	/** Every ThreadMXBean query that can stop the world goes through here or {@link #deadlocks}. */
	private static void checkNotCrashing() {
		if (CrashDiagnostics.isCrashing()) throw new Crashing();
	}

	private static ThreadInfo[] threadInfo(ThreadMXBean bean, long[] ids, StringBuilder sb) {
		checkNotCrashing();
		try {
			// The array overload is available on Java 8, unlike newer depth-limited overloads.
			boolean monitors = bean.isObjectMonitorUsageSupported();
			boolean synchronizers = bean.isSynchronizerUsageSupported();
			if (!monitors || !synchronizers) {
				sb.append("  JVM lock detail support: monitors=").append(monitors).append(", synchronizers=").append(synchronizers).append('\n'); // i18n-ignore: diagnostics
			}
			return bean.getThreadInfo(ids, monitors, synchronizers);
		} catch (Throwable unsupported) {
			sb.append("  Locked monitor/synchronizer details unavailable; using basic thread info.\n"); // i18n-ignore: diagnostics
			checkNotCrashing();
			return bean.getThreadInfo(ids, Integer.MAX_VALUE);
		}
	}

	private static void deadlocks(StringBuilder sb, ThreadMXBean bean) {
		long[] ids;
		boolean monitorsOnly = false;
		try {
			checkNotCrashing();
			try {
				ids = bean.findDeadlockedThreads();
			} catch (Throwable unsupported) {
				monitorsOnly = true;
				checkNotCrashing();
				ids = bean.findMonitorDeadlockedThreads();
			}
			sb.append(monitorsOnly ? "  Deadlocks (monitors only): " : "  Deadlocks: "); // i18n-ignore: diagnostics
			if (ids == null || ids.length == 0) {
				sb.append("none detected\n"); // i18n-ignore: diagnostics
				return;
			}
			sb.append("cycle(s) detected\n"); // i18n-ignore: diagnostics
			ThreadInfo[] threads = threadInfo(bean, ids, sb);
			for (ThreadInfo t : threads) {
				if (t == null) continue;
				sb.append("    ");
				threadLabel(sb, t);
				sb.append("      waits on ").append(t.getLockInfo()).append(" -> owner \"") // i18n-ignore: diagnostics
						.append(t.getLockOwnerName()).append("\" id=").append(t.getLockOwnerId()).append('\n');
			}
		} catch (Crashing crashing) {
			sb.append("  Deadlock scan skipped: the game is crashing.\n"); // i18n-ignore: diagnostics
		} catch (Throwable unavailable) {
			sb.append("  Deadlock detection unavailable: ").append(unavailable.getClass().getSimpleName()).append('\n'); // i18n-ignore: diagnostics
		}
	}

	private static void threadLabel(StringBuilder sb, ThreadInfo t) {
		sb.append('"').append(t.getThreadName()).append("\" id=").append(t.getThreadId())
				.append(" state=").append(t.getThreadState()).append('\n');
	}

	private static void threadStack(StringBuilder sb, ThreadInfo t) {
		StackTraceElement[] stack = t.getStackTrace();
		MonitorInfo[] monitors = t.getLockedMonitors();
		for (int i = 0; i < stack.length; i++) {
			sb.append("    at ").append(stack[i]).append('\n');
			for (MonitorInfo m : monitors) {
				if (m.getLockedStackDepth() == i) sb.append("      - locked ").append(m).append('\n'); // i18n-ignore: diagnostics
			}
		}
		for (MonitorInfo m : monitors) {
			if (m.getLockedStackDepth() < 0) sb.append("      - locked (location unavailable) ").append(m).append('\n'); // i18n-ignore: diagnostics
		}
		for (java.lang.management.LockInfo lock : t.getLockedSynchronizers()) {
			sb.append("      - locked synchronizer ").append(lock).append('\n'); // i18n-ignore: diagnostics
		}
	}

	static boolean wholeJvmStalled(long stallNanos, long freezeNanos) {
		return stallNanos > 0 && freezeNanos > 0 && stallNanos * 2 >= freezeNanos;
	}

	/** One freeze: its samples, deduplicated. */
	static final class Freeze {
		long beat, end, wallStart;
		boolean focused, inWorld;
		long[] gcBefore, gcAfter;
		MemoryUsage heapBefore, heapAfter;
		String activity = "", others = "", name = "", blocked = "", screenClass = "unknown";
		String serverTrigger = "", pairedThreads = "";
		int samples;
		boolean deepDone;
		long maxSampleNanos, maxGapNanos, stallNanos, uptimeStartMs;
		final Map<String, Integer> stacks = new LinkedHashMap<String, Integer>();
		final Map<String, Integer> tops = new HashMap<String, Integer>();
		final Map<String, Integer> frames = new HashMap<String, Integer>();
		final Map<String, Integer> innermost = new HashMap<String, Integer>();
		final Map<String, Integer> arcticFrames = new HashMap<String, Integer>();
		Thread.State lastState = Thread.State.RUNNABLE;

		void add(StackTraceElement[] stack, Thread.State state) {
			if (samples >= MAX_SAMPLES) return;
			samples++;
			lastState = state;
			StringBuilder sb = new StringBuilder();
			java.util.Set<String> seen = new java.util.HashSet<String>();
			String arctic = null;
			for (int i = 0; i < stack.length && i < MAX_DEPTH; i++) {
				String s = stack[i].toString();
				sb.append("    at ").append(s).append('\n');
				if (seen.add(s)) {
					bump(frames, s);
					Integer depth = innermost.get(s);
					if (depth == null || i < depth) innermost.put(s, i);
				}
				if (arctic == null && stack[i].getClassName().startsWith("com.arcticlauncher.")) {
					arctic = s;
					bump(arcticFrames, s);
				}
			}
			if (stack.length > 0) bump(tops, stack[0].toString());
			if (stacks.size() < 50 || stacks.containsKey(sb.toString())) bump(stacks, sb.toString());
		}

		/**
		 * Time the sampler itself lost to a JVM-wide pause: a sample slower than expected (getStackTrace
		 * needs a safepoint) or a gap well over the 500 ms sleep (the watchdog thread was stopped too).
		 */
		void sampled(long gapNanos, long tookNanos) {
			if (tookNanos > maxSampleNanos) maxSampleNanos = tookNanos;
			if (gapNanos > maxGapNanos) maxGapNanos = gapNanos;
			stalled(gapNanos, tookNanos);
		}

		void stalled(long gapNanos, long tookNanos) {
			long lost = Math.max(tookNanos > STALL_SLOW_NANOS ? tookNanos : 0L,
					gapNanos > STALL_GAP_NANOS ? gapNanos - SAMPLE_INTERVAL_NANOS : 0L);
			stallNanos += lost;
		}

		/** True when the sampler lost at least half of the freeze to JVM-wide pauses. */
		boolean wholeJvmStalled(long now) {
			return FreezeWatchdog.wholeJvmStalled(stallNanos, (long) (seconds(now) * 1e9));
		}

		static void bump(Map<String, Integer> m, String k) {
			Integer v = m.get(k);
			m.put(k, v == null ? 1 : v + 1);
		}

		double seconds(long now) {
			return ((end != 0 ? end : now) - beat) / 1e9;
		}

		static String best(Map<String, Integer> m) {
			String top = null;
			int n = 0;
			for (Map.Entry<String, Integer> e : m.entrySet()) {
				if (e.getValue() > n) {
					n = e.getValue();
					top = e.getKey();
				}
			}
			return top;
		}

		String summary() {
			String top = best(tops);
			String arctic = best(arcticFrames);
			String subject = serverTrigger.isEmpty() ? "game froze" : "server tick stall"; // i18n-ignore
			StringBuilder sb = new StringBuilder(String.format(java.util.Locale.ROOT, "Arctic: %s for %.1fs", subject, seconds(System.nanoTime()))); // i18n-ignore
			if (wholeJvmStalled(System.nanoTime())) {
				// Whatever the client thread was running was only waiting with everything else.
				sb.append(", whole game paused (JVM-wide stall)"); // i18n-ignore
				if (top != null) sb.append(serverTrigger.isEmpty() ? "; client thread last seen in " // i18n-ignore
						: "; server thread last seen in ").append(top); // i18n-ignore // i18n-ignore
			} else {
				sb.append(top == null ? ", no stack captured" : ", mostly in " + top); // i18n-ignore
				if (arctic != null && !arctic.equals(top)) sb.append(" (Arctic code: ").append(arctic).append(')');
			}
			String tag = tag();
			if (!tag.isEmpty()) sb.append(" [").append(tag).append(']');
			return sb.toString();
		}

		String tag() {
			StringBuilder sb = new StringBuilder();
			if (!focused) sb.append("window unfocused/minimized - may be normal"); // i18n-ignore
			if (!inWorld) sb.append(sb.length() > 0 ? ", " : "").append("not in a world (menu/loading) - may be normal"); // i18n-ignore
			return sb.toString();
		}

		String render(boolean complete, long now) {
			java.util.Locale l = java.util.Locale.ROOT;
			StringBuilder sb = new StringBuilder();
			sb.append(summary()).append('\n');
			sb.append(String.format(l, "started: %s%n", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS").format(new Date(wallStart))));
			sb.append(String.format(l, "duration: %.2fs%s%n", seconds(now), complete ? "" : " (still frozen when written)")); // i18n-ignore
			sb.append(String.format(l, "jvm uptime at start: %.3fs%n", uptimeStartMs / 1e3)); // i18n-ignore
			sb.append("context: window ").append(focused ? "focused" : "NOT focused/minimized").append(", ") // i18n-ignore
					.append(inWorld ? "in a world" : "no world (menu/loading screen)") // i18n-ignore: diagnostics
					.append(", screen: ").append(screenClass).append('\n'); // i18n-ignore
			if (!serverTrigger.isEmpty()) sb.append("server evidence: ").append(serverTrigger).append('\n'); // i18n-ignore
			sb.append("samples: ").append(samples)
					.append(serverTrigger.isEmpty() ? " client-thread stacks, one per ~500 ms" : " server-thread stacks") // i18n-ignore
					.append("; thread state at last sample ").append(lastState).append('\n'); // i18n-ignore
			sb.append(String.format(l, "sampler: slowest getStackTrace %.0f ms, largest gap between samples %.0f ms%s%n", maxSampleNanos / 1e6, maxGapNanos / 1e6, // i18n-ignore
					maxSampleNanos > 400_000_000L || maxGapNanos > 900_000_000L ? "  <- the whole JVM stalled (GC / safepoint / OS)" : "")); // i18n-ignore
			if (wholeJvmStalled(now)) {
				sb.append(String.format(l, "jvm stall: %.1fs of %.1fs lost to JVM-wide pauses (whole game paused)%n", stallNanos / 1e9, seconds(now))); // i18n-ignore
			}
			if (gcBefore != null && gcAfter != null) {
				sb.append(String.format(l, "gc during freeze: %d collections, %d ms%n", gcAfter[0] - gcBefore[0], gcAfter[1] - gcBefore[1])); // i18n-ignore
			}
			if (heapBefore != null) {
				sb.append(String.format(l, "heap: %d MB used of %d MB max at start", heapBefore.getUsed() >> 20, heapBefore.getMax() >> 20)); // i18n-ignore
				if (heapAfter != null) sb.append(String.format(l, ", %d MB at end", heapAfter.getUsed() >> 20)); // i18n-ignore
				sb.append('\n');
			}
			if (!pairedThreads.isEmpty()) sb.append("\n== Server and client threads ==\n").append(pairedThreads); // i18n-ignore
			sb.append("\n== Blocked on ==\n").append(blocked); // i18n-ignore: diagnostics
			sb.append("\n== Where the time went (frames present in the most samples) ==\n");
			List<Map.Entry<String, Integer>> top = sorted(frames);
			// Same share of samples: the frame closest to the top of the stack (where the time is spent) first.
			Collections.sort(top, new Comparator<Map.Entry<String, Integer>>() {
				public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
					if (!a.getValue().equals(b.getValue())) return b.getValue() - a.getValue();
					return innermost.get(a.getKey()) - innermost.get(b.getKey());
				}
			});
			for (int i = 0; i < top.size() && i < 12; i++) {
				sb.append(String.format(l, "  %3d%%  %s%n", top.get(i).getValue() * 100 / Math.max(1, samples), top.get(i).getKey()));
			}
			sb.append(serverTrigger.isEmpty() ? "\n== Distinct client-thread stacks (count of samples) ==\n"
					: "\n== Distinct server-thread stacks (count of samples) ==\n");
			int n = 0;
			for (Map.Entry<String, Integer> e : sorted(stacks)) {
				sb.append("\n[").append(e.getValue()).append("x] stack ").append(++n).append('\n').append(e.getKey());
			}
			sb.append("\n== Recent Arctic feature activity before the freeze (oldest first) ==\n");
			sb.append(activity.isEmpty() ? "  (none recorded)\n" : activity); // i18n-ignore
			if (!others.isEmpty()) sb.append("\n== All other threads (captured once, after 10 s of freeze) ==\n").append(others);
			return sb.toString();
		}

		static List<Map.Entry<String, Integer>> sorted(Map<String, Integer> m) {
			List<Map.Entry<String, Integer>> l = new ArrayList<Map.Entry<String, Integer>>(m.entrySet());
			Collections.sort(l, new Comparator<Map.Entry<String, Integer>>() {
				public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
					return b.getValue() - a.getValue();
				}
			});
			return l;
		}
	}
}
