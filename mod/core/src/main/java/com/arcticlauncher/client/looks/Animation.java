package com.arcticlauncher.client.looks;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * An emote or a cosmetic's idle motion, from a Blockbench "Bedrock
 * animation" file: per bone, rotation and position keyframes. Segments are
 * blended linearly unless a keyframe says {@code "lerp_mode": "catmullrom"}
 * (a smooth curve through the keyframes) or {@code "step"} (hold, then jump).
 * Keyframes with both {@code "pre"} and {@code "post"} keep sharp impacts.
 * Expressions (Molang) aren't supported and count as 0.
 *
 * <p>Supports single clips (one-shot or looping), single clips with
 * {@code loop_start}/{@code loop_end} phase bounds, and multi-clip sequences
 * with {@code intro}, {@code loop}, and {@code outro} animations.
 */
public final class Animation {
	private static final int MAX_BONES = 64;
	private static final int MAX_KEYFRAMES = 256;
	private static final float MAX_SECONDS = 60f;
	private static final float MAX_ANGLE = 3600f;
	private static final float MAX_OFFSET = 256f;

	/** One channel's keyframes, sorted by time. */
	static final class Track {
		static final int LINEAR = 0;
		static final int SMOOTH = 1;
		static final int STEP = 2;

		final float[] times;
		final float[][] pre;
		final float[][] post;
		/** How the segment ending at each keyframe is blended (LINEAR, SMOOTH or STEP). */
		final int[] modes;

		Track(float[] times, float[][] pre, float[][] post, int[] modes) {
			this.times = times;
			this.pre = pre;
			this.post = post;
			this.modes = modes;
		}

		/** The value at {@code t} seconds (held before the first and after the last). */
		float[] at(float t) {
			int n = times.length;
			if (n == 1) {
				return post[0];
			}
			if (t < times[0]) {
				return pre[0];
			}
			if (t == times[0]) {
				return post[0];
			}
			if (t >= times[n - 1]) {
				return post[n - 1];
			}
			int i = 1;
			while (times[i] <= t) {
				i++;
			}
			float span = times[i] - times[i - 1];
			float k = span <= 0 ? 1f : (t - times[i - 1]) / span;
			float[] a = post[i - 1];
			float[] b = pre[i];
			// A segment is smooth when either end asks for it, like Blockbench.
			int mode = modes[i] == STEP || modes[i - 1] == STEP ? STEP : modes[i] == SMOOTH || modes[i - 1] == SMOOTH ? SMOOTH : LINEAR;
			if (mode == STEP) {
				return a;
			}
			if (mode == LINEAR) {
				return new float[] {a[0] + (b[0] - a[0]) * k, a[1] + (b[1] - a[1]) * k, a[2] + (b[2] - a[2]) * k};
			}
			float[] before = post[Math.max(i - 2, 0)];
			float[] after = pre[Math.min(i + 1, n - 1)];
			return new float[] {spline(before[0], a[0], b[0], after[0], k), spline(before[1], a[1], b[1], after[1], k),
					spline(before[2], a[2], b[2], after[2], k)};
		}

		/** Catmull-Rom through p1 → p2 (k in 0..1), with p0 and p3 as the neighbors. */
		private static float spline(float p0, float p1, float p2, float p3, float k) {
			float k2 = k * k;
			float k3 = k2 * k;
			return 0.5f * (2 * p1 + (p2 - p0) * k + (2 * p0 - 5 * p1 + 4 * p2 - p3) * k2 + (3 * p1 - p0 - 3 * p2 + p3) * k3);
		}
	}

	/** One phase's tracks and time window. */
	private static final class Clip {
		final float offset;
		final float length;
		final Map<String, Track> rotations;
		final Map<String, Track> positions;

		Clip(float offset, float length, Map<String, Track> rotations, Map<String, Track> positions) {
			this.offset = offset;
			this.length = length;
			this.rotations = rotations;
			this.positions = positions;
		}

		float[] rotation(String bone, float localT) {
			Track track = rotations.get(bone);
			return track == null ? null : track.at(offset + clamp(localT));
		}

		float[] position(String bone, float localT) {
			Track track = positions.get(bone);
			return track == null ? null : track.at(offset + clamp(localT));
		}

		boolean hasBone(String bone) {
			return rotations.containsKey(bone) || positions.containsKey(bone);
		}

