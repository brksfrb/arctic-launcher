package com.arcticlauncher.client;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

class WorkerPriorityTest {
	private static final int LOWERED = Thread.NORM_PRIORITY - 1;
	/** The game's I/O pool factory: a bare thread, no priority set (Util.makeIoExecutor). */
	private static final ThreadFactory GAME_IO_FACTORY = task -> new Thread(task, "IO-Worker-test");

	/** A pool made the way the hook makes the game's: its own factory, lowered. */
	private final ForkJoinPool workers = new ForkJoinPool(2,
			WorkerPriority.lower(ForkJoinPool.defaultForkJoinWorkerThreadFactory), null, true);
	private ExecutorService io;

	@AfterEach void stopPools() {
		workers.shutdownNow();
		if (io != null) {
			io.shutdownNow();
		}
	}

	private <T> T onWorker(Callable<T> task) throws Exception {
		return workers.submit(task).get(10, TimeUnit.SECONDS);
	}

	/** The pool thread started for work that a worker hands to the pool (the game's chunk scans, from 1.16). */
	private Thread poolThreadFirstNeededByAWorker(ExecutorService pool) throws Exception {
		return onWorker(() -> pool.submit(Thread::currentThread).get(10, TimeUnit.SECONDS));
	}

	@Test void workersRunOneStepBelowNormal() throws Exception {
		assertEquals(LOWERED, WorkerPriority.PRIORITY);
		assertEquals(LOWERED, (int) onWorker(() -> Thread.currentThread().getPriority()));
		assertEquals(Thread.NORM_PRIORITY, Thread.currentThread().getPriority(), "the test thread is a normal one");
	}

	/** What the review found: without the guard, an I/O thread first needed by a worker starts lowered and stays so. */
	@Test void anUnguardedPoolFedByAWorkerInheritsTheLoweredPriority() throws Exception {
		io = Executors.newCachedThreadPool(GAME_IO_FACTORY);
		Thread ioThread = poolThreadFirstNeededByAWorker(io);
		assertEquals(LOWERED, ioThread.getPriority(), "kept after its first task, for whatever it runs next");
	}

	@Test void ioThreadsFirstNeededByAWorkerAreNormalAndStayNormal() throws Exception {
		io = Executors.newCachedThreadPool(WorkerPriority.normal(GAME_IO_FACTORY));
		for (int round = 0; round < 5; round++) {
			Thread ioThread = poolThreadFirstNeededByAWorker(io);
			assertEquals("IO-Worker-test", ioThread.getName());
			assertEquals(Thread.NORM_PRIORITY, ioThread.getPriority());
		}
		assertEquals(LOWERED, (int) onWorker(() -> Thread.currentThread().getPriority()), "the worker itself stays lowered");
	}

	@Test void theGuardedFactoryKeepsTheGameFactorysThread() throws Exception {
		ThreadFactory guarded = WorkerPriority.normal(task -> {
			Thread t = new Thread(task, "IO-Worker-7");
			t.setDaemon(true);
			return t;
		});
		Thread made = onWorker(() -> guarded.newThread(() -> { }));
		assertEquals("IO-Worker-7", made.getName());
		assertTrue(made.isDaemon());
		assertEquals(Thread.NORM_PRIORITY, made.getPriority());
		assertNull(WorkerPriority.normal(null));
		assertNull(onWorker(() -> WorkerPriority.normal(task -> null).newThread(() -> { })), "a factory that refuses stays refused");
	}

	/** Only a lowered worker's hand-me-down is corrected: the render thread's I/O threads have always run raised. */
	@Test void threadsMadeByOtherThreadsKeepWhatTheGameGaveThem() throws Exception {
		ThreadFactory guarded = WorkerPriority.normal(GAME_IO_FACTORY);
		AtomicInteger fromRaised = new AtomicInteger();
		AtomicInteger fromLowButNotAWorker = new AtomicInteger();
		Thread render = new Thread(() -> fromRaised.set(guarded.newThread(() -> { }).getPriority()));
		render.setPriority(Thread.MAX_PRIORITY);
		render.start();
		render.join(10_000);
		Thread quiet = new Thread(() -> fromLowButNotAWorker.set(guarded.newThread(() -> { }).getPriority()));
		quiet.setPriority(Thread.MIN_PRIORITY);
		quiet.start();
		quiet.join(10_000);
		assertEquals(Thread.MAX_PRIORITY, fromRaised.get());
		assertEquals(Thread.MIN_PRIORITY, fromLowButNotAWorker.get());
		assertEquals(Thread.NORM_PRIORITY, guarded.newThread(() -> { }).getPriority());
		Thread own = WorkerPriority.normal(task -> {
			Thread t = new Thread(task);
			t.setPriority(Thread.NORM_PRIORITY + 1);
			return t;
		}).newThread(() -> { });
		assertEquals(Thread.NORM_PRIORITY + 1, own.getPriority(), "a factory's own choice is kept");
		assertTrue(onWorker(() -> WorkerPriority.isLowered(Thread.currentThread())));
		assertFalse(WorkerPriority.isLowered(Thread.currentThread()));
	}

