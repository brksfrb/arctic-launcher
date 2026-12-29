package com.arcticlauncher.client.replay;

import com.arcticlauncher.client.GameKey;
import com.arcticlauncher.client.Platform;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.arcticlauncher.client.Lang;
/**
 * Watching one replay: its clock (pause, speed, jumping), the camera (free,
 * first person as recorded, following a player, or along a path) and video
 * export. The adapter calls {@link #frame} before each frame is drawn and
 * {@link #afterFrame} once it's on screen.
 */
public final class ReplayViewer {
	static final double[] SPEEDS = {0.25, 0.5, 1, 2, 4, 8, 16};
	private static final int NORMAL_SPEED = 2;
	/** Longest real frame time counted (a hitch doesn't skip a chunk of the replay). */
	private static final double MAX_FRAME_MS = 250;
	/** While joining: packets handed over per frame at most. */
	private static final int JOIN_BATCH = 4000;
	/** An export waits this long (real ms) on the terrain screen before recorded packets are let through. */
	private static final double LOADING_GRACE_MS = 1000;
	static final int MAX_PACKET_FAILURES = 16;
	/** Arrow keys jump this far (ms); with Ctrl, further. */
	static final int SHORT_JUMP = 5_000;
	static final int LONG_JUMP = 30_000;
	private static final double STANDING_EYES = 1.62;
	private static final double SNEAKING_EYES = 1.27;
	private static final double LOW_EYES = 0.4;

	public enum Mode {
		FREE("replay.free_camera_2"),
		FIXED("replay.fixed_camera"),
		FIRST_PERSON("replay.first_person"),
		FOLLOW("replay.following_2"),
		PATH("replay.camera_path");

		/** The camera's text key. */
		private final String key;

		Mode(String key) {
			this.key = key;
		}

		public String label() {
			return Lang.t(key);
		}
	}

	final ReplayData data;
	private final ReplayBackend backend;
	private final Platform platform;
	private final UUID selfUuid;
	private final List<Keyframe> keyframes;
	private final Runnable onKeyframesChanged;
	private final FreeCamera free = new FreeCamera();
	private int consecutivePacketFailures;
	private int loggedFailures;
	private boolean placed;
	private double time;
	private int cursor;
	private boolean paused;
	private int speed = NORMAL_SPEED;
	private Mode mode = Mode.FREE;
	private double fixedX, fixedY, fixedZ;
	private float fixedYaw, fixedPitch, fixedFov;
	private boolean hasFixed;
	private String keyframeInterp = Keyframe.SMOOTH;
	private int followId = -1;
	private String followName;
	private CameraPath path;
	private long lastFrame = -1;
	private int lastSelf = -1;
	/** A jump asked for, done at the start of the next frame (so "Jumping…" shows first). */
	private double pendingSeek = -1;
	/** Replay time packets are fed up to while an export waits for the terrain screen (-1: not waiting). */
	private double loadingClock = -1;
	/** Real time an export has spent behind the terrain screen (ms). */
	private double loadingWait;
	/** Some game versions render recursively from a packet handler. Never advance half a seek. */
	private boolean seeking;
	private String status;
	private boolean joined;
	private boolean screenOpen;
	private VideoExport export;
	private long exportFrameAt;
	private String problem;
	/** Why playback can't continue (set once), or null. */
	private String failure;
	/** When the world first showed (ms): the timeline starts here, not at the login. */
	private int start;
	/** Last time the player touched the controls (nanoTime), for hiding the bar. */
	private long activeAt = System.nanoTime();

	ReplayViewer(ReplayData data, ReplayBackend backend, Platform platform, List<Keyframe> keyframes, Runnable onKeyframesChanged) {
		this.data = data;
		this.backend = backend;
		this.platform = platform;
		this.keyframes = new ArrayList<Keyframe>(keyframes);
		this.onKeyframesChanged = onKeyframesChanged;
		UUID uuid = null;
		try {
			uuid = data.extras.selfUuid == null ? null : UUID.fromString(data.extras.selfUuid);
		} catch (IllegalArgumentException ignored) {
			// Unknown player: the body still shows, with a default skin.
		}
		this.selfUuid = uuid;
	}