		Clip only(String... bones) {
			Map<String, Track> r = new HashMap<String, Track>();
			Map<String, Track> p = new HashMap<String, Track>();
			for (String bone : bones) {
				if (rotations.containsKey(bone)) {
					r.put(bone, rotations.get(bone));
				}
				if (positions.containsKey(bone)) {
					p.put(bone, positions.get(bone));
				}
			}
			return new Clip(offset, length, Collections.unmodifiableMap(r), Collections.unmodifiableMap(p));
		}

		private float clamp(float localT) {
			if (localT <= 0f) {
				return 0f;
			}
			return Math.min(localT, length);
		}
	}

	public final float length;
	public final boolean looping;
	private final Clip intro;
	private final Clip main;
	private final Clip outro;
	private final Animation onceView;
	private final Animation outroView;

	private Animation(Clip intro, Clip main, Clip outro, boolean looping, boolean derived) {
		this.intro = intro;
		this.main = main;
		this.outro = outro;
		this.looping = looping;
		float total = (intro != null ? intro.length : 0f) + main.length + (!looping && outro != null ? outro.length : 0f);
		this.length = total;
		this.onceView = !derived && looping ? new Animation(intro, main, outro, false, true) : this;
		this.outroView = !derived && outro != null ? new Animation(null, outro, null, false, true) : null;
	}

	/** Parse an animation file (single clip, phase-bounded clip, or intro/loop/outro sequence). */
	public static Animation parse(JsonElement json) {
		JsonObject animations = Geometry.object(Geometry.object(json).get("animations"));
		if (animations.entrySet().isEmpty()) {
			throw new IllegalArgumentException("no animations");
		}
		JsonObject introObj = null;
		JsonObject loopObj = null;
		JsonObject outroObj = null;
		boolean hasPhases = false;
		for (Map.Entry<String, JsonElement> entry : animations.entrySet()) {
			String phase = phaseOf(entry.getKey());
			if (phase == null) {
				continue;
			}
			hasPhases = true;
			JsonObject obj = Geometry.object(entry.getValue());
			if ("intro".equals(phase)) {
				if (introObj != null) {
					throw new IllegalArgumentException("duplicate intro clip");
				}
				introObj = obj;
			} else if ("loop".equals(phase)) {
				if (loopObj != null) {
					throw new IllegalArgumentException("duplicate loop clip");
				}
				loopObj = obj;
			} else if ("outro".equals(phase)) {
				if (outroObj != null) {
					throw new IllegalArgumentException("duplicate outro clip");
				}
				outroObj = obj;
			}
		}
		if (hasPhases) {
			Clip intro = introObj != null ? parseClip(introObj) : null;
			Clip loop = loopObj != null ? parseClip(loopObj) : null;
			Clip outro = outroObj != null ? parseClip(outroObj) : null;
			if (loop != null) {
				boolean looping = loopObj.has("loop") ? parseLoop(loopObj.get("loop")) : true;
				return new Animation(intro, loop, outro, looping, false);
			}
			if (intro != null) {
				boolean looping = outro == null && introObj.has("loop") && parseLoop(introObj.get("loop"));
				return new Animation(null, intro, outro, looping, false);
			}
			return new Animation(null, outro, null, false, false);
		}
		JsonObject a = Geometry.object(animations.entrySet().iterator().next().getValue());
		Clip full = parseClip(a);
		if (a.has("loop_start") || a.has("loop_end")) {
			float loopStart = a.has("loop_start") ? Geometry.number(a.get("loop_start"), full.length) : 0f;
			float loopEnd = a.has("loop_end") ? Geometry.number(a.get("loop_end"), full.length) : full.length;
			if (loopStart < 0f || loopStart >= loopEnd || loopEnd > full.length) {
				throw new IllegalArgumentException("invalid loop_start/loop_end");
			}
			boolean looping = a.has("loop") ? parseLoop(a.get("loop")) : true;
			Clip intro = loopStart > 0f ? new Clip(0f, loopStart, full.rotations, full.positions) : null;
			Clip main = new Clip(loopStart, loopEnd - loopStart, full.rotations, full.positions);
			Clip outro = loopEnd < full.length ? new Clip(loopEnd, full.length - loopEnd, full.rotations, full.positions) : null;
			return new Animation(intro, main, outro, looping, false);
		}
		boolean looping = a.has("loop") && parseLoop(a.get("loop"));
		return new Animation(null, full, null, looping, false);
	}

