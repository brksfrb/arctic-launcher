package com.arcticlauncher.client.loading;

/**
 * The snow you can play with while the game loads. Moving the mouse leaves a wind wake, holding the button
 * winds the snow into an orbit, letting go bursts it apart, and drifting aurora sparks can be caught.
 * Everything is in flat arrays made once; a step allocates nothing. Units are 1/1080 of the screen height,
 * and seconds.
 */
final class SnowToy {
	static final int FLAKES = 210, TRAIL = 48, BITS = 140, SPARKS = 5;
	static final int DUST = 0, CRYSTAL = 1, STAR = 2, BLUR = 3;

	static final float TRAIL_LIFE = .55f;
	private static final float TRAIL_STEP = 7f;
	private static final float WAKE_RADIUS = 105f, WAKE_LIFE = .42f;
	private static final float MAX_SPEED = 1500f, MAX_STEP = 1 / 45f;
	/** Seconds of holding until the vortex is at full strength. */
	private static final float CHARGE_TIME = 1.3f;
	static final float WAVE_LIFE = .75f;
	private static final float CATCH_RADIUS = 38f, FIRST_SPARK = .9f, SPARK_LIFE = 14f, SPARK_FADE = .8f;
	private static final float MARGIN = 40f;

	float w, h;

	// Snow.
	final float[] x = new float[FLAKES], y = new float[FLAKES], depth = new float[FLAKES], size = new float[FLAKES];
	final float[] turn = new float[FLAKES], spin = new float[FLAKES], phase = new float[FLAKES];
	final float[] vx = new float[FLAKES], vy = new float[FLAKES];
	final int[] kind = new int[FLAKES];

	// The cursor's trail, a ring buffer: newest at trailHead.
	final float[] tx = new float[TRAIL], ty = new float[TRAIL], tvx = new float[TRAIL], tvy = new float[TRAIL], age = new float[TRAIL];
	int trailHead, trailCount;

	// Glitter thrown by bursts and catches.
	final float[] bx = new float[BITS], by = new float[BITS], bvx = new float[BITS], bvy = new float[BITS];
	final float[] life = new float[BITS], span = new float[BITS], bsize = new float[BITS];
	final int[] hue = new int[BITS];
	private int nextBit;

	// Aurora sparks.
	final float[] sx = new float[SPARKS], sy = new float[SPARKS], sparkAge = new float[SPARKS];
	private final float[] sdx = new float[SPARKS], sdy = new float[SPARKS], wait = new float[SPARKS];

	/** The cursor, and whether it has moved yet (before that the game only knows (0, 0)). */
	float cx, cy;
	boolean cursor;
	private float firstX = Float.NaN, firstY;
	private float speedX, speedY;

	boolean holding;
	/** 0 to 1 while holding. */
	float charge;
	float vortexTurn;

	/** The shockwave: seconds since it started (at least {@link #WAVE_LIFE}: none), from where, how strong. */
	float waveAge = WAVE_LIFE, waveX, waveY, wavePower;

	int caught;
	/** Seconds since the last catch. */
	float sinceCatch = 10f;
	double time;
	private int random = 0x6A09E667;

	SnowToy(float w, float h) {
		this.w = w;
		this.h = h;
		for (int i = 0; i < FLAKES; i++) {
			float d = (i + .5f) / FLAKES;
			// Sorted by depth: far (0) is drawn first. Mostly dust far away, crystals near.
			depth[i] = d;
			float pick = next();
			kind[i] = d > .55f && pick > .93f - .06f * d ? BLUR : pick < .07f + .07f * d ? STAR : pick < .16f + .42f * d ? CRYSTAL : DUST;
			size[i] = kind[i] == DUST ? 3f + 5.5f * d + 2f * next() : kind[i] == CRYSTAL ? 9f + 21f * d * d + 5f * next()
					: kind[i] == STAR ? 13f + 18f * d : 46f + 44f * next();
			x[i] = next() * w;
			y[i] = next() * h;
			phase[i] = next() * 6.2832f;
			turn[i] = next() * 360f;
			spin[i] = (next() - .5f) * 50f;
			vy[i] = fall(i);
		}
		for (int i = 0; i < SPARKS; i++) {
			sparkAge[i] = -1f;
			wait[i] = FIRST_SPARK + i * 1.7f;
		}
	}