	/** Connect and start sorting packets for fast jumps. Returns why it couldn't, or null. */
	String begin() {
		ReplayClock.start();
		String error = backend.start(data);
		if (error != null) {
			ReplayClock.stop();
			return error;
		}
		final ReplayBackend.Classifier classifier = data.classified() ? null : backend.classifier(data);
		if (classifier != null) {
			Thread t = new Thread(() -> {
				long start = System.nanoTime();
				data.classify(classifier);
				platform.log(false, "replay: sorted " + data.count() + " packets in " + (System.nanoTime() - start) / 1_000_000 + " ms");
			}, "arctic-replay-index");
			t.setDaemon(true);
			t.setPriority(Thread.MIN_PRIORITY + 1);
			t.start();
		}
		status = Lang.t("replay.joining");
		return null;
	}

	void end() {
		long t0 = System.nanoTime();
		if (export != null) {
			export.cancel();
			export = null;
		}
		// A path export hides the HUD; leaving mid-export mustn't keep it hidden.
		backend.cleanView(false);
		ReplayClock.stop();
		long t1 = System.nanoTime();
		backend.stop();
		long t2 = System.nanoTime();
		try {
			data.close();
		} catch (java.io.IOException ignored) {
			// The cache file stays; it's reused or cleared next time.
		}
		long t3 = System.nanoTime();
		platform.log(false, "replay: left in " + (t3 - t0) / 1_000_000 + " ms (view " + (t1 - t0) / 1_000_000
				+ ", game " + (t2 - t1) / 1_000_000 + ", file " + (t3 - t2) / 1_000_000 + ")");
	}

	// ---- Each frame ---------------------------------------------------------

	/** Before a frame is drawn (game thread). */
	void frame() {
		if (seeking || failure != null) return;
		if (export != null) {
			// Pace rendering as well as encoding: never spin the GPU at an uncapped frame rate.
			long wait = exportFrameAt + 1_000_000_000L / 30 - System.nanoTime();
			if (wait > 0) java.util.concurrent.locks.LockSupport.parkNanos(wait);
			exportFrameAt = System.nanoTime();
		}
		long now = System.nanoTime();
		double realMs = lastFrame < 0 ? 0 : Math.min(MAX_FRAME_MS, (now - lastFrame) / 1e6);
		lastFrame = now;
		if (!joined) {
			join();
			return;
		}
		if (pendingSeek >= 0) {
			// A jump asked for before the world showed (an export started together with the replay) was
			// clamped to a timeline start nobody knew yet. Before the first packet there is nothing to
			// rebuild the world from: the restart left the login unapplied and the terrain screen up.
			double target = Math.max(start, pendingSeek);
			pendingSeek = -1;
			seekNow(target);
			if (failure != null) return;
			// Rebuilding the world is not elapsed playback or free-camera movement.
			realMs = 0;
			lastFrame = System.nanoTime();
		}
		if (export != null) {
			time = export.frameTime();
		} else if (!paused) {
			time = Math.min(data.duration(), time + realMs * SPEEDS[speed]);
			if (time >= data.duration()) {
				paused = true;
			}
		}
		// Paused stops the ticks, except while the world is still loading
		// (paused at the end, then a jump back: the loading screen would wait forever).
		if (backend.loading()) {
			ReplayClock.scale(1);
		} else {
			ReplayClock.scale(paused && export == null ? 0 : SPEEDS[speed]);
		}
		feed(time, false);
		feedWhileLoading(realMs);
		if (failure != null) return;
		self();
		camera(realMs / 1000.0);
	}

