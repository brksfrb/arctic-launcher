package com.arcticlauncher.client.hud;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * The graphics card's load and video memory. Reads from a single persistent streaming tool
 * ({@code nvidia-smi -l 2} on NVIDIA, kernel sysfs on Linux AMD, or {@code typeperf -si 3} on
 * Windows non-NVIDIA) on a low-priority background daemon thread instead of spawning new processes
 * every 2 seconds (which causes NVML / PDH micro-stutters). Stops automatically when idle.
 */
final class Gpu {
	private static final long POLL_MS = 2000;
	/** The thread stops polling this long after the last widget asked. */
	private static final long IDLE_MS = 10_000;

	private static volatile double load = -1;
	private static volatile double usedMb = -1;
	private static volatile double totalMb = -1;
	private static volatile long askedAt;
	private static Thread thread;
	/** Sources that failed once are not tried again. */
	private static boolean nvidiaFailed;
	private static boolean sysfsFailed;
	private static boolean countersFailed;

	private Gpu() {}

	/** GPU load in percent, or -1. */
	static double load() {
		touch();
		return load;
	}

	/** Used video memory in MB, or -1. */
	static double usedMb() {
		touch();
		return usedMb;
	}

	/** Total video memory in MB, or -1 (not every source knows it). */
	static double totalMb() {
		touch();
		return totalMb;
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
		Thread t = new Thread(Gpu::run, "Arctic GPU stats"); // i18n-ignore: thread name
		t.setDaemon(true);
		t.setPriority(Thread.MIN_PRIORITY);
		thread = t;
		t.start();
	}

	private static void run() {
		while (isActive()) {
			try {
				if (!nvidiaFailed && streamNvidia()) {
					continue;
				}
				nvidiaFailed = true;
				if (!sysfsFailed && pollSysfsLoop()) {
					continue;
				}
				sysfsFailed = true;
				if (!countersFailed && streamWindowsCounters()) {
					continue;
				}
				countersFailed = true;
				load = -1;
				usedMb = -1;
				totalMb = -1;
				return;
			} catch (InterruptedException e) {
				return;
			} catch (Throwable t) {
				load = -1;
				return;
			}
		}
	}

	private static boolean isActive() {
		return System.currentTimeMillis() - askedAt < IDLE_MS;
	}

	/** Streams one persistent {@code nvidia-smi -l 2} process so NVML initializes only once. */
	private static boolean streamNvidia() {
		if (streamNvidiaCmd("nvidia-smi")) {
			return true;
		}
		return isWindows() && streamNvidiaCmd("C:\\Windows\\System32\\nvidia-smi.exe");
	}

	private static boolean streamNvidiaCmd(String exe) {
		Process p = null;
		boolean gotAny = false;
		try {
			ProcessBuilder pb = new ProcessBuilder(
					exe, "--query-gpu=utilization.gpu,memory.used,memory.total", "--format=csv,noheader,nounits", "-l", "2");
			pb.redirectErrorStream(true);
			p = pb.start();
			try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
				String line;
				while (isActive() && (line = r.readLine()) != null) {
					String[] parts = line.split(",");
					if (parts.length < 3) {
						continue;
					}
					try {
						load = Double.parseDouble(parts[0].trim());
						usedMb = Double.parseDouble(parts[1].trim());
						totalMb = Double.parseDouble(parts[2].trim());
						gotAny = true;
					} catch (NumberFormatException ignored) {
					}
				}
			}
		} catch (IOException e) {
			return false;
		} finally {
			if (p != null) {
				p.destroyForcibly();
			}
		}
		return gotAny;
	}

	private static boolean pollSysfsLoop() throws InterruptedException {
		File[] cards = new File("/sys/class/drm").listFiles();
		if (cards == null) {
			return false;
		}
		File busy = null;
		File used = null;
		File total = null;
		for (File card : cards) {
			File b = new File(card, "device/gpu_busy_percent");
			if (card.getName().startsWith("card") && b.isFile()) {
				busy = b;
				used = new File(card, "device/mem_info_vram_used");
				total = new File(card, "device/mem_info_vram_total");
				break;
			}
		}
		if (busy == null) {
			return false;
		}
		while (isActive()) {
			try {
				load = Double.parseDouble(read(busy));
				usedMb = used.isFile() ? Double.parseDouble(read(used)) / 1048576 : -1;
				totalMb = total.isFile() ? Double.parseDouble(read(total)) / 1048576 : -1;
			} catch (IOException | NumberFormatException e) {
				return false;
			}
			Thread.sleep(POLL_MS);
		}
		return true;
	}

	private static String read(File f) throws IOException {
		return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
	}

	/** Streams one persistent {@code typeperf -si 3} process for Windows non-NVIDIA GPUs. */
	private static boolean streamWindowsCounters() {
		if (!isWindows()) {
			return false;
		}
		Process p = null;
		boolean gotAny = false;
		try {
			ProcessBuilder pb = new ProcessBuilder(
					"typeperf",
					"\\GPU Engine(*engtype_3D)\\Utilization Percentage", // i18n-ignore
					"-si", "3");
			pb.redirectErrorStream(true);
			p = pb.start();
			try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
				String line;
				while (isActive() && (line = r.readLine()) != null) {
					if (!line.startsWith("\"") || line.startsWith("\"(PDH-CSV")) {
						continue;
					}
					String[] cells = line.split("\",\"");
					double sum = 0;
					boolean any = false;
					for (int i = 1; i < cells.length; i++) {
						try {
							sum += Double.parseDouble(cells[i].replace("\"", "").trim());
							any = true;
						} catch (NumberFormatException ignored) {
						}
					}
					if (any) {
						load = Math.min(100, sum);
						usedMb = -1;
						totalMb = -1;
						gotAny = true;
					}
				}
			}
		} catch (IOException e) {
			return false;
		} finally {
			if (p != null) {
				p.destroyForcibly();
			}
		}
		return gotAny;
	}

	private static boolean isWindows() {
		return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
	}
}
