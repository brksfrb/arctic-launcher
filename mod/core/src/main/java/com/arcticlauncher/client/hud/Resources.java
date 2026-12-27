package com.arcticlauncher.client.hud;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;

/**
 * The computer's numbers for the resource widgets: the game's and the whole machine's CPU load,
 * the machine's memory, and how fast the game allocates memory. All OS/MXBean queries run on a
 * low-priority background daemon thread (never on the render thread, where Windows PDH queries
 * inside {@code OperatingSystemMXBean.getCpuLoad()} can stall frames for 15–80 ms).
 */
final class Resources {
	private static final long POLL_MS = 1000L;
	private static final long IDLE_MS = 10_000L;
	private static final double MB = 1024 * 1024;

	private static final Object OS = ManagementFactory.getOperatingSystemMXBean();
	private static final Method PROCESS_CPU = method("getProcessCpuLoad");
	private static final Method SYSTEM_CPU = firstMethod("getCpuLoad", "getSystemCpuLoad");
	private static final Method TOTAL_RAM = method("getTotalPhysicalMemorySize");
	private static final Method FREE_RAM = method("getFreePhysicalMemorySize");

	private static volatile double processCpu = -1;
	private static volatile double systemCpu = -1;
	private static volatile double[] memory;
	private static volatile double allocRate = -1;
	private static volatile long askedAt;
	private static Thread thread;

	private Resources() {}

	private static Method method(String name) {
		try {
			// The interface is exported; the bean's own class is not (Java 16+ refuses to open it).
			return Class.forName("com.sun.management.OperatingSystemMXBean").getMethod(name);
		} catch (Throwable t) {
			return null;
		}
	}

	private static Method firstMethod(String... names) {
		for (String name : names) {
			Method m = method(name);
			if (m != null) {
				return m;
			}
		}
		return null;
	}

	private static double number(Method m) {
		if (m == null) {
			return -1;
		}
		try {
			Object v = m.invoke(OS);
			return v instanceof Number ? ((Number) v).doubleValue() : -1;
		} catch (Throwable t) {
			return -1;
		}
	}

	private static void touch() {
		askedAt = System.currentTimeMillis();
		if (thread != null && thread.isAlive()) {
			return;
		}
		startThread();
	}

	private static synchronized void startThread() {
		if (thread != null && thread.isAlive()) {
			return;
		}
		Thread t = new Thread(Resources::run, "Arctic Resource stats"); // i18n-ignore: thread name
		t.setDaemon(true);
		t.setPriority(Thread.MIN_PRIORITY);
		thread = t;
		t.start();
	}

	private static void run() {
		long allocAt = 0;
		long allocUsed = 0;
		while (System.currentTimeMillis() - askedAt < IDLE_MS) {
			try {
				processCpu = number(PROCESS_CPU);
				systemCpu = number(SYSTEM_CPU);

				double total = number(TOTAL_RAM);
				double free = number(FREE_RAM);
				memory = (total > 0 && free >= 0) ? new double[] {(total - free) / MB, total / MB} : null;

				long now = System.nanoTime();
				Runtime rt = Runtime.getRuntime();
				long used = rt.totalMemory() - rt.freeMemory();
				if (allocAt != 0 && used >= allocUsed) {
					double dt = (now - allocAt) / 1e9;
					if (dt > 0) {
						allocRate = (used - allocUsed) / MB / dt;
					}
				}
				allocAt = now;
				allocUsed = used;

				Thread.sleep(POLL_MS);
			} catch (InterruptedException e) {
				return;
			} catch (Throwable ignored) {
			}
		}
	}

	/** The game's share of the whole CPU in percent, or -1 when the JVM can't say. */
	static double gameCpu() {
		touch();
		return percent(processCpu);
	}

	/** The whole machine's CPU load in percent, or -1. */
	static double systemCpu() {
		touch();
		return percent(systemCpu);
	}

	private static double percent(double load) {
		return load < 0 ? -1 : Math.min(100, load * 100);
	}

	/** {used MB, total MB} of the machine's memory, or null when the JVM can't say. */
	static double[] systemMemory() {
		touch();
		return memory;
	}

	/**
	 * MB per second the game fills the heap with (garbage included), from how much the used heap grew
	 * since the last sample; a collection in between makes it fall, and that interval keeps the
	 * previous number. -1 until the first number.
	 */
	static double allocationMbPerSecond() {
		touch();
		return allocRate;
	}
}