	/**
	 * The terrain screen can depend on recorded packets: the first position after a login or respawn
	 * arrives a moment after it and is what closes the screen. An export holds the clock at its frame
	 * until the world is ready, so it never reached that packet and the screen stayed up forever. Once
	 * the screen has outlasted {@link #LOADING_GRACE_MS} (it normally closes by itself well within that),
	 * packets arrive at their recorded pace until it closes; the export clock catches up with them.
	 */
	private void feedWhileLoading(double realMs) {
		if (export == null || !backend.loading()) {
			loadingWait = 0;
			loadingClock = -1;
			return;
		}
		loadingWait += realMs;
		if (loadingWait < LOADING_GRACE_MS) return;
		if (loadingClock < 0) {
			loadingClock = cursor > 0 ? Math.max(time, data.time(cursor - 1)) : time;
		}
		loadingClock += realMs;
		feed(loadingClock, false);
	}

	/** After the frame is on screen: exporting grabs it. */
	void afterFrame() {
		// Export can start during a game tick, after frame() already ran. Its
		// seek and camera change must be applied before we capture frame zero.
		// Seeking can rebuild the world: don't encode the terrain-loading screen
		// or advance the export timeline while that world is still joining.
		if (export == null || seeking || failure != null || pendingSeek >= 0 || !ready()) {
			return;
		}
		if (export.failed() != null) {
			problem = export.failed();
			stopExport();
			return;
		}
		if (!export.readyForFrame()) return;
		VideoExport job = export;
		backend.capture(job);
		if (!job.advance()) {
			stopExport();
		}
	}

	/** Log in and configure as fast as the game takes it; the clock starts once in the world. */
	private void join() {
		int n = 0;
		while (failure == null && !backend.ready() && cursor < data.count() && n++ < JOIN_BATCH) {
			apply(cursor++, false);
		}
		if (failure != null) return;
		if (backend.ready()) {
			joined = true;
			status = null;
			time = cursor > 0 ? data.time(cursor - 1) : 0;
			start = (int) time;
			skipBootstrap();
		} else if (failure == null && cursor >= data.count()) {
			problem = Lang.t("replay.this_replay_never_reaches_the_world");
			joined = true;
		}
	}

	/**
	 * The world as it was when the recording started arrives all at once (time 0). Older clips
	 * carry far more of it than they need (on 1.8, every chunk the server sent since joining):
	 * apply only what's still there at the start, like a jump.
	 */
	private void skipBootstrap() {
		int to = data.indexAfter(time);
		byte[] cats = data.category;
		if (cats == null || to - cursor < 2) {
			return;
		}
		long began = System.nanoTime();
		// Planned from the very start (an empty world), applying what's left after the login.
		int[] plan = SeekPlan.plan(cats, data.key, 0, to, data.removals, data.bulks);
		int applied = 0;
		for (int i : plan) {
			if (i >= cursor) {
				apply(i, true);
				applied++;
			}
		}
		platform.log(false, "replay: started with " + applied + " of " + (to - cursor) + " opening packets in "
				+ (System.nanoTime() - began) / 1_000_000 + " ms");
		cursor = to;
	}

	private void feed(double until, boolean jumping) {
		while (failure == null && cursor < data.count() && data.time(cursor) <= until) {
			apply(cursor++, jumping);
		}
	}

	private void apply(int i, boolean jumping) {
		if (failure != null) {
			return;
		}
		try {
			backend.apply(data.packet(i), jumping);
		} catch (ReplayBackend.Unusable e) {
			// One line, then stop: the packets after it would all fail the same way.
			failure = e.getMessage();
			platform.log(true, "replay: packet " + i + " left playback unusable, stopping: " + e.getMessage());
		} catch (RuntimeException e) {
			if (++consecutivePacketFailures == 1 && loggedFailures++ < 5) {
				// Where it failed too: a bare NullPointerException says nothing on its own.
				StackTraceElement[] at = e.getStackTrace();
				StringBuilder where = new StringBuilder();
				for (int k = 0; k < Math.min(3, at.length); k++) {
					where.append(" at ").append(at[k]);
				}
				platform.log(true, "replay: packet " + i + " failed: " + e + where + "; cause=" + e.getCause() + "; " + evidence());
			}
			if (e instanceof ReplayBackend.ProtocolFailure || consecutivePacketFailures >= MAX_PACKET_FAILURES) {
				stopPacketFeeding(Lang.t("replay.replay_playback_stopped_because_its_packets_could_not_be_read_try_another_recording"));
			}
			return;
		}
		consecutivePacketFailures = 0;
		if (failure != null) stopPacketFeeding(failure);
	}