	private float next() {
		random ^= random << 13;
		random ^= random >>> 17;
		random ^= random << 5;
		return (random >>> 8) / (float) (1 << 24);
	}

	private float fall(int i) {
		return 20f + 62f * depth[i] + (kind[i] == DUST ? 0f : 10f);
	}

	void resize(float width, float height) {
		if (width == w && height == h || width <= 0 || height <= 0) {
			return;
		}
		for (int i = 0; i < FLAKES; i++) {
			x[i] *= width / w;
			y[i] *= height / h;
		}
		w = width;
		h = height;
	}

	/** One frame: the cursor's place and whether its button is down. */
	void frame(float dt, float mouseX, float mouseY, boolean down) {
		dt = Math.max(0f, Math.min(.1f, dt));
		mouse(dt, mouseX, mouseY, down);
		int steps = Math.max(1, (int) Math.ceil(dt / MAX_STEP));
		for (int i = 0; i < steps; i++) {
			step(dt / steps);
		}
	}

	private void mouse(float dt, float mx, float my, boolean down) {
		if (Float.isNaN(firstX)) {
			firstX = mx;
			firstY = my;
		}
		if (!cursor) {
			if (!down && Math.abs(mx - firstX) + Math.abs(my - firstY) < .5f) {
				return;
			}
			cursor = true;
			cx = mx;
			cy = my;
		}
		float dx = mx - cx, dy = my - cy;
		float moved = (float) Math.sqrt(dx * dx + dy * dy);
		if (dt > 0f) {
			float follow = 1f - (float) Math.exp(-dt * 24f);
			speedX += (dx / dt - speedX) * follow;
			speedY += (dy / dt - speedY) * follow;
			limitSpeed();
		}
		if (moved >= 1f) {
			// A fast swipe covers a lot of screen in one frame: fill the trail in between.
			int points = Math.min(12, 1 + (int) (moved / (TRAIL_STEP * 2.2f)));
			if (points > 1 || trailCount == 0 || distance(mx - tx[trailHead], my - ty[trailHead]) >= TRAIL_STEP) {
				for (int i = 1; i <= points; i++) {
					float t = i / (float) points;
					trailHead = (trailHead + 1) % TRAIL;
					trailCount = Math.min(TRAIL, trailCount + 1);
					tx[trailHead] = cx + dx * t;
					ty[trailHead] = cy + dy * t;
					tvx[trailHead] = speedX;
					tvy[trailHead] = speedY;
					age[trailHead] = dt * (1f - t);
				}
			}
		}
		cx = mx;
		cy = my;
		if (down) {
			holding = true;
			charge = Math.min(1f, charge + dt / CHARGE_TIME);
		} else if (holding) {
			holding = false;
			burst();
			charge = 0f;
		}
	}

	private void limitSpeed() {
		float s = distance(speedX, speedY);
		if (s > 3200f) {
			speedX *= 3200f / s;
			speedY *= 3200f / s;
		}
	}

	private static float distance(float dx, float dy) {
		return (float) Math.sqrt(dx * dx + dy * dy);
	}

	float vortexRadius() {
		return 200f + 360f * charge;
	}

	/** How far the shockwave has come. */
	float waveRadius() {
		float t = Math.min(1f, waveAge / WAVE_LIFE);
		return (140f + 460f * wavePower) * (1f - (1f - t) * (1f - t) * (1f - t));
	}

	private void burst() {
		waveAge = 0f;
		waveX = cx;
		waveY = cy;
		wavePower = .25f + .75f * charge;
		float reach = vortexRadius();
		for (int i = 0; i < FLAKES; i++) {
			float dx = x[i] - cx, dy = y[i] - cy, d = Math.max(4f, distance(dx, dy));
			if (d < reach) {
				float push = (360f + 1000f * wavePower) * (1f - .6f * d / reach) * (.7f + .6f * next());
				vx[i] = dx / d * push - dy / d * push * .25f;
				vy[i] = dy / d * push + dx / d * push * .25f;
				spin[i] += (next() - .5f) * 1400f * wavePower;
			}
		}
		int bits = 14 + (int) (60 * charge);
		for (int i = 0; i < bits; i++) {
			bit(cx, cy, 160f + 1500f * wavePower * (float) Math.sqrt(next()), i % 3);
		}
	}