	@Test void threadsMadeAtNormalOnAWorkerAreNormalAndTheWorkerStaysLowered() throws Exception {
		int[] seen = onWorker(() -> {
			int[] out = new int[4];
			out[0] = new Thread(() -> { }).getPriority();
			WorkerPriority.atNormal(() -> out[1] = new Thread(() -> { }).getPriority());
			out[2] = Thread.currentThread().getPriority();
			try {
				WorkerPriority.atNormal(() -> { throw new IllegalStateException("task failed"); });
			} catch (IllegalStateException expected) {
				out[3] = Thread.currentThread().getPriority();
			}
			return out;
		});
		assertEquals(LOWERED, seen[0], "the leak this guards against");
		assertEquals(Thread.NORM_PRIORITY, seen[1]);
		assertEquals(LOWERED, seen[2], "the worker is lowered again afterwards");
		assertEquals(LOWERED, seen[3], "also when the action throws");
	}

	@Test void atNormalLeavesEveryOtherThreadAlone() throws Exception {
		AtomicInteger inside = new AtomicInteger();
		for (int priority : new int[] {Thread.NORM_PRIORITY + 2, Thread.MIN_PRIORITY}) {
			Thread other = new Thread(() -> WorkerPriority.atNormal(() -> inside.set(Thread.currentThread().getPriority())));
			other.setPriority(priority);
			other.start();
			other.join(10_000);
			assertEquals(priority, inside.get());
		}
		WorkerPriority.atNormal(() -> inside.set(Thread.currentThread().getPriority()));
		assertEquals(Thread.NORM_PRIORITY, inside.get());
	}

	/**
	 * A worker's future continued on the common pool: the pool thread started for it must not be a lowered one.
	 * (Handed over on the worker itself, as a future completed by a worker does; a pool thread another test
	 * left behind would hide a regression, the atNormal test above cannot.)
	 */
	@Test void commonPoolWorkHandedOverByAWorkerRunsAtNormalPriority() throws Exception {
		for (int round = 0; round < 20; round++) {
			Thread ran = onWorker(() -> {
				CompletableFuture<Thread> on = new CompletableFuture<>();
				WorkerPriority.atNormal((Executor) ForkJoinPool.commonPool()).execute(() -> on.complete(Thread.currentThread()));
				return on.get(10, TimeUnit.SECONDS);
			});
			assertEquals(Thread.NORM_PRIORITY, ran.getPriority());
			assertFalse(ran instanceof ForkJoinWorkerThread && ((ForkJoinWorkerThread) ran).getPool() == workers,
					"not on the worker pool");
		}
		assertEquals(LOWERED, (int) onWorker(() -> Thread.currentThread().getPriority()));
	}

	/** The executor given is the one that gets the work: each task once, unchanged, handed over at normal priority. */
	@Test void theWrappedExecutorIsTheOneThatGetsTheWork() throws Exception {
		List<Runnable> got = Collections.synchronizedList(new ArrayList<Runnable>());
		List<Integer> priorityAtHandOver = Collections.synchronizedList(new ArrayList<Integer>());
		List<Thread> handedOverOn = Collections.synchronizedList(new ArrayList<Thread>());
		Executor games = task -> {
			got.add(task);
			priorityAtHandOver.add(Thread.currentThread().getPriority());
			handedOverOn.add(Thread.currentThread());
		};
		Executor wrapped = WorkerPriority.atNormal(games);
		List<Runnable> sent = new ArrayList<>();
		for (int i = 0; i < 5; i++) {
			Runnable task = () -> { };
			sent.add(task);
			Thread worker = onWorker(() -> {
				wrapped.execute(task);
				return Thread.currentThread();
			});
			assertSame(worker, handedOverOn.get(i), "handed over on the calling thread, no thread in between");
		}
		assertEquals(sent.size(), got.size());
		for (int i = 0; i < sent.size(); i++) {
			assertSame(sent.get(i), got.get(i), "the task itself, not a wrapper run somewhere else");
			assertEquals(Thread.NORM_PRIORITY, (int) priorityAtHandOver.get(i));
		}
		assertNull(WorkerPriority.atNormal((Executor) null));
	}