	/** What a bug report needs to tell a corrupt recording from a missed phase switch. */
	private String evidence() {
		ReplayMeta m = data.meta;
		return "recording[mc=" + m.mcversion + " protocol=" + m.protocol + " generator=" + m.generator
				+ " format=" + m.fileFormatVersion + " arctic=" + data.extras.version + "] " + backend.diagnostics();
	}

	private void stopPacketFeeding(String message) {
		platform.log(true, "replay: stopped feeding packets at cursor " + cursor + " after " + consecutivePacketFailures
				+ " consecutive failures; " + evidence());
		paused = true;
		status = null;
		problem = failure = message;
		if (export != null) cancelExport();
		ReplayClock.scale(0);
	}

	private void self() {
		int now = data.selfIndexAt(time);
		boolean swing = false;
		for (int i = Math.max(lastSelf + 1, now - 20); i <= now && i >= 0; i++) {
			SelfSample s = data.selfSample(i);
			if (s != null && s.swing != 0) {
				swing = true;
			}
		}
		lastSelf = now;
		SelfSample at = data.selfAt(time);
		backend.showSelf(at, swing, selfUuid, data.extras.selfName, mode == Mode.FIRST_PERSON);
	}

	private void camera(double seconds) {
		if (!placed) {
			SelfSample s = data.selfAt(time);
			if (s != null) {
				placeBehind(s);
			} else {
				double[] c = platform.camera();
				if (c != null) {
					free.placeAt(c[0], c[1], c[2]);
				}
			}
			placed = true;
		}
		switch (mode) {
			case PATH:
				double[] p = path.at(time);
				backend.camera(p[0], p[1], p[2], (float) p[3], (float) p[4], (float) p[5], false);
				if (time >= path.end() && export == null) {
					free.placeAt(p[0], p[1], p[2]);
					mode = Mode.FREE;
				}
				break;
			case FIRST_PERSON:
				SelfSample s = data.selfAt(time);
				if (s != null) {
					backend.camera(s.x, s.y + eyes(s), s.z, s.yaw, s.pitch, s.fov, true);
				}
				break;
			case FIXED:
				if (hasFixed) {
					backend.camera(fixedX, fixedY, fixedZ, fixedYaw, fixedPitch, fixedFov, false);
				}
				break;
			case FOLLOW:
				break;
			default:
				moveFree(seconds);
				backend.camera(free.x, free.y, free.z, Float.NaN, Float.NaN, 0, false);
				break;
		}
	}

	private void moveFree(double seconds) {
		if (screenOpen) {
			free.update(seconds, 0, 0, 0, false, 0, 0);
			return;
		}
		double forward = axis(GameKey.FORWARD, GameKey.BACK);
		double strafe = axis(GameKey.RIGHT, GameKey.LEFT);
		double up = axis(GameKey.JUMP, GameKey.SNEAK);
		float[] look = backend.look();
		free.update(seconds, forward, strafe, up, platform.keyDown(GameKey.SPRINT), look[0], look[1]);
	}

	private double axis(GameKey plus, GameKey minus) {
		return (platform.keyDown(plus) ? 1 : 0) - (platform.keyDown(minus) ? 1 : 0);
	}

