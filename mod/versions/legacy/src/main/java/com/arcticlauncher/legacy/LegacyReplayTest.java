package com.arcticlauncher.legacy;

import com.arcticlauncher.client.replay.ReplayBackend;
import com.arcticlauncher.client.replay.ReplayMenu;
import com.arcticlauncher.client.replay.ReplayViewer;
import com.arcticlauncher.client.replay.Replays;
import com.arcticlauncher.client.replay.VideoExport;
import com.arcticlauncher.legacy.replay.LegacyReplayPlayback;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.client.MinecraftClient;

/**
 * Development check, only with {@code -Darctic.selftest=replay}: the twin
 * of the modern ReplayTest on old versions (record, keep, leave, watch,
 * jump both ways, first person, a camera path, the menu, a frame grab and
 * a short video), logging "replaytest: ...".
 */
final class LegacyReplayTest {
	private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "arctic-replaytest");
		t.setDaemon(true);
		return t;
	});
	private static final int WAIT_LIMIT_S = Integer.getInteger("arctic.waitlimit", 120);
	private static final AtomicReference<File> manual = new AtomicReference<File>();
	private static long videoSince;

	private LegacyReplayTest() {}

	static boolean requested() {
		String mode = System.getProperty("arctic.selftest");
		return "replay".equals(mode) || "replayfile".equals(mode) || "replayperf".equals(mode) || "replayperfopen".equals(mode) || "replaymid".equals(mode) || "replayfreeze".equals(mode) || "replayexit".equals(mode);
	}

	static void start() {
		if ("replayperf".equals(System.getProperty("arctic.selftest"))) {
			log("perf: scheduled");
			TIMER.schedule(() -> run(() -> LegacyWorldTest.createTestWorld(LegacyReplayTest::perfSession)), 10, TimeUnit.SECONDS);
			return;
		}
		if ("replayperfopen".equals(System.getProperty("arctic.selftest"))) {
			final File file = new File(System.getProperty("arctic.replayfile", ""));
			TIMER.schedule(() -> run(() -> perfOpen(file)), 10, TimeUnit.SECONDS);
			return;
		}
		if ("replayfile".equals(System.getProperty("arctic.selftest"))) {
			// -Darctic.replayfile=<a .mcpr>: just open that recording and say whether the world comes up.
			final File file = new File(System.getProperty("arctic.replayfile", ""));
			log("scheduled, opening " + file.getName());
			TIMER.schedule(() -> run(() -> openFile(file)), 10, TimeUnit.SECONDS);
			return;
		}
		if ("replayexit".equals(System.getProperty("arctic.selftest"))) {
			// -Darctic.replayfile=<a .mcpr>: open it, let it play, leave it, and time the leave.
			final File file = new File(System.getProperty("arctic.replayfile", ""));
			log("exit: scheduled, opening " + file.getName());
			TIMER.schedule(() -> run(() -> leaveTimed(file)), 10, TimeUnit.SECONDS);
			return;
		}
		if ("replayfreeze".equals(System.getProperty("arctic.selftest"))) {
			// -Darctic.replayfile=<a .mcpr> -Darctic.freeze.keys=<dir>: jump around, play to the end, then real
			// key presses (sent by the harness through X) must still reach the game while the replay stands still.
			final File file = new File(System.getProperty("arctic.replayfile", ""));
			log("freeze: scheduled, opening " + file.getName());
			TIMER.schedule(() -> run(() -> freeze(file)), 10, TimeUnit.SECONDS);
			return;
		}
		if ("replaymid".equals(System.getProperty("arctic.selftest"))) {
			// Join a world, wait, then start/stop a manual recording through the same path as the key.
			log("mid: scheduled");
			if (Boolean.getBoolean("arctic.midoff")) {
				// Replay is off while joining; it is switched on only after you are already in the world.
				com.arcticlauncher.client.ArcticClient.config().replayEnabled = false;
			}
			final Runnable later = () -> after(Integer.getInteger("arctic.midwait", 12), LegacyReplayTest::mid);
			if (Boolean.getBoolean("arctic.midserver")) {
				// Already connected to a server (--server): no world to create, just wait for the join.
				TIMER.schedule(() -> run(() -> when("joined the server", () -> MinecraftClient.getInstance().world != null && MinecraftClient.getInstance().player != null, later)), 5, TimeUnit.SECONDS);
			} else {
				TIMER.schedule(() -> run(() -> LegacyWorldTest.createTestWorld(later)), 10, TimeUnit.SECONDS);
			}
			return;
		}
		log("scheduled");
		// Replay and gameplay video are off by default (#97); the self-test needs both.
		com.arcticlauncher.client.ArcticClient.config().replayEnabled = true;
		com.arcticlauncher.client.ArcticClient.config().replayVideoEnabled = true;
		TIMER.schedule(() -> run(() -> LegacyWorldTest.createTestWorld(LegacyReplayTest::record)), 10, TimeUnit.SECONDS);
	}

	private static void run(Runnable r) {
		LegacyHooks.onNextFrame(() -> {
			try {
				r.run();
			} catch (RuntimeException e) {
				ArcticLegacy.LOG.error("replaytest: FAILED step threw", e);
				MinecraftClient.getInstance().scheduleStop();
			}
		});
	}

	private static void log(String message) {
		ArcticLegacy.LOG.info("replaytest: " + message);
	}

	private static void fail(String why) {
		ArcticLegacy.LOG.error("replaytest: FAILED " + why);
		MinecraftClient.getInstance().scheduleStop();
	}

	interface Check {
		boolean ok();
	}

	/** Run {@code then} on the game thread once {@code ready} holds (checked on the game thread). */
	private static void when(final String what, final Check ready, final Runnable then) {
		final long deadline = System.currentTimeMillis() + WAIT_LIMIT_S * 1000L;
		TIMER.schedule(new Runnable() {
			@Override
			public void run() {
				final Runnable self = this;
				LegacyReplayTest.run(() -> {
					if (ready.ok()) {
						log(what);
						then.run();
					} else if (System.currentTimeMillis() > deadline) {
						fail("timed out waiting: " + what + " [video: " + Replays.liveVideo().status() + "; take=" + (Replays.recorder().current() != null) + "]");
					} else {
						TIMER.schedule(self, 250, TimeUnit.MILLISECONDS);
					}
				});
			}
		}, 250, TimeUnit.MILLISECONDS);
	}

	private static void after(int seconds, Runnable then) {
		TIMER.schedule(() -> run(then), seconds, TimeUnit.SECONDS);
	}

	private static void record() {
		if (!Replays.liveVideo().capturing()) { when("live video capture ready", () -> Replays.liveVideo().capturing(), LegacyReplayTest::record); return; }
		if (Replays.recorder().current() == null) {
			fail("nothing is recording in the world");
			return;
		}
		com.arcticlauncher.client.ArcticClient.config().clipSeconds = 3;
		com.arcticlauncher.client.ArcticClient.config().replayAutoExport = false;
		if (!Replays.recorder().startRecording(manual::set)) { fail("manual recording did not start in an existing world"); return; }
		videoSince = System.currentTimeMillis();
		Replays.liveVideo().startRecording();
		log("recording; independent 3s clip buffer enabled");
		LegacyWorldTest.command("time set 6000");
		for (int i = 0; i < 8; i++) {
			after(1 + i, () -> {
				MinecraftClient m = MinecraftClient.getInstance();
				if (m.player == null) {
					return;
				}
				m.player.updatePosition(m.player.x + 1.5, m.player.y, m.player.z);
				m.player.yaw += 30;
				//#if MC >= 1.9
				m.player.swingHand(net.minecraft.util.Hand.MAIN_HAND);
				//#else
				m.player.swingHand();
				//#endif
				LegacyWorldTest.command("setblock ~ ~-1 ~2 minecraft:gold_block");
			});
		}
		after(11, LegacyReplayTest::keep);
		//#if MC >= 1.9
		after(9, () -> LegacyWorldTest.command("playsound minecraft:block.note.pling master @a ~ ~ ~ 1 1"));
		//#else
		after(9, () -> LegacyWorldTest.command("playsound note.pling @a ~ ~ ~ 1 1"));
		//#endif
	}

	private static void mid() {
		if (Boolean.getBoolean("arctic.midoff")) {
			com.arcticlauncher.client.ArcticClient.config().replayEnabled = true;
			log("mid: replay switched on inside the world");
		}
		MinecraftClient mc = MinecraftClient.getInstance();
		log("mid: in world=" + (mc.world != null) + " current take=" + (Replays.recorder().current() != null) + " bufferReady=" + Replays.recorder().bufferReady());
		LegacyWorldTest.shot("mid before recording");
		Replays.toggleRecording();
		log("mid: recording=" + Replays.recording());
		if (!Replays.recording()) { fail("recording did not start in an existing world"); return; }
		LegacyWorldTest.command("time set 6000");
		for (int i = 0; i < 5; i++) {
			after(1 + i, () -> {
				MinecraftClient m = MinecraftClient.getInstance();
				if (m.player == null) return;
				m.player.updatePosition(m.player.x + 1.5, m.player.y, m.player.z);
				m.player.yaw += 30;
				LegacyWorldTest.command("setblock ~ ~-1 ~2 minecraft:gold_block");
			});
		}
		after(8, () -> {
			Replays.toggleRecording();
			when("mid recording saved", () -> Replays.recorder().pendingSaves() == 0 && Replays.folder().listFiles((d, n) -> n.endsWith(".mcpr")) != null
					&& Replays.folder().listFiles((d, n) -> n.endsWith(".mcpr")).length > 0, () -> {
				File[] files = Replays.folder().listFiles((d, n) -> n.endsWith(".mcpr"));
				final File f = files[0];
				log("mid: saved " + f.getName() + " " + f.length() / 1024 + " KB");
				com.arcticlauncher.client.ArcticClient.platform().leaveWorld();
				when("left the world", () -> MinecraftClient.getInstance().world == null, () -> after(3, () -> {
					Replays.watch(f);
					when("mid replay opened", () -> Replays.viewer() != null && (Replays.viewer().ready() || Replays.viewer().status() != null), () -> {
						ReplayViewer v = Replays.viewer();
						log("mid: opened ready=" + v.ready() + " status=" + v.status() + " duration=" + v.duration());
						after(4, () -> { LegacyWorldTest.shot("mid replay playing"); log(v.ready() && v.duration() > 3000 ? "PASSED" : "FAILED mid replay unusable"); MinecraftClient.getInstance().scheduleStop(); });
					});
				}));
			});
		});
	}

	private static void keep() {
		final AtomicReference<File> saved = new AtomicReference<File>();
		final long since = System.currentTimeMillis() - 1000;
		Replays.saveMoment();
		when("kept a replay", () -> {
			File[] files = Replays.folder().listFiles((d, n) -> n.endsWith(".mcpr"));
			if (files != null) {
				for (File f : files) {
					if (f.lastModified() >= since) {
						saved.set(f);
					}
				}
			}
			return saved.get() != null;
		}, () -> {
			log("file " + saved.get().getName() + " (" + saved.get().length() / 1024 + " KB)");
			if (!Replays.recording()) { fail("saving a clip stopped manual recording"); return; }
			long clipSize = saved.get().length();
			after(2, () -> {
				if (!Replays.recorder().stopRecording()) { fail("manual recording already stopped"); return; }
				Replays.liveVideo().stopRecording();
				when("manual recording saved separately", () -> manual.get() != null, () -> {
					if (saved.get().equals(manual.get()) || saved.get().length() != clipSize) { fail("clip was changed by manual recording"); return; }
					com.arcticlauncher.client.ArcticClient.platform().leaveWorld();
					when("left the world", () -> MinecraftClient.getInstance().world == null, () -> after(3, () -> {
						Replays.watch(manual.get());
						when("manual replay opened from mid-world bootstrap", () -> Replays.viewer() != null && Replays.viewer().ready(), () -> {
							if (Replays.viewer().duration() < 12_000) { fail("manual recording was truncated"); return; }
							Replays.stopWatching(); after(2, () -> watch(saved.get()));
						});
					}));
				});
			});
		});
	}

	private static void openFile(File file) {
		Replays.watch(file);
		final long begun = System.currentTimeMillis();
		when("opened", () -> Replays.viewer() != null && (Replays.viewer().ready() || Replays.viewer().status() != null), () -> {
			ReplayViewer v = Replays.viewer();
			log("result ready=" + v.ready() + " status=" + v.status() + " after " + (System.currentTimeMillis() - begun) + " ms"
					+ " screen=" + screenName());
			after(5, () -> {
				ReplayViewer w = Replays.viewer();
				log("5 s later ready=" + (w != null && w.ready()) + " screen=" + screenName() + " time=" + (w == null ? -1 : w.time()));
				if (w == null || !w.ready() || MinecraftClient.getInstance().currentScreen instanceof net.minecraft.client.gui.screen.DownloadingTerrainScreen) {
					fail("the replay never left the loading screen");
					return;
				}
				log("PASSED");
				MinecraftClient.getInstance().scheduleStop();
			});
		});
	}

	// ---- Paused and finished replays keep answering (-Darctic.selftest=replayfreeze) --------------

	private static final double[] FREEZE_JUMPS = {0.3, 0.9, 0.6, 0.5, 0.8};
	/** Chunks with blocks around the camera after the jump to half way while playing (-1: not yet). */
	private static int halfwayChunks = -1;

	private static void freeze(File file) {
		Replays.watch(file);
		when("freeze: watching", () -> Replays.viewer() != null && Replays.viewer().ready() && Replays.viewer().status() == null
				&& MinecraftClient.getInstance().world != null && MinecraftClient.getInstance().currentScreen == null, () -> {
			ReplayViewer v = Replays.viewer();
			log("freeze: duration " + v.duration() + " start " + v.start());
			after(3, () -> {
				chunks("opened");
				freezeJump(v, 0);
			});
		});
	}

	private static void leaveTimed(File file) {
		Replays.watch(file);
		when("exit: watching", () -> Replays.viewer() != null && Replays.viewer().ready() && Replays.viewer().status() == null
				&& MinecraftClient.getInstance().world != null && MinecraftClient.getInstance().currentScreen == null, () -> after(8, () -> {
			final long t0 = System.nanoTime();
			Replays.stopWatching();
			final long t1 = System.nanoTime();
			log("exit: stopWatching returned after " + (t1 - t0) / 1_000_000 + " ms");
			when("exit: title screen", () -> MinecraftClient.getInstance().world == null
					&& MinecraftClient.getInstance().currentScreen instanceof net.minecraft.client.gui.screen.TitleScreen, () -> {
				log("exit: title screen " + (System.nanoTime() - t0) / 1_000_000 + " ms after the click");
				log("exit: PASSED");
				after(2, () -> MinecraftClient.getInstance().scheduleStop());
			});
		}));
	}

	private static double at(ReplayViewer v, double share) {
		return v.start() + (v.duration() - v.start()) * share;
	}

	private static void freezeJump(final ReplayViewer v, final int i) {
		if (i == FREEZE_JUMPS.length) {
			freezeToEnd(v);
			return;
		}
		v.seek(at(v, FREEZE_JUMPS[i]));
		when("freeze: jumped to " + FREEZE_JUMPS[i], () -> v.status() == null && Math.abs(v.time() - at(v, FREEZE_JUMPS[i])) < 2000
				&& MinecraftClient.getInstance().world != null, () -> after(3, () -> {
			int loaded = chunks("after jump " + i + " to " + FREEZE_JUMPS[i]);
			if (FREEZE_JUMPS[i] == 0.5) halfwayChunks = loaded;
			LegacyWorldTest.shot("freeze jump " + i);
			freezeJump(v, i + 1);
		}));
	}

	private static void freezeToEnd(final ReplayViewer v) {
		v.seek(v.duration() - 3000);
		if (v.paused()) v.togglePause();
		when("freeze: reached the end, paused", () -> v.status() == null && v.paused() && v.time() >= v.duration(), () -> after(3, () -> {
			chunks("at the end");
			LegacyWorldTest.shot("freeze at end");
			// The keys below need game ticks; those ticks must not move the replay's world.
			final String atEnd = stillState("at the end");
			key("ESCAPE", "Esc opens the replay menu at the end", () -> MinecraftClient.getInstance().currentScreen instanceof LegacyPageScreen, () ->
			key("ESCAPE", "Esc closes the replay menu", () -> MinecraftClient.getInstance().currentScreen == null, () ->
			key("T", "T opens chat while paused", () -> MinecraftClient.getInstance().currentScreen instanceof net.minecraft.client.gui.screen.ChatScreen, () ->
			key("ESCAPE", "Esc closes chat", () -> MinecraftClient.getInstance().currentScreen == null, () -> {
				if (!stillHeld("at the end, over 4 key presses", atEnd)) return;
				// A jump while paused at the end: the world around the camera must come back.
				v.seek(at(v, 0.5));
				when("freeze: jumped back while paused", () -> v.status() == null && v.paused() && Math.abs(v.time() - at(v, 0.5)) < 2000
						&& MinecraftClient.getInstance().world != null && MinecraftClient.getInstance().currentScreen == null, () -> after(3, () -> {
					int loaded = chunks("paused jump back");
					LegacyWorldTest.shot("freeze paused jump");
					if (loaded == 0 || loaded < halfwayChunks) {
						fail("freeze: " + loaded + " chunks around the camera after a paused jump, " + halfwayChunks + " after the same jump while playing");
						return;
					}
					// Paused in the middle (players and items around): 3 s of real-time ticks move nothing.
					final String paused = stillState("paused jump back");
					if (paused.startsWith("0 entities")) {
						fail("freeze: no entities around after the paused jump; the still check would prove nothing");
						return;
					}
					after(3, () -> {
						if (!stillHeld("paused in the middle, 3 s", paused)) return;
						final double before = v.time();
						key("P", "P resumes playback", () -> !v.paused() && v.time() > before + 500, () -> {
							log("freeze: PASSED");
							MinecraftClient.getInstance().scheduleStop();
						});
					});
				}));
			}))));
		}));
	}

	/**
	 * What a frozen replay must leave exactly as it is: every entity's position (this tick's and
	 * the last one's) and age in ticks (any entity tick adds one, even when nothing moves) except
	 * the camera's, the world's time, the replay's time, and the packets handed to the game.
	 * Starts with the entity count.
	 */
	private static String stillState(String when) {
		MinecraftClient mc = MinecraftClient.getInstance();
		if (mc.world == null) return "0 entities, no world";
		java.util.List<net.minecraft.entity.Entity> all = new java.util.ArrayList<net.minecraft.entity.Entity>(mc.world.loadedEntities);
		all.remove(mc.player);
		java.util.Collections.sort(all, (a, b) -> Integer.compare(a.getEntityId(), b.getEntityId()));
		StringBuilder out = new StringBuilder();
		out.append(all.size()).append(" entities; worldTime=").append(mc.world.getTimeOfDay())
				.append(" replayTime=").append(Replays.viewer() == null ? -1 : Replays.viewer().time())
				.append(" packets=").append(com.arcticlauncher.legacy.replay.LegacyReplayPlayback.INSTANCE.fed());
		for (net.minecraft.entity.Entity e : all) {
			out.append("; ").append(e.getEntityId()).append('@').append(e.x).append(',').append(e.y).append(',').append(e.z)
					.append(" last ").append(e.prevTickX).append(',').append(e.prevTickY).append(',').append(e.prevTickZ)
					.append(" age ").append(e.ticksAlive);
		}
		String state = out.toString();
		log("freeze: still " + when + ": " + (state.length() > 400 ? state.substring(0, 400) + "..." : state));
		return state;
	}

	/** Fails the test (and returns false) when anything in {@link #stillState} changed. */
	private static boolean stillHeld(String when, String before) {
		String now = stillState(when);
		if (now.equals(before)) {
			log("freeze: nothing moved " + when + " (" + before.substring(0, before.indexOf(';')) + ")");
			return true;
		}
		String[] a = before.split("; ");
		String[] b = now.split("; ");
		StringBuilder diff = new StringBuilder();
		for (int i = 0; i < Math.max(a.length, b.length) && diff.length() < 600; i++) {
			String x = i < a.length ? a[i] : "-";
			String y = i < b.length ? b[i] : "-";
			if (!x.equals(y)) diff.append(" [").append(x).append(" -> ").append(y).append(']');
		}
		fail("freeze: the world moved while paused (" + when + "):" + diff);
		return false;
	}

	/** Ask the harness to press {@code name} for real (through X), then wait until {@code done}. */
	private static void key(String name, String what, Check done, Runnable then) {
		File dir = new File(System.getProperty("arctic.freeze.keys", "."));
		try {
			java.nio.file.Files.write(new File(dir, "key").toPath(), name.getBytes(java.nio.charset.StandardCharsets.UTF_8));
		} catch (java.io.IOException e) {
			fail("freeze: can't ask for a key: " + e);
			return;
		}
		log("freeze: pressing " + name + " (" + what + ")");
		long deadline = System.currentTimeMillis() + 15_000;
		boolean[] failed = {false};
		when("freeze: " + what, () -> {
			if (done.ok()) return true;
			if (!failed[0] && System.currentTimeMillis() > deadline) {
				failed[0] = true;
				fail("freeze: " + what + " did not happen; screen=" + screenName() + " paused=" + (Replays.viewer() != null && Replays.viewer().paused()));
			}
			return false;
		}, then);
	}

	/** Chunks with blocks within view distance of the camera, and what the renderer reports; returns the first. */
	private static int chunks(String when) {
		MinecraftClient mc = MinecraftClient.getInstance();
		if (mc.world == null || mc.player == null) {
			log("freeze: chunks " + when + ": no world");
			return 0;
		}
		int cx = net.minecraft.util.math.MathHelper.floor(mc.player.x) >> 4;
		int cz = net.minecraft.util.math.MathHelper.floor(mc.player.z) >> 4;
		int range = mc.options.viewDistance;
		int loaded = 0;
		for (int x = cx - range; x <= cx + range; x++) {
			for (int z = cz - range; z <= cz + range; z++) {
				if (!mc.world.getChunk(x, z).isEmpty()) loaded++;
			}
		}
		log("freeze: chunks " + when + ": " + loaded + " with blocks around " + cx + "," + cz + "; " + mc.world.getDebugString()
				+ "; " + mc.worldRenderer.getChunksDebugString() + "; time=" + (Replays.viewer() == null ? -1 : Replays.viewer().time()));
		return loaded;
	}

	private static String screenName() {
		net.minecraft.client.gui.screen.Screen s = MinecraftClient.getInstance().currentScreen;
		return s == null ? "none" : s.getClass().getSimpleName();
	}

	private static void watch(File file) {
		Replays.watch(file);
		when("watching", () -> Replays.viewer() != null && Replays.viewer().status() == null
				&& MinecraftClient.getInstance().world != null && MinecraftClient.getInstance().currentScreen == null, LegacyReplayTest::tour);
	}

	private static void tour() {
		final ReplayViewer v = Replays.viewer();
		log("duration " + v.duration() + " ms, fast jumps " + v.fastJumps());
		after(3, () -> {
			LegacyWorldTest.shot("replay start");
			v.seek(v.duration() * 0.8);
			when("jumped forward", () -> v.status() == null && v.time() >= v.duration() * 0.79, () -> after(2, () -> {
				LegacyWorldTest.shot("replay jumped forward");
				log("followable " + v.followable().size());
				v.seek(0);
				when("jumped back", () -> v.status() == null && v.time() < v.start() + 2500
						&& MinecraftClient.getInstance().world != null, () -> after(3, () -> {
					LegacyWorldTest.shot("replay jumped back");
					if (!testSeekView()) return;
					v.setMode(ReplayViewer.Mode.FIRST_PERSON);
					after(2, () -> {
						LegacyWorldTest.shot("replay first person");
						v.setMode(ReplayViewer.Mode.FREE);
						v.addKeyframe();
						v.jump(2000);
						after(2, () -> {
							v.addKeyframe();
							v.playPath();
							after(2, () -> {
								LegacyWorldTest.shot("replay path");
								com.arcticlauncher.client.ArcticClient.platform().openPage(new ReplayMenu());
								after(2, () -> {
									LegacyWorldTest.shot("replay menu");
									grabFrame();
								});
							});
						});
					});
				}));
			}));
		});
	}

	private static boolean testSeekView() {
		ReplayViewer v = Replays.viewer();
		v.setMode(ReplayViewer.Mode.FREE);
		if (!v.paused()) v.togglePause();
		double[] camera = com.arcticlauncher.client.ArcticClient.platform().camera();
		LegacyReplayPlayback.INSTANCE.camera(camera[0], camera[1], camera[2], 37, -12, 0, false);
		com.arcticlauncher.client.ArcticClient.platform().openPage(new ReplayMenu());
		net.minecraft.client.gui.screen.Screen editor = MinecraftClient.getInstance().currentScreen;
		for (int i = 0; i < 3; i++) {
			v.seek(v.duration() * 0.8); Replays.frame(true);
			net.minecraft.client.world.ClientWorld old = MinecraftClient.getInstance().world;
			v.seek(v.start() + 250); Replays.frame(true);
			float[] look = LegacyReplayPlayback.INSTANCE.look();
			if (!v.ready() || v.status() != null || !v.paused() || MinecraftClient.getInstance().currentScreen != editor
					|| MinecraftClient.getInstance().world == old || Math.abs(v.time() - v.start() - 250) > 1
					|| Math.abs(look[0] - 37) > 0.1 || Math.abs(look[1] + 12) > 0.1) {
				fail("rewind lost its editor, camera, clock or rebuilt world"); return false;
			}
		}
		MinecraftClient.getInstance().setScreen(null);
		v.togglePause();
		log("repeated paused rewinds kept editor and camera without a loading screen");
		return true;
	}

	private static void grabFrame() {
		final AtomicReference<String> got = new AtomicReference<String>();
		LegacyReplayPlayback.INSTANCE.capture(new ReplayBackend.FrameSink() {
			@Override
			public void frame(int width, int height, ByteBuffer rgba, boolean bottomUp) {
				got.set(width + "x" + height + " " + rgba.remaining() + " bytes");
			}
		});
		when("grabbed a frame", () -> got.get() != null, () -> {
			log("frame " + got.get());
			MinecraftClient.getInstance().setScreen(null);
			when("found FFmpeg", () -> Replays.ffmpeg().get() != null, LegacyReplayTest::export);
		});
	}

	private static void export() {
		final ReplayViewer v = Replays.viewer();
		final File out = new File(Replays.videoFolder(), "replaytest.mp4");
		out.delete();
		int end = (int) Math.min(v.duration(), v.start() + 6000);
		final VideoExport job = new VideoExport(Replays.ffmpeg().get(), out, end - 3000, end, 30, null);
		final long started = System.nanoTime();
		v.export(job, ReplayViewer.Mode.FIRST_PERSON);
		when("exported", job::done, () -> {
			log("export took " + (System.nanoTime() - started) / 1_000_000 + " ms, error " + job.error()
					+ ", file " + out.length() / 1024 + " KB");
			if (job.error() != null || out.length() == 0) {
				fail("export " + job.error());
				return;
			}
			Replays.stopWatching();
			when("back at the title", () -> MinecraftClient.getInstance().world == null && Replays.viewer() == null, () -> {
				com.arcticlauncher.client.ArcticClient.config().replayAutoExport = true;

				when("live MP4 finalized without opening a replay", () -> Replays.queuedVideos() == 0 && Replays.viewer() == null, () -> {
					if (!liveVideosSaved()) { fail("live capture did not save both MP4s" + Replays.liveVideo().status()); return; }
					log("PASSED"); after(2, () -> MinecraftClient.getInstance().scheduleStop());
				});
			});
		});
	}
	private static boolean liveVideosSaved() {
		File[] files = Replays.videoFolder().listFiles((d, name) -> name.endsWith(".mp4") && (name.startsWith("Clip ") || name.startsWith("Recording ")));
		int found = 0;
		if (files != null) for (File file : files) if (file.lastModified() >= videoSince && file.length() > 512) found++;
		return found >= 2;
	}

	// ---- Load-time check (-Darctic.selftest=replayperf / replayperfopen) ------------------------------

	/** Longest gap between two game-thread frames while measuring (ms): how long the game froze. */
	private static volatile long stallMs;
	private static volatile long lastBeat;
	private static volatile boolean beating;

	private static void beat() {
		long now = System.nanoTime();
		if (lastBeat != 0) stallMs = Math.max(stallMs, (now - lastBeat) / 1_000_000);
		lastBeat = now;
		if (beating) TIMER.schedule(() -> LegacyHooks.onNextFrame(LegacyReplayTest::beat), 1, TimeUnit.MILLISECONDS);
	}

	private static void startStallWatch() {
		stallMs = 0;
		lastBeat = 0;
		if (!beating) {
			beating = true;
			beat();
		}
	}

	/** A long play session: teleport between two far areas so the server streams chunks over and over. */
	private static void perfSession() {
		final int rounds = Integer.getInteger("arctic.perfrounds", 40);
		com.arcticlauncher.client.ArcticClient.config().clipSeconds = 10;
		com.arcticlauncher.client.ArcticClient.config().replayAutoExport = false;
		MinecraftClient.getInstance().options.viewDistance = 8;
		log("perf: session of " + rounds + " teleports");
		LegacyWorldTest.command("gamerule doDaylightCycle false");
		LegacyWorldTest.command("summon Villager ~2 ~ ~2");
		for (int i = 0; i < rounds; i++) {
			final int round = i;
			after(2 + i * 3, () -> LegacyWorldTest.command("tp @p " + (round % 2 == 0 ? 3000 : 0) + " 120 " + (round % 4 < 2 ? 0 : 3000)));
		}
		after(2 + rounds * 3 + 5, () -> {
			final long since = System.currentTimeMillis() - 1000;
			final AtomicReference<File> saved = new AtomicReference<File>();
			Replays.saveMoment();
			when("perf: clip kept", () -> {
				File[] files = Replays.folder().listFiles((d, n) -> n.endsWith(".mcpr"));
				if (files != null) for (File f : files) if (f.lastModified() >= since) saved.set(f);
				return saved.get() != null && Replays.pendingSaves() == 0;
			}, () -> {
				log("perf: clip " + saved.get().getAbsolutePath() + " " + saved.get().length() / 1024 + " KB");
				com.arcticlauncher.client.ArcticClient.platform().leaveWorld();
				when("left the world", () -> MinecraftClient.getInstance().world == null, () -> after(3, () -> perfOpen(saved.get())));
			});
		});
	}

	private static void perfOpen(final File file) {
		log("perf: opening " + file.getName() + " (" + file.length() / 1024 + " KB)");
		startStallWatch();
		final long begun = System.currentTimeMillis();
		Replays.watch(file);
		when("perf: world showing", () -> Replays.viewer() != null && Replays.viewer().ready() && Replays.viewer().status() == null
				&& MinecraftClient.getInstance().world != null && !(MinecraftClient.getInstance().currentScreen instanceof net.minecraft.client.gui.screen.DownloadingTerrainScreen), () -> {
			final long openMs = System.currentTimeMillis() - begun;
			final long openStall = stallMs;
			after(3, () -> {
				LegacyWorldTest.shot("perf replay open");
				final ReplayViewer v = Replays.viewer();
				log("perf: RESULT open_ms=" + openMs + " open_max_frame_ms=" + openStall + " duration_ms=" + v.duration()
						+ " fast_jumps=" + v.fastJumps());
				stallMs = 0;
				final long f0 = System.currentTimeMillis();
				v.seek(v.duration() * 0.9);
				when("perf: jumped forward", () -> v.status() == null && v.ready(), () -> {
					final long fwd = System.currentTimeMillis() - f0;
					final long fwdStall = stallMs;
					after(2, () -> {
						stallMs = 0;
						final long b0 = System.currentTimeMillis();
						v.seek(v.start());
						when("perf: jumped back", () -> v.status() == null && v.ready() && MinecraftClient.getInstance().world != null
								&& !(MinecraftClient.getInstance().currentScreen instanceof net.minecraft.client.gui.screen.DownloadingTerrainScreen), () -> {
							log("perf: RESULT seek_forward_ms=" + fwd + " seek_forward_max_frame_ms=" + fwdStall
									+ " seek_back_ms=" + (System.currentTimeMillis() - b0) + " seek_back_max_frame_ms=" + stallMs);
							after(2, () -> {
								LegacyWorldTest.shot("perf replay after seeks");
								beating = false;
								Replays.stopWatching();
								log("PASSED");
								after(2, () -> MinecraftClient.getInstance().scheduleStop());
							});
						});
					});
				});
			});
		});
	}
}