	private static String phaseOf(String name) {
		String lower = name.toLowerCase(Locale.ROOT);
		if ("intro".equals(lower) || lower.endsWith(".intro") || lower.endsWith("_intro")) {
			return "intro";
		}
		if ("loop".equals(lower) || lower.endsWith(".loop") || lower.endsWith("_loop")) {
			return "loop";
		}
		if ("outro".equals(lower) || lower.endsWith(".outro") || lower.endsWith("_outro")) {
			return "outro";
		}
		return null;
	}

	private static boolean parseLoop(JsonElement loop) {
		if (loop == null || !loop.isJsonPrimitive()) {
			return false;
		}
		if (loop.getAsJsonPrimitive().isBoolean()) {
			return loop.getAsBoolean();
		}
		if (loop.getAsJsonPrimitive().isString()) {
			String s = loop.getAsString().trim().toLowerCase(Locale.ROOT);
			return "true".equals(s) || "loop".equals(s);
		}
		return false;
	}

	private static Clip parseClip(JsonObject a) {
		float length = Geometry.number(a.get("animation_length"), MAX_SECONDS);
		if (length <= 0) {
			throw new IllegalArgumentException("animation_length must be above 0");
		}
		Map<String, Track> rotations = new HashMap<String, Track>();
		Map<String, Track> positions = new HashMap<String, Track>();
		if (a.has("bones")) {
			JsonObject bones = Geometry.object(a.get("bones"));
			if (bones.entrySet().size() > MAX_BONES) {
				throw new IllegalArgumentException("too many bones");
			}
			for (Map.Entry<String, JsonElement> bone : bones.entrySet()) {
				JsonObject channels = Geometry.object(bone.getValue());
				if (channels.has("rotation")) {
					rotations.put(bone.getKey(), track(channels.get("rotation"), MAX_ANGLE));
				}
				if (channels.has("position")) {
					positions.put(bone.getKey(), track(channels.get("position"), MAX_OFFSET));
				}
			}
		}
		return new Clip(0f, length, Collections.unmodifiableMap(rotations), Collections.unmodifiableMap(positions));
	}

	/** Rotation of {@code bone} in degrees at {@code t} seconds, or null if it isn't animated. */
	public float[] rotation(String bone, float t) {
		return sample(bone, t, true);
	}

	/** Position offset of {@code bone} in pixels at {@code t} seconds, or null. */
	public float[] position(String bone, float t) {
		return sample(bone, t, false);
	}

	private float[] sample(String bone, float t, boolean isRotation) {
		float elapsed = Math.max(0f, t);
		if (intro != null) {
			if (elapsed < intro.length) {
				return isRotation ? intro.rotation(bone, elapsed) : intro.position(bone, elapsed);
			}
			elapsed -= intro.length;
		}
		if (looping) {
			float lt = main.length <= 0f ? 0f : elapsed % main.length;
			return isRotation ? main.rotation(bone, lt) : main.position(bone, lt);
		}
		if (elapsed < main.length || outro == null) {
			float mt = Math.min(elapsed, main.length);
			return isRotation ? main.rotation(bone, mt) : main.position(bone, mt);
		}
		float ot = Math.min(elapsed - main.length, outro.length);
		return isRotation ? outro.rotation(bone, ot) : outro.position(bone, ot);
	}

	/** The same animation with only these bones' tracks (the rest of the player is posed elsewhere). */
	public Animation only(String... bones) {
		return new Animation(intro != null ? intro.only(bones) : null, main.only(bones), outro != null ? outro.only(bones) : null, looping, false);
	}

	/** Non-looping view of this animation (plays intro, one loop beat, and outro if present). */
	public Animation once() {
		return onceView;
	}

	/** Whether this animation defines an outro clip. */
	public boolean hasOutro() {
		return outro != null;
	}

	/** One-shot animation for the outro phase alone, or null if none is authored. */
	public Animation outroAnimation() {
		return outroView;
	}

	/** Duration of one complete pass (intro + main/loop + outro). */
	public float singlePassLength() {
		return (intro != null ? intro.length : 0f) + main.length + (outro != null ? outro.length : 0f);
	}

	/** Whether {@code bone} has a rotation or position track in any phase. */
	public boolean hasBone(String bone) {
		return (intro != null && intro.hasBone(bone)) || main.hasBone(bone) || (outro != null && outro.hasBone(bone));
	}