	/** Put the free camera a few blocks behind and above the recording player, looking their way. */
	private void placeBehind(SelfSample s) {
		double yaw = Math.toRadians(s.yaw);
		double back = 3.5;
		free.placeAt(s.x + Math.sin(yaw) * back, s.y + eyes(s) + 1, s.z - Math.cos(yaw) * back);
		backend.camera(free.x, free.y, free.z, s.yaw, 15, 0, false);
	}

	private static double eyes(SelfSample s) {
		if (s.has(SelfSample.SWIMMING) || s.has(SelfSample.FLYING_ELYTRA)) {
			return LOW_EYES;
		}
		return s.has(SelfSample.SNEAKING) ? SNEAKING_EYES : STANDING_EYES;
	}

	// ---- Jumping ------------------------------------------------------------------

	/** Jump to {@code ms} (done at the start of the next frame). */
	public void seek(double ms) {
		if (failure != null) return;
		pendingSeek = Math.max(start, Math.min(data.duration(), ms));
		status = Lang.t("replay.jumping");
		touched();
	}

	/** The player used a control (the bar shows for a while). */
	public void touched() {
		activeAt = System.nanoTime();
	}

	/** Seconds since the player last used a control. */
	public double idleSeconds() {
		return (System.nanoTime() - activeAt) / 1e9;
	}

	/** Where the timeline starts (ms): when the world first showed. */
	public int start() {
		return start;
	}

	boolean screenOpen() {
		return screenOpen;
	}

	private void seekNow(double target) {
		seeking = true;
		try {
			backend.beginSeek(export != null);
			seekWorld(target);
		} finally {
			try { backend.endSeek(); }
			finally { seeking = false; }
		}
	}

	private void seekWorld(double target) {
		long start = System.nanoTime();
		int to = data.indexAfter(target);
		byte[] cats = data.category;
		long[] keys = data.key;
		boolean backwards = to < cursor;
		float[] look = backend.look();
		if (backwards) {
			String error = backend.restart(data);
			if (error != null) {
				problem = error;
				status = null;
				return;
			}
			cursor = 0;
			lastSelf = -1;
			// The world is rebuilt from scratch: the login and configuration come first.
			while (failure == null && !backend.ready() && cursor < to) {
				apply(cursor++, true);
			}
		}
		if (cats != null) {
			int[] plan = SeekPlan.plan(cats, keys, cursor, to, data.removals, data.bulks);
			for (int i : plan) {
				if (failure != null) break;
				apply(i, true);
			}
			platform.log(false, "replay: jumped " + (to - cursor) + " packets using " + plan.length + " in "
					+ (System.nanoTime() - start) / 1_000_000 + " ms");
			cursor = to;
		} else {
			feed(target, true);
		}
		if (failure != null) return;
		time = target;
		lastSelf = data.selfIndexAt(target) - 1;
		self();
		if (mode == Mode.FREE && placed) {
			backend.camera(free.x, free.y, free.z, look[0], look[1], 0, false);
		}
		camera(0);
		if (mode == Mode.FOLLOW) backend.follow(followId);
		status = null;
	}

	// ---- Controls ------------------------------------------------------------

	public void togglePause() {
		if (paused && time >= data.duration()) {
			seek(start);
		}
		paused = !paused;
		touched();
	}

	public void faster() {
		speed = Math.min(SPEEDS.length - 1, speed + 1);
		touched();
	}

	public void slower() {
		speed = Math.max(0, speed - 1);
		touched();
	}

	public void jump(int ms) {
		seek(time + ms);
	}