	/**
	 * What the second review found: with two processors the common pool has one thread, and Java 25 still uses it
	 * for a future continued without an executor (older Java starts a thread per task there). The hook must keep
	 * whichever the running Java uses. Checked in a two-processor JVM of the Java running the tests (25 in CI).
	 */
	@Test void onTwoCoresTheContinuationRunsWhereTheRunningJavaWouldRunIt() throws Exception {
		Assumptions.assumeTrue(hasDefaultExecutor(), "Java 9+ (the hooked versions run on Java 21 and 25)");
		String classPath = Paths.get(WorkerPriority.class.getProtectionDomain().getCodeSource().getLocation().toURI())
				+ System.getProperty("path.separator")
				+ Paths.get(TwoCoreProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI());
		Process probe = new ProcessBuilder(Paths.get(System.getProperty("java.home"), "bin", "java").toString(),
				"-XX:ActiveProcessorCount=2", "-cp", classPath, TwoCoreProbe.class.getName())
				.redirectErrorStream(true).start();
		String out = new String(readAll(probe.getInputStream()), StandardCharsets.UTF_8);
		assertTrue(probe.waitFor(60, TimeUnit.SECONDS), out);
		assertEquals(0, probe.exitValue(), out);
		assertTrue(out.contains("cpus=2 "), out);
		assertTrue(out.contains(" commonPoolParallelism=1 "), out);
		// The same executor as the game's own call, and the same kind of thread.
		assertTrue(out.contains(" hookedExecutorIsTheFuturesDefault=true "), out);
		assertTrue(out.contains(" hookedOnCommonPool=" + value(out, "vanillaOnCommonPool") + " "), out);
		assertTrue(out.contains(" hookedPriorities=[" + Thread.NORM_PRIORITY + "] "), out);
		if ("true".equals(value(out, "defaultIsCommonPool"))) {
			// Java 25: the pool's one thread is reused, not a new thread per continuation.
			assertEquals("true", value(out, "hookedOnCommonPool"), out);
			assertEquals(value(out, "vanillaThreads"), value(out, "hookedThreads"), out);
			assertEquals("1", value(out, "hookedThreads"), out);
		}
		if (javaFeatureVersion() >= 25) {
			assertEquals("true", value(out, "defaultIsCommonPool"), out);
		}
	}

	private static String value(String out, String key) {
		int at = out.indexOf(" " + key + "=");
		assertTrue(at >= 0, key + " missing in: " + out);
		int from = at + key.length() + 2;
		return out.substring(from, out.indexOf(' ', from));
	}

	private static byte[] readAll(java.io.InputStream in) throws Exception {
		java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
		byte[] buf = new byte[4096];
		for (int n; (n = in.read(buf)) > 0;) {
			out.write(buf, 0, n);
		}
		return out.toByteArray();
	}

	private static boolean hasDefaultExecutor() {
		try {
			CompletableFuture.class.getMethod("defaultExecutor");
			return true;
		} catch (NoSuchMethodException e) {
			return false;
		}
	}

	private static int javaFeatureVersion() {
		String v = System.getProperty("java.specification.version");
		return v.startsWith("1.") ? Integer.parseInt(v.substring(2)) : Integer.parseInt(v);
	}

	/**
	 * Run in its own JVM (two processors): the 26.1.x model-loading pattern, a future completed by a lowered
	 * worker and continued without an executor, once as the game writes it and once as the hook rewrites it.
	 * Prints one line of facts for the test above. (The core is compiled for Java 8, hence the reflection.)
	 */
	public static final class TwoCoreProbe {
		private static final int ROUNDS = 30;

