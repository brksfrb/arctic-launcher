package com.arcticlauncher.client;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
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
				WorkerPriority.COMMON_POOL.execute(() -> on.complete(Thread.currentThread()));
				return on.get(10, TimeUnit.SECONDS);
			});
			assertEquals(Thread.NORM_PRIORITY, ran.getPriority());
			assertFalse(ran instanceof ForkJoinWorkerThread && ((ForkJoinWorkerThread) ran).getPool() == workers,
					"not on the worker pool");
		}
		assertEquals(LOWERED, (int) onWorker(() -> Thread.currentThread().getPriority()));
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
		assertTrue(mixin.contains("thenApplyAsync(then, WorkerPriority.COMMON_POOL)"));
		assertTrue(adapter("common.gradle").contains(
				"workerCommonPool: (atLeast('1.20.5') && !atLeast('1.21')) || (atLeast('26.1') && !atLeast('26.2'))"));
		assertTrue(adapter("src/main/resources/arctic.mixins.json").matches("(?s).*<% if \\(workerCommonPool\\) \\{ %>\\s+\"WorkerCommonPoolMixin\".*"));
	}
}