	public void setMode(Mode m) {
		if (m == Mode.PATH) {
			playPath();
			return;
		}
		if (mode == Mode.FOLLOW && m != Mode.FOLLOW) {
			backend.follow(-1);
		}
		if (mode == Mode.FIRST_PERSON) {
			SelfSample s = data.selfAt(time);
			if (s != null) {
				placeBehind(s);
			}
		} else if (mode == Mode.PATH) {
			double[] c = platform.camera();
			if (c != null) {
				free.placeAt(c[0], c[1], c[2]);
			}
		}
		if (m == Mode.FIXED) {
			double[] c = platform.camera();
			if (c != null && c.length >= 5) {
				fixedX = c[0];
				fixedY = c[1];
				fixedZ = c[2];
				fixedYaw = (float) c[3];
				fixedPitch = (float) c[4];
				fixedFov = c.length > 5 ? (float) c[5] : 0f;
				hasFixed = true;
			} else {
				fixedX = free.x;
				fixedY = free.y;
				fixedZ = free.z;
				float[] look = backend.look();
				fixedYaw = look[0];
				fixedPitch = look[1];
				fixedFov = 0f;
				hasFixed = true;
			}
		} else if (mode == Mode.FIXED && m == Mode.FREE && hasFixed) {
			free.placeAt(fixedX, fixedY, fixedZ);
		}
		mode = m;
		if (m != Mode.FOLLOW) {
			followId = -1;
			followName = null;
		}
	}

	/** Watch through a player's eyes. */
	public void follow(int entityId, String name) {
		setMode(Mode.FOLLOW);
		followId = entityId;
		followName = name;
		backend.follow(entityId);
	}

	public void addKeyframe() {
		if (!ready() || pendingSeek >= 0 || export != null) return;
		double[] c = platform.camera();
		if (c == null) {
			return;
		}
		double[] at = {c[0], c[1], c[2], c[3], c[4], c.length > 5 ? c[5] : 70};
		for (int i = keyframes.size() - 1; i >= 0; i--) {
			if (keyframes.get(i).time == (int) time) keyframes.remove(i);
		}
		keyframes.add(new Keyframe((int) time, at, keyframeInterp));
		keyframesChanged();
	}

	/** Remove the keyframe nearest the current time. */
	public void removeKeyframe() {
		Keyframe nearest = null;
		for (Keyframe k : keyframes) {
			if (nearest == null || Math.abs(k.time - time) < Math.abs(nearest.time - time)) {
				nearest = k;
			}
		}
		if (nearest != null) {
			keyframes.remove(nearest);
			keyframesChanged();
		}
	}

	public void clearKeyframes() {
		keyframes.clear();
		keyframesChanged();
	}

	public String keyframeInterp() {
		return keyframeInterp;
	}

	/** Cycle interpolation for new keyframes (Smooth -> Linear -> Hold/Fixed). */
	public void cycleKeyframeInterp() {
		if (Keyframe.SMOOTH.equals(keyframeInterp)) {
			keyframeInterp = Keyframe.LINEAR;
		} else if (Keyframe.LINEAR.equals(keyframeInterp)) {
			keyframeInterp = Keyframe.HOLD;
		} else {
			keyframeInterp = Keyframe.SMOOTH;
		}
		for (Keyframe k : keyframes) {
			if (Math.abs(k.time - time) <= 250) {
				k.interp = keyframeInterp;
				keyframesChanged();
				return;
			}
		}
		touched();
	}

	/** Jump to the previous (dir < 0) or next (dir > 0) keyframe and place the camera there. */
	public void jumpKeyframe(int dir) {
		if (keyframes.isEmpty()) return;
		Keyframe best = null;
		for (Keyframe k : keyframes) {
			if (dir < 0 && k.time < time - 10) {
				if (best == null || k.time > best.time) best = k;
			} else if (dir > 0 && k.time > time + 10) {
				if (best == null || k.time < best.time) best = k;
			}
		}
		if (best == null) return;
		free.placeAt(best.x, best.y, best.z);
		fixedX = best.x;
		fixedY = best.y;
		fixedZ = best.z;
		fixedYaw = best.yaw;
		fixedPitch = best.pitch;
		fixedFov = best.fov;
		hasFixed = true;
		backend.camera(best.x, best.y, best.z, best.yaw, best.pitch, best.fov, false);
		seek(best.time);
	}