	private void bit(float x0, float y0, float speed, int color) {
		int i = nextBit;
		nextBit = (nextBit + 1) % BITS;
		double a = next() * Math.PI * 2;
		bvx[i] = (float) Math.cos(a) * speed;
		bvy[i] = (float) Math.sin(a) * speed;
		bx[i] = x0 + bvx[i] * .012f;
		by[i] = y0 + bvy[i] * .012f;
		span[i] = life[i] = .45f + .6f * next();
		bsize[i] = 12f + 20f * next();
		hue[i] = color;
	}

	private void step(float dt) {
		time += dt;
		sinceCatch += dt;
		waveAge = Math.min(WAVE_LIFE, waveAge + dt);
		if (holding) {
			vortexTurn += dt * (200f + 420f * charge);
		}
		for (int i = 0; i < trailCount; i++) {
			age[(trailHead - i + TRAIL) % TRAIL] += dt;
		}
		while (trailCount > 0 && age[(trailHead - trailCount + 1 + TRAIL) % TRAIL] > TRAIL_LIFE) {
			trailCount--;
		}
		float gust = 16f * (float) Math.sin(time * .23) + 9f * (float) Math.sin(time * .61 + 1.3);
		for (int i = 0; i < FLAKES; i++) {
			flake(i, dt, gust);
		}
		for (int i = 0; i < BITS; i++) {
			if (life[i] > 0f) {
				life[i] -= dt;
				float drag = (float) Math.exp(-dt * 3.2f);
				bvx[i] *= drag;
				bvy[i] = bvy[i] * drag + 60f * dt;
				bx[i] += bvx[i] * dt;
				by[i] += bvy[i] * dt;
			}
		}
		for (int i = 0; i < SPARKS; i++) {
			spark(i, dt);
		}
	}

	private void flake(int i, float dt, float gust) {
		float near = .35f + .65f * depth[i];
		float calmX = (gust + 14f * (float) Math.sin(time * (.5 + .5 * depth[i]) + phase[i])) * near;
		// Light dust loses its speed sooner than big crystals.
		float drag = kind[i] == DUST ? 2.1f : 1.5f;
		float ease = 1f - (float) Math.exp(-dt * drag);
		vx[i] += (calmX - vx[i]) * ease;
		vy[i] += (fall(i) - vy[i]) * ease;
		spin[i] += ((phase[i] - 3.1416f) * 14f - spin[i]) * (1f - (float) Math.exp(-dt * .9f));

		// The wake: snow is dragged along behind the cursor and curls off to both sides.
		for (int k = 0; k < trailCount; k++) {
			int p = (trailHead - k + TRAIL) % TRAIL;
			if (age[p] > WAKE_LIFE) {
				break;
			}
			float dx = x[i] - tx[p], dy = y[i] - ty[p], d2 = dx * dx + dy * dy;
			if (d2 < WAKE_RADIUS * WAKE_RADIUS) {
				float f = 1f - d2 / (WAKE_RADIUS * WAKE_RADIUS);
				f *= f * (1f - age[p] / WAKE_LIFE) * near * dt;
				float side = tvx[p] * dy - tvy[p] * dx > 0f ? 1f : -1f;
				vx[i] += (tvx[p] - tvy[p] * side * .55f) * f * 2.6f;
				vy[i] += (tvy[p] + tvx[p] * side * .55f) * f * 2.6f;
				spin[i] += side * distance(tvx[p], tvy[p]) * f * 5f;
			}
		}

		if (holding) {
			float dx = x[i] - cx, dy = y[i] - cy, d = Math.max(1f, distance(dx, dy)), reach = vortexRadius();
			if (d < reach) {
				float ux = dx / d, uy = dy / d;
				float orbit = 34f + 105f * (phase[i] / 6.2832f) * (.6f + .4f * charge);
				float around = 210f + 420f * charge;
				float in = Math.max(-620f, Math.min(260f, (orbit - d) * 5f));
				float grip = 1f - (float) Math.exp(-dt * (3f + 11f * (1f - d / reach)));
				vx[i] += (ux * in - uy * around - vx[i]) * grip;
				vy[i] += (uy * in + ux * around - vy[i]) * grip;
				spin[i] += (360f + 300f * charge - spin[i]) * grip;
			}
		}
		if (waveAge < WAVE_LIFE) {
			float dx = x[i] - waveX, dy = y[i] - waveY, d = Math.max(1f, distance(dx, dy));
			float off = Math.abs(d - waveRadius());
			if (off < 46f) {
				float push = (1f - off / 46f) * (1f - waveAge / WAVE_LIFE) * wavePower * 5200f * near * dt;
				vx[i] += dx / d * push;
				vy[i] += dy / d * push;
			}
		}
		float s = distance(vx[i], vy[i]);
		if (s > MAX_SPEED) {
			vx[i] *= MAX_SPEED / s;
			vy[i] *= MAX_SPEED / s;
		}
		x[i] += vx[i] * dt;
		y[i] += vy[i] * dt;
		turn[i] = (turn[i] + spin[i] * dt) % 360f;
		if (x[i] < -MARGIN) {
			x[i] += w + 2 * MARGIN;
		} else if (x[i] > w + MARGIN) {
			x[i] -= w + 2 * MARGIN;
		}
		if (y[i] > h + MARGIN) {
			y[i] = -MARGIN * next();
			x[i] = next() * w;
			vx[i] *= .2f;
			vy[i] = fall(i);
		} else if (y[i] < -4 * MARGIN) {
			y[i] = -4 * MARGIN;
			vy[i] = Math.max(0f, vy[i]);
		}
	}