	/** Whether a one-shot animation is over at {@code t}. */
	public boolean finished(float t) {
		return !looping && t >= singlePassLength();
	}

	/** A channel: a constant [x, y, z], or keyframes {"0.5": [x, y, z], ...}. */
	private static Track track(JsonElement e, float limit) {
		if (e.isJsonArray()) {
			float[] v = vec(e, limit);
			return new Track(new float[] {0f}, new float[][] {v}, new float[][] {v}, new int[] {Track.LINEAR});
		}
		JsonObject frames = Geometry.object(e);
		if (frames.entrySet().isEmpty() || frames.entrySet().size() > MAX_KEYFRAMES) {
			throw new IllegalArgumentException("a channel needs 1 to " + MAX_KEYFRAMES + " keyframes");
		}
		List<Object[]> rows = new ArrayList<Object[]>();
		for (Map.Entry<String, JsonElement> f : frames.entrySet()) {
			float time;
			try {
				time = Float.parseFloat(f.getKey());
			} catch (NumberFormatException ex) {
				throw new IllegalArgumentException("keyframe time " + f.getKey());
			}
			if (!(time >= 0 && time <= MAX_SECONDS)) {
				throw new IllegalArgumentException("keyframe time out of range");
			}
			float[][] pair = keyframePair(f.getValue(), limit);
			rows.add(new Object[] {time, pair[0], pair[1], mode(f.getValue())});
		}
		Collections.sort(rows, (x, y) -> Float.compare((Float) x[0], (Float) y[0]));
		float[] times = new float[rows.size()];
		float[][] pre = new float[rows.size()][];
		float[][] post = new float[rows.size()][];
		int[] modes = new int[rows.size()];
		for (int i = 0; i < rows.size(); i++) {
			times[i] = (Float) rows.get(i)[0];
			pre[i] = (float[]) rows.get(i)[1];
			post[i] = (float[]) rows.get(i)[2];
			modes[i] = (Integer) rows.get(i)[3];
		}
		return new Track(times, pre, post, modes);
	}

	/** A keyframe's blend: {"lerp_mode": "catmullrom"} is smooth, "step" holds; anything else is linear. */
	private static int mode(JsonElement e) {
		if (e.isJsonObject() && e.getAsJsonObject().has("lerp_mode")) {
			JsonElement m = e.getAsJsonObject().get("lerp_mode");
			String name = m.isJsonPrimitive() ? m.getAsString() : "";
			if (name.equals("catmullrom")) {
				return Track.SMOOTH;
			}
			if (name.equals("step")) {
				return Track.STEP;
			}
		}
		return Track.LINEAR;
	}

	/** {pre, post} vectors for a keyframe (identical unless separate pre/post are authored). */
	private static float[][] keyframePair(JsonElement e, float limit) {
		if (e.isJsonObject()) {
			JsonObject o = e.getAsJsonObject();
			float[] pre = o.has("pre") ? vec(o.get("pre"), limit) : null;
			float[] post = o.has("post") ? vec(o.get("post"), limit) : null;
			if (pre == null && post == null && o.has("vector")) {
				pre = vec(o.get("vector"), limit);
				post = pre;
			}
			if (pre == null) {
				pre = post;
			}
			if (post == null) {
				post = pre;
			}
			if (pre == null) {
				throw new IllegalArgumentException("expected [x, y, z]");
			}
			return new float[][] {pre, post};
		}
		float[] v = vec(e, limit);
		return new float[][] {v, v};
	}

	/** A number written as text ("15"); anything else (Molang) is 0. */
	private static float plainNumber(String s, float limit) {
		try {
			float f = Float.parseFloat(s.trim());
			return Float.isNaN(f) || Math.abs(f) > limit ? 0f : f;
		} catch (NumberFormatException e) {
			return 0f;
		}
	}

	/** [x, y, z] where Molang expressions count as 0. */
	private static float[] vec(JsonElement e, float limit) {
		if (e == null || !e.isJsonArray() || e.getAsJsonArray().size() != 3) {
			throw new IllegalArgumentException("expected [x, y, z]");
		}
		float[] out = new float[3];
		for (int i = 0; i < 3; i++) {
			JsonElement c = e.getAsJsonArray().get(i);
			boolean text = c.isJsonPrimitive() && c.getAsJsonPrimitive().isString();
			out[i] = text ? plainNumber(c.getAsString(), limit) : Geometry.number(c, limit);
		}
		return out;
	}
}