	private void keyframesChanged() {
		if (mode == Mode.PATH && export == null) {
			CameraPath updated = new CameraPath(keyframes);
			if (updated.usable()) path = updated;
			else setMode(Mode.FREE);
		}
		touched();
		onKeyframesChanged.run();
	}

	public boolean canPlayPath() { return new CameraPath(keyframes).usable(); }

	/** Fly the path from its first keyframe. */
	public void playPath() {
		CameraPath p = new CameraPath(keyframes);
		if (!p.usable()) {
			problem = Lang.t("replay.add_keyframes_at_two_different_times_first_k");
			return;
		}
		if (mode == Mode.FOLLOW) {
			backend.follow(-1);
		}
		path = p;
		mode = Mode.PATH;
		seek(p.start());
		paused = false;
	}

	public void scroll(double notches) {
		free.scroll(notches);
		touched();
	}

	void screenOpen(boolean open) {
		this.screenOpen = open;
	}

	// ---- Export -------------------------------------------------------------

	/**
	 * Render {@code [from, to]} to a video with this camera ({@code PATH} or
	 * {@code FIRST_PERSON}; anything else films the free camera standing still).
	 */
	public void export(VideoExport job, Mode camera) {
		String blocked = backend.exportBlocked();
		if (blocked != null) {
			problem = blocked;
			return;
		}
		if (camera == Mode.PATH) {
			CameraPath p = new CameraPath(keyframes);
			if (!p.usable()) {
				problem = Lang.t("replay.add_keyframes_at_two_different_times_first_k");
				return;
			}
			path = p;
		}
		if (camera == Mode.FIXED && hasFixed) {
			mode = Mode.FIXED;
		} else {
			setMode(camera == Mode.PATH ? Mode.FREE : camera);
			mode = camera;
		}
		job.audio(data.file, backend);
		export = job;
		backend.cleanView(camera == Mode.PATH || camera == Mode.FIXED);
		paused = false;
		speed = NORMAL_SPEED;
		ReplayClock.step(job.frameMillis());
		seek(job.from());
	}

	public void cancelExport() {
		if (export != null) {
			export.cancel();
			stopExport();
		}
	}

	private void stopExport() {
		VideoExport done = export;
		export = null;
		backend.cleanView(false);
		ReplayClock.step(0);
		paused = true;
		if (mode == Mode.PATH) {
			mode = Mode.FREE;
		}
		if (done != null) {
			done.finish();
		}
	}

	// ---- For the timeline and menus ---------------------------------------------------

	public double time() {
		return time;
	}

	public int duration() {
		return data.duration();
	}

	public boolean paused() {
		return paused;
	}

	public double speed() {
		return SPEEDS[speed];
	}

	public Mode mode() {
		return mode;
	}

	public String followName() {
		return followName;
	}

	public List<Keyframe> keyframes() {
		return new ArrayList<Keyframe>(keyframes);
	}

	public List<Integer> moments() {
		return data.extras.moments;
	}

	public int clipSeconds() {
		return data.extras.clipSeconds;
	}

	public String name() {
		String n = data.file.getName();
		return n.endsWith(".mcpr") ? n.substring(0, n.length() - 5) : n;
	}

	/** What's happening ("Joining…", "Jumping…"), or null. */
	public String status() {
		return status;
	}

	/** Why playback can't go on (the replay should be closed), or null. */
	public String failure() {
		return failure;
	}

	/** Something went wrong the player should know about (then cleared), or null. */
	public String takeProblem() {
		String p = problem;
		problem = null;
		return p;
	}

	public VideoExport exporting() {
		return export;
	}

	public boolean fastJumps() {
		return data.classified();
	}

	public boolean ready() { return joined && backend.ready() && !backend.loading(); }

	public double cameraSpeed() {
		return free.speed();
	}

	public List<Object[]> followable() {
		return backend.followable();
	}
}