	private void spark(int i, float dt) {
		if (sparkAge[i] < 0f) {
			wait[i] -= dt;
			if (wait[i] <= 0f) {
				sparkAge[i] = 0f;
				sx[i] = w * (.10f + .80f * next());
				sy[i] = h * (.16f + .62f * next());
				double a = next() * Math.PI * 2;
				sdx[i] = (float) Math.cos(a) * 34f;
				sdy[i] = (float) Math.sin(a) * 20f;
			}
			return;
		}
		sparkAge[i] += dt;
		float sway = (float) (time * .9 + i * 2.1);
		sx[i] += (sdx[i] + 26f * (float) Math.cos(sway)) * dt;
		sy[i] += (sdy[i] + 22f * (float) Math.sin(sway * 1.3f)) * dt;
		if (sx[i] < 60f || sx[i] > w - 60f) {
			sdx[i] = Math.abs(sdx[i]) * (sx[i] < 60f ? 1f : -1f);
		}
		if (sy[i] < 60f || sy[i] > h - 90f) {
			sdy[i] = Math.abs(sdy[i]) * (sy[i] < 60f ? 1f : -1f);
		}
		if (cursor) {
			float dx = cx - sx[i], dy = cy - sy[i], d = Math.max(1f, distance(dx, dy));
			if (holding && d < vortexRadius()) {
				float pull = (140f + 260f * charge) * dt / d;
				sx[i] += dx * pull;
				sy[i] += dy * pull;
			}
			if (d < CATCH_RADIUS && sparkAge[i] > .15f) {
				caught++;
				sinceCatch = 0f;
				for (int k = 0; k < 14; k++) {
					bit(sx[i], sy[i], 60f + 260f * next(), k % 3);
				}
				gone(i);
				return;
			}
		}
		if (sparkAge[i] > SPARK_LIFE) {
			gone(i);
		}
	}

	private void gone(int i) {
		sparkAge[i] = -1f;
		wait[i] = 1.2f + 2.6f * next();
	}

	/** How bright spark {@code i} is, 0 when there is none. */
	float sparkLight(int i) {
		float a = sparkAge[i];
		return a < 0f ? 0f : Math.min(1f, a / SPARK_FADE) * Math.min(1f, Math.max(0f, SPARK_LIFE - a) / SPARK_FADE);
	}
}