		public static void main(String[] args) throws Exception {
			ForkJoinPool workers = new ForkJoinPool(1,
					WorkerPriority.lower(ForkJoinPool.defaultForkJoinWorkerThreadFactory), null, true);
			Executor defaultExecutor = defaultExecutor(new CompletableFuture<Object>());
			// The hook first, so no pool thread exists yet when a lowered worker first hands work over.
			Set<Thread> hooked = new HashSet<>();
			Set<Integer> hookedPriorities = new java.util.TreeSet<>();
			boolean sameExecutor = true;
			for (int i = 0; i < ROUNDS; i++) {
				CompletableFuture<Object> loaded = new CompletableFuture<>();
				Executor own = defaultExecutor(loaded);
				sameExecutor &= own == defaultExecutor;
				CompletableFuture<Thread> then = loaded.thenApplyAsync(x -> Thread.currentThread(), WorkerPriority.atNormal(own));
				workers.execute(() -> loaded.complete("models"));
				Thread ran = then.get(10, TimeUnit.SECONDS);
				hooked.add(ran);
				hookedPriorities.add(ran.getPriority());
				Thread.sleep(5);
			}
			Set<Thread> vanilla = new HashSet<>();
			for (int i = 0; i < ROUNDS; i++) {
				CompletableFuture<Object> loaded = new CompletableFuture<>();
				CompletableFuture<Thread> then = loaded.thenApplyAsync(x -> Thread.currentThread());
				workers.execute(() -> loaded.complete("models"));
				vanilla.add(then.get(10, TimeUnit.SECONDS));
				Thread.sleep(5);
			}
			System.out.println("java=" + System.getProperty("java.specification.version")
					+ " cpus=" + Runtime.getRuntime().availableProcessors()
					+ " commonPoolParallelism=" + ForkJoinPool.getCommonPoolParallelism()
					+ " defaultIsCommonPool=" + (defaultExecutor == ForkJoinPool.commonPool())
					+ " hookedExecutorIsTheFuturesDefault=" + sameExecutor
					+ " vanillaOnCommonPool=" + allOnCommonPool(vanilla)
					+ " hookedOnCommonPool=" + allOnCommonPool(hooked)
					+ " vanillaThreads=" + vanilla.size()
					+ " hookedThreads=" + hooked.size()
					+ " hookedPriorities=" + hookedPriorities.toString().replace(" ", "")
					+ " end");
			workers.shutdownNow();
		}

		private static Executor defaultExecutor(CompletableFuture<?> future) throws Exception {
			return (Executor) CompletableFuture.class.getMethod("defaultExecutor").invoke(future);
		}

		private static boolean allOnCommonPool(Set<Thread> threads) {
			for (Thread t : threads) {
				if (!(t instanceof ForkJoinWorkerThread) || ((ForkJoinWorkerThread) t).getPool() != ForkJoinPool.commonPool()) {
					return false;
				}
			}
			return true;
		}
	}

	private static String adapter(String relative) throws Exception {
		Path p = Paths.get("..", "versions", "fabric").resolve(relative);
		if (!Files.exists(p)) {
			p = Paths.get("mod", "versions", "fabric").resolve(relative);
		}
		return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
	}

	/** The game's own pools are wired to the guards above, on every version that has them. */
	@Test void theIoPoolHookIsInPlaceWhereverWorkersAreLowered() throws Exception {
		String mixin = adapter("src/main/java/com/arcticlauncher/mod/mixin/WorkerPriorityMixin.java");
		// A class literal (not targets = "..."): mod/check.py then checks each hooked method and call per version.
		assertTrue(mixin.contains("@Mixin(Util.class)"));
		assertTrue(mixin.contains("WorkerPriority.lower(factory)"));
		int io = mixin.indexOf("method = \"makeIoExecutor\"");
		assertTrue(io > 0, "the I/O pool's factory must be hooked");
		String hook = mixin.substring(io);
		assertTrue(hook.contains("Ljava/util/concurrent/Executors;newCachedThreadPool(Ljava/util/concurrent/ThreadFactory;)"));
		assertTrue(hook.contains("WorkerPriority.normal(factory)"));
		// The I/O pool exists from 1.16; the lowered workers from 1.14 (1.14-1.15 have no pool to guard).
		assertTrue(mixin.startsWith("//#if MC >= 1.14"));
		assertTrue(mixin.substring(0, io).matches("(?s).*//#if MC >= 1\\.16\\R\\t/\\*\\*.*"));
		assertTrue(adapter("common.gradle").contains("workerPriority: atLeast('1.14')"));
		assertTrue(adapter("src/main/resources/arctic.mixins.json").matches("(?s).*<% if \\(workerPriority\\) \\{ %>\\s+\"WorkerPriorityMixin\".*"));
	}

	@Test void theCommonPoolHookCoversTheVersionsWithAnExecutorlessContinuation() throws Exception {
		String mixin = adapter("src/main/java/com/arcticlauncher/mod/mixin/WorkerCommonPoolMixin.java");
		assertTrue(mixin.startsWith("//#if MC >= 1.20.5 && MC < 1.21 || MC >= 26.1 && MC < 26.2"));
		// The future's own default executor, not one picked here (see the two-core test above).
		assertTrue(mixin.contains("future.thenApplyAsync(then, WorkerPriority.atNormal(future.defaultExecutor()))"));
		assertTrue(adapter("common.gradle").contains(
				"workerCommonPool: (atLeast('1.20.5') && !atLeast('1.21')) || (atLeast('26.1') && !atLeast('26.2'))"));
		assertTrue(adapter("src/main/resources/arctic.mixins.json").matches("(?s).*<% if \\(workerCommonPool\\) \\{ %>\\s+\"WorkerCommonPoolMixin\".*"));
	}
}
