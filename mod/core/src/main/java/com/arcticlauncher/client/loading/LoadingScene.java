package com.arcticlauncher.client.loading;

import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Style;

/**
 * Arctic's loading screen: the night, the aurora, the mountains, the logo with its progress bar and the snow
 * to play with ({@link SnowToy}). One per loading overlay. Render thread; drawing allocates nothing. It uses
 * no game textures or fonts, as those are being loaded while it is up.
 */
public final class LoadingScene {
	private static final int STARS = 48, BRIGHT = 10;
	private static final float APPEAR = .55f;
	private static final int WHITE = 0xFFFFFFFF;

	private final LoadingTextures textures;
	private final LoadingPalette palette;
	private final LoadingPainter painter;
	private final float[] starX = new float[STARS], starY = new float[STARS], starSize = new float[STARS], starRate = new float[STARS];

	private SnowToy toy;
	private LoadingArt art;
	private String atlas, sky;
	private final String[] ridge = new String[LoadingArt.RIDGES];
	private final String[] retired = new String[LoadingArt.RIDGES + 1];

	private Gfx g;
	private float s, w, h;
	/** Opacity of what stands in front of the sky. */
	private float front;
	private long last;
	private long lastFrameEnd;
	private long lastBusyNs;
	private LoadingPainter.Ready pendingArt;
	private int pendingStage;
	private static final long MIN_FRAME_NS = 16_666_667L;
	private static final long RELOAD_QUIET_NS = 250_000_000L;
	private float skyShown, artShown, progress, sweep, tiltX, tiltY, brandTurn, brandSpin;
	private double time;
	private boolean closed;

	public LoadingScene(Style style, LoadingTextures textures) {
		this.textures = textures;
		palette = new LoadingPalette(style);
		painter = new LoadingPainter(textures, palette);
		for (int i = 0; i < STARS; i++) {
			starX[i] = Noise.hash(i * 3 + 1000);
			starY[i] = Noise.hash(i * 3 + 1001) * (i < BRIGHT ? .46f : .62f);
			starSize[i] = i < BRIGHT ? 20f + 22f * Noise.hash(i + 2000) : 3f + 4f * Noise.hash(i + 2000);
			starRate[i] = .5f + 1.6f * Noise.hash(i + 3000);
		}
		painter.start();
	}

	/** What the window is cleared to behind this scene (ARGB). */
	public static int night(Style style) {
		return new LoadingPalette(style).skyTop;
	}

	/**
	 * Draw one frame over whatever is there. The mouse is in window pixels (as is {@code width}×{@code height});
	 * {@code actual} is how much is loaded, 0 to 1; {@code alpha} fades the whole scene.
	 */
	public void draw(Gfx gfx, int width, int height, double mouseX, double mouseY, boolean down, float actual, boolean leaving, float alpha) {
		draw(gfx, width, height, mouseX, mouseY, down, actual, leaving, alpha, false);
	}

	public void draw(Gfx gfx, int width, int height, double mouseX, double mouseY, boolean down, float actual, boolean leaving, float alpha, boolean busy) {
		if (closed || width <= 0 || height <= 0) {
			return;
		}
		long now = System.nanoTime();
		float dt = last == 0 ? 0f : Math.min(.25f, (now - last) / 1e9f);
		last = now;
		g = gfx;
		s = LoadingArt.scale(width, height);
		w = width / s;
		h = height / s;
		release(retired);
		take(width, height, busy);
		advance(dt, (float) mouseX / s, (float) mouseY / s, down, actual, leaving);
		if (alpha <= 0f) {
			return;
		}
		float ps = gfx.pixelScale();
		float before = gfx.opacity(alpha);
		gfx.push();
		try {
			gfx.scale(1f / ps);
			// Leaving, the logo and snow go a little ahead of the sky, so the menu comes up through a clear night.
			front = leaving ? alpha : 1f;
			sky(width, height);
			if (art != null) {
				front *= ease(artShown);
				stars();
				moon();
				gfx.newLayer();
				ridge(0, 5f);
				ridge(1, 11f);
				snow(0, SnowToy.FLAKES / 3);
				ridge(2, 22f);
				gfx.newLayer();
				snow(SnowToy.FLAKES / 3, SnowToy.FLAKES * 2 / 3);
				logo();
				bar();
				gfx.newLayer();
				sparks();
				snow(SnowToy.FLAKES * 2 / 3, SnowToy.FLAKES);
				gfx.newLayer();
				cursor();
				counter();
			}
		} finally {
			gfx.pop();
			gfx.opacity(before);
			g = null;
			// Pace the loading screen at 60 FPS only once loading has finished (never sleep on the render thread mid-reload).
			long nowNs = System.nanoTime();
			if (!busy && (actual >= 0.999f || leaving) && lastFrameEnd != 0L) {
				long remaining = MIN_FRAME_NS - (nowNs - lastFrameEnd);
				if (remaining > 500_000L && remaining < MIN_FRAME_NS) {
					java.util.concurrent.locks.LockSupport.parkNanos(remaining);
				}
			}
			lastFrameEnd = System.nanoTime();
		}
	}

	/** Frees the textures and stops the painter. Not while a frame that used them is still being drawn. */
	public void close() {
		if (closed) {
			return;
		}
		closed = true;
		painter.stop();
		if (pendingArt != null) {
			if (pendingStage == 0 && pendingArt.atlas != null) {
				textures.discard(pendingArt.atlas);
			}
			for (int i = Math.max(0, pendingStage - 1); i < pendingArt.ridge.length; i++) {
				if (pendingArt.ridge[i] != null) {
					textures.discard(pendingArt.ridge[i]);
				}
			}
			pendingArt = null;
			pendingStage = 0;
		}
		release(retired);
		release(ridge);
		textures.release(atlas);
		textures.release(sky);
		atlas = sky = null;
	}

	private void release(String[] keys) {
		for (int i = 0; i < keys.length; i++) {
			if (keys[i] != null) {
				textures.release(keys[i]);
				keys[i] = null;
			}
		}
	}

	private void take(int width, int height, boolean busy) {
		long now = System.nanoTime();
		if (busy) {
			lastBusyNs = now;
		}
		boolean quiet = !busy && (lastBusyNs == 0L || (now - lastBusyNs) >= RELOAD_QUIET_NS);
		painter.want(width, height);
		// Upload the aurora sky backdrop once so we never contend with Minecraft's TextureAtlas glTexImage2D uploads
		// (and leave LoadingPainter's background thread idle at 0% CPU during resource loading).
		if (sky == null) {
			int[] pixels = painter.takeSky();
			if (pixels != null) {
				sky = textures.stream("sky", pixels, AuroraSky.W, AuroraSky.H);
			}
		}
		LoadingPainter.Ready ready = painter.takeArt();
		if (ready != null) {
			if (pendingArt != null) {
				if (pendingStage == 0 && pendingArt.atlas != null) {
					textures.discard(pendingArt.atlas);
				}
				for (int i = Math.max(0, pendingStage - 1); i < pendingArt.ridge.length; i++) {
					if (pendingArt.ridge[i] != null) {
						textures.discard(pendingArt.ridge[i]);
					}
				}
			}
			pendingArt = ready;
			pendingStage = 0;
		}
		// Stagger GPU texture uploads (1 per frame) and pause during heavy reload slices to avoid glTexImage2D stalls.
		if (pendingArt != null && (quiet || atlas == null)) {
			if (pendingStage == 0) {
				retired[ridge.length] = atlas;
				art = pendingArt.art;
				atlas = textures.publish(pendingArt.atlas);
				pendingStage = 1;
			} else {
				int idx = pendingStage - 1;
				if (idx < ridge.length) {
					retired[idx] = ridge[idx];
					ridge[idx] = textures.publish(pendingArt.ridge[idx]);
					pendingStage++;
				}
				if (pendingStage - 1 >= ridge.length) {
					pendingArt = null;
					pendingStage = 0;
				}
			}
		}
	}

	private void advance(float dt, float mouseX, float mouseY, boolean down, float actual, boolean leaving) {
		time += dt;
		if (toy == null) {
			toy = new SnowToy(w, h);
		}
		toy.resize(w, h);
		toy.frame(dt, mouseX, mouseY, down);
		skyShown = sky == null ? 0f : Math.min(1f, skyShown + dt / APPEAR);
		artShown = art == null ? 0f : Math.min(1f, artShown + dt / APPEAR);
		float goal = leaving ? 1f : Math.max(0f, Math.min(1f, actual));
		progress += (goal - progress) * (1f - (float) Math.exp(-dt * (leaving ? 30f : 7f)));
		if (goal - progress < .002f && goal > progress) {
			progress = goal;
		}
		sweep = (sweep + dt / 1.9f) % 1f;
		float toX = toy.cursor ? Math.max(-1f, Math.min(1f, toy.cx / w * 2f - 1f)) : 0f;
		float toY = toy.cursor ? Math.max(-1f, Math.min(1f, toy.cy / h * 2f - 1f)) : 0f;
		float follow = 1f - (float) Math.exp(-dt * 3.5f);
		tiltX += (toX - tiltX) * follow;
		tiltY += (toY - tiltY) * follow;
		// Brushing past the logo sets it spinning.
		if (toy.cursor && toy.trailCount > 0) {
			float dx = toy.cx - w / 2f, dy = toy.cy - brandY();
			if (dx * dx + dy * dy < 110f * 110f && toy.age[toy.trailHead] < .1f) {
				float vx = toy.tvx[toy.trailHead], vy = toy.tvy[toy.trailHead];
				brandSpin += (dx * vy - dy * vx) / 110f * dt * 2.4f;
			}
		}
		brandSpin = Math.max(-900f, Math.min(900f, brandSpin)) * (float) Math.exp(-dt * 1.1f);
		brandTurn = (brandTurn + (brandSpin + 5f) * dt) % 360f;
	}

	// --- pieces

	private static float ease(float t) {
		return t * t * (3f - 2f * t);
	}

	/** An atlas picture centered on (cx, cy) in design units, {@code size} wide. */
	private void sprite(int id, float cx, float cy, float size, float degrees, int color, float alpha) {
		int tint = Draw.alpha(color, alpha * front);
		if (tint >>> 24 == 0) {
			return;
		}
		int cw = art.cellW[id], ch = art.cellH[id];
		float k = size * s / cw;
		g.push();
		g.translate(cx * s, cy * s);
		if (degrees != 0f) {
			g.rotate(degrees);
		}
		g.scale(k);
		g.textureTinted(atlas, -cw / 2, -ch / 2, cw, ch, art.cellX[id], art.cellY[id], cw, ch, art.atlasW, art.atlasH, tint);
		g.pop();
	}

	/** An atlas picture at its own size (made for this window), its top left at whole pixels. */
	private void exact(int id, int px, int py, int color, float alpha) {
		int tint = Draw.alpha(color, alpha * front);
		if (tint >>> 24 != 0) {
			g.textureTinted(atlas, px, py, art.cellW[id], art.cellH[id], art.cellX[id], art.cellY[id], art.cellW[id], art.cellH[id],
					art.atlasW, art.atlasH, tint);
		}
	}

	private void sky(int width, int height) {
		if (skyShown < 1f) {
			int split = height * 2 / 5;
			g.gradient(0, 0, width, split, palette.skyTop, palette.skyMid);
			g.gradient(0, split, width, height, palette.skyMid, palette.horizon);
		}
		if (sky != null) {
			// One texel in from the edge: older renderers wrap around when filtering there.
			g.textureTinted(sky, 0, 0, width, height, 1f, 1f, AuroraSky.W - 2, AuroraSky.H - 2, AuroraSky.W, AuroraSky.H,
					Draw.alpha(WHITE, ease(skyShown)));
		}
	}

	private void stars() {
		for (int i = STARS - 1; i >= 0; i--) {
			float x = starX[i] * w - tiltX * 3f, y = starY[i] * h - tiltY * 2f;
			float mx = x - moonX(), my = y - moonY();
			if (mx * mx + my * my < 62f * 62f) {
				continue;
			}
			float twinkle = .5f + .5f * (float) Math.sin(time * starRate[i] * 2.2 + i * 1.7);
			if (i >= BRIGHT) {
				sprite(LoadingArt.DOT, x, y, starSize[i], 0f, i % 5 == 0 ? palette.ice : WHITE, .25f + .6f * twinkle);
			} else {
				// Bright stars flare now and then: four fine rays.
				float flare = twinkle * twinkle * twinkle;
				sprite(LoadingArt.DOT, x, y, 7f, 0f, WHITE, .65f + .35f * twinkle);
				sprite(LoadingArt.STAR, x, y, starSize[i] * (.7f + .65f * flare), 0f, i % 2 == 0 ? palette.ice : WHITE, .30f + .70f * flare);
			}
		}
		shootingStar();
	}

	private void shootingStar() {
		double cycle = time / 7.5 + .45;
		int number = (int) cycle;
		float t = (float) (cycle - number) * 7.5f / .85f;
		if (t >= 1f) {
			return;
		}
		float x0 = w * (.12f + .55f * Noise.hash(number * 5 + 77)), y0 = h * (.05f + .14f * Noise.hash(number * 5 + 78));
		float light = (float) Math.sin(Math.PI * t);
		for (int i = 0; i < 18; i++) {
			float back = i / 18f;
			float at = t * 430f - back * 120f * Math.min(1f, t * 3f);
			sprite(LoadingArt.DOT, x0 + at, y0 + at * .36f, 7.5f * (1f - back * .75f), 0f, i < 3 ? WHITE : palette.ice, light * (1f - back) * .8f);
		}
	}

	private float moonX() {
		return w * .835f - tiltX * 5f;
	}

	private float moonY() {
		return h * .165f - tiltY * 3f;
	}

	private void moon() {
		float x = moonX(), y = moonY();
		float breath = .5f + .5f * (float) Math.sin(time * .5);
		sprite(LoadingArt.GLOW, x, y, 620f, 0f, palette.auroraMid, .13f + .03f * breath);
		sprite(LoadingArt.GLOW, x + 6f, y + 4f, 250f, 0f, palette.ice, .30f + .05f * breath);
		sprite(LoadingArt.MOON, x, y, LoadingArt.MOON_SIZE, 0f, WHITE, 1f);
	}

	private void ridge(int layer, float parallax) {
		float drawn = LoadingArt.RIDGE_H[layer] * s;
		int left = Math.round(-LoadingArt.OVERSCAN * s), right = Math.round((w + LoadingArt.OVERSCAN) * s);
		g.push();
		g.translate(-tiltX * parallax * s, h * s - drawn + (parallax * .35f - tiltY * parallax * .3f + 4f) * s);
		// From the second row: older renderers wrap around when filtering at the edge, and the last row is solid.
		g.textureTinted(ridge[layer], left, 0, right - left, Math.round(drawn), 0f, 1f, art.ridgeW[layer], art.ridgeH[layer] - 1,
				art.ridgeW[layer], art.ridgeH[layer], Draw.alpha(WHITE, front));
		g.pop();
		if (layer == 1) {
			// Cold mist lying in the valley, behind the trees.
			for (int i = 0; i < 5; i++) {
				float x = w * (i + .5f) / 5f + 60f * (float) Math.sin(time * .11 + i * 2.4);
				g.push();
				g.translate(x * s, (h - 105f) * s);
				g.scale(s);
				int cw = art.cellW[LoadingArt.GLOW], ch = art.cellH[LoadingArt.GLOW];
				g.textureTinted(atlas, -360, -80, 720, 160, art.cellX[LoadingArt.GLOW], art.cellY[LoadingArt.GLOW], cw, ch, art.atlasW, art.atlasH,
						Draw.alpha(palette.horizon, .34f * front));
				g.pop();
			}
		}
	}

	private float brandY() {
		return h * .345f + 6f * (float) Math.sin(time * 1.15);
	}

	private void logo() {
		float cx = w / 2f, cy = brandY();
		float breath = .5f + .5f * (float) Math.sin(time * 1.15 + .8);
		float quick = Math.min(1f, Math.abs(brandSpin) / 500f);
		sprite(LoadingArt.GLOW, cx, cy, 600f + 40f * breath, 0f, palette.accent, .17f + .06f * breath + .12f * quick);
		sprite(LoadingArt.GLOW, cx, cy, 300f + 26f * breath, 0f, palette.ice, .22f + .10f * breath + .15f * quick);
		// Frost motes circle the logo.
		for (int i = 0; i < 14; i++) {
			double a = time * (.22 + .02 * (i % 4)) + i * 6.2832 / 14;
			float r = 128f + 13f * (float) Math.sin(time * .8 + i * 1.9);
			float light = .5f + .5f * (float) Math.sin(time * 1.9 + i * 2.7);
			sprite(i % 5 == 0 ? LoadingArt.STAR : LoadingArt.DOT, cx + r * (float) Math.cos(a), cy + r * (float) Math.sin(a), i % 5 == 0 ? 20f : 5.5f, 0f,
					palette.ice, .18f + .55f * light);
		}
		float size = LoadingArt.BRAND_SIZE * (1f + .025f * breath);
		float cell = size * art.cellW[LoadingArt.BRAND] / (art.cellW[LoadingArt.BRAND] - 4f);
		// Soft translucent dark circle behind the snowflake so it stays crisp against the aurora.
		sprite(LoadingArt.GLOW, cx, cy, size * 1.65f, 0f, 0xFF04080F, .56f);
		sprite(LoadingArt.BRAND, cx, cy, cell, brandTurn, WHITE, 1f);

		int mid = Math.round(cx * s);
		int wordY = Math.round((h * .505f + 30f) * s);
		exact(LoadingArt.WORD_GLOW, mid - art.cellW[LoadingArt.WORD_GLOW] / 2, wordY - art.cellH[LoadingArt.WORD_GLOW] / 2, palette.skyTop, .75f);
		exact(LoadingArt.WORD_GLOW, mid - art.cellW[LoadingArt.WORD_GLOW] / 2, wordY - art.cellH[LoadingArt.WORD_GLOW] / 2, palette.accent, .26f + .14f * breath);
		exact(LoadingArt.WORD, mid - art.cellW[LoadingArt.WORD] / 2, wordY - art.cellH[LoadingArt.WORD] / 2, WHITE, 1f);
		int clientY = wordY + Math.round(68f * s);
		exact(LoadingArt.CLIENT, mid - art.cellW[LoadingArt.CLIENT] / 2, clientY - art.cellH[LoadingArt.CLIENT] / 2, palette.accent, .95f);
		// Hairlines either side of CLIENT, fading outward.
		int gap = art.cellW[LoadingArt.CLIENT] / 2 + Math.round(12f * s), length = Math.round(80f * s);
		int thick = Math.max(1, Math.round(1.4f * s)), parts = 10;
		for (int i = 0; i < parts; i++) {
			int color = Draw.alpha(palette.accent, .55f * (1f - (i + .5f) / parts) * front);
			int from = gap + length * i / parts, to = gap + length * (i + 1) / parts;
			g.fill(mid - to, clientY, mid - from, clientY + thick, color);
			g.fill(mid + from, clientY, mid + to, clientY + thick, color);
		}
	}

	private void bar() {
		int bw = art.cellW[LoadingArt.BAR], bh = art.cellH[LoadingArt.BAR];
		int x = Math.round(w / 2f * s) - bw / 2, y = Math.round(h * .705f * s) - bh / 2;
		float pulse = .5f + .5f * (float) Math.sin(time * 2.1);
		sprite(LoadingArt.BAR_GLOW, (x + bw / 2f) / s, (y + bh / 2f) / s, art.cellW[LoadingArt.BAR_GLOW] * 2f / s, 0f, palette.skyTop, .55f);
		exact(LoadingArt.BAR, x, y, WHITE, 1f);

		int fw = art.cellW[LoadingArt.BAR_FILL], fh = art.cellH[LoadingArt.BAR_FILL];
		int fx = x + (bw - fw) / 2, fy = y + (bh - fh) / 2;
		int filled = Math.min(fw, Math.round(fw * progress));
		if (filled > 0) {
			filled = Math.max(fh, filled);
			int ax = art.cellX[LoadingArt.BAR_FILL], ay = art.cellY[LoadingArt.BAR_FILL], cap = fh / 2;
			int tint = Draw.alpha(WHITE, front);
			// The straight part, then the round end moved to where the progress is.
			g.textureTinted(atlas, fx, fy, filled - cap, fh, ax, ay, filled - cap, fh, art.atlasW, art.atlasH, tint);
			g.textureTinted(atlas, fx + filled - cap, fy, cap, fh, ax + fw - cap, ay, cap, fh, art.atlasW, art.atlasH, tint);
			shine(fx + cap, fx + filled - cap, fy, fh);
			float ex = (fx + filled - cap) / s, ey = (fy + fh / 2f) / s;
			float lead = progress >= 1f ? .55f : 1f;
			sprite(LoadingArt.GLOW, ex, ey, 92f + 16f * pulse, 0f, palette.accent, .62f * lead);
			sprite(LoadingArt.GLOW, ex, ey, 34f, 0f, WHITE, .85f * lead);
			sprite(LoadingArt.STAR, ex, ey, 58f + 16f * pulse, 0f, WHITE, (.45f + .4f * pulse) * lead);
		}
		int percent = Math.max(0, Math.min(100, (int) (progress * 100f + .5f)));
		number(percent, true, w / 2f, (y + bh) / s + 30f, 1f, palette.text, .92f);
	}

	/** Two highlights travel along the filled part, cut off at its ends. */
	private void shine(int from, int to, int y, int height) {
		int width = Math.round(120f * s), cw = art.cellW[LoadingArt.SHINE], ch = art.cellH[LoadingArt.SHINE];
		int full = art.cellW[LoadingArt.BAR_FILL];
		for (int i = 0; i < 2; i++) {
			float at = (sweep + i * .5f) % 1f;
			int x = from - width + Math.round((full + width) * at);
			int x0 = Math.max(from, x), x1 = Math.min(to, x + width);
			int cut = (x0 - x) * cw / width, region = (x1 - x0) * cw / width;
			if (x1 > x0 && region > 0) {
				g.textureTinted(atlas, x0, y, x1 - x0, height, art.cellX[LoadingArt.SHINE] + cut, art.cellY[LoadingArt.SHINE], region, ch,
						art.atlasW, art.atlasH, Draw.alpha(WHITE, .62f * front));
			}
		}
	}

	/** Digits centered on cx (design units); the glyphs are the art's own. */
	private void number(int value, boolean percent, float cx, float cy, float size, int color, float alpha) {
		float width = numberWidth(value, percent);
		float x = cx - width * size / 2f;
		int digits = value >= 100 ? 3 : value >= 10 ? 2 : 1;
		int power = digits == 3 ? 100 : digits == 2 ? 10 : 1;
		for (int i = 0; i < digits; i++, power /= 10) {
			x = glyph(LoadingArt.DIGIT + value / power % 10, x, cy, size, color, alpha);
		}
		if (percent) {
			glyph(LoadingArt.PERCENT, x + 3f * size, cy, size * .86f, palette.muted, alpha * .9f);
		}
	}

	private float glyph(int id, float x, float cy, float size, int color, float alpha) {
		float width = art.cellW[id] / art.scale;
		if (size == 1f) {
			exact(id, Math.round(x * s), Math.round(cy * s) - art.cellH[id] / 2, color, alpha);
		} else {
			sprite(id, x + width * size / 2f, cy, width * size, 0f, color, alpha);
		}
		return x + (width - LoadingArt.DIGIT_CAP * (.5f - LoadingArt.DIGIT_TRACK)) * size;
	}

	private float numberWidth(int value, boolean percent) {
		float width = 0f;
		int left = Math.min(999, value);
		do {
			width += art.cellW[LoadingArt.DIGIT + left % 10] / art.scale - LoadingArt.DIGIT_CAP * (.5f - LoadingArt.DIGIT_TRACK);
			left /= 10;
		} while (left > 0);
		return width + (percent ? 3f + art.cellW[LoadingArt.PERCENT] / art.scale * .86f : 0f);
	}

	private void snow(int from, int to) {
		SnowToy t = toy;
		for (int i = from; i < to; i++) {
			float d = t.depth[i];
			float fast = Math.min(1f, (Math.abs(t.vx[i]) + Math.abs(t.vy[i] - 60f)) / 500f);
			// Snow in front of the lettering and the bar thins out, so they stay easy to read.
			float clear = from == 0 ? 1f : 1f - .72f * (1f - Noise.smooth(230f, 330f, Math.abs(t.x[i] - w / 2f)))
					* (1f - Noise.smooth(.15f, .20f, Math.abs(t.y[i] / h - .615f)));
			if (t.kind[i] == SnowToy.BLUR) {
				sprite(LoadingArt.GLOW, t.x[i], t.y[i], t.size[i], 0f, palette.snow, .30f * clear);
			} else if (t.kind[i] == SnowToy.DUST) {
				sprite(LoadingArt.DOT, t.x[i], t.y[i], t.size[i] * (1f + .3f * fast), 0f, WHITE, (.30f + .45f * d + .25f * fast) * clear);
			} else if (t.kind[i] == SnowToy.CRYSTAL) {
				sprite(t.size[i] > 17f ? LoadingArt.FLAKE : LoadingArt.FLAKE_FINE, t.x[i], t.y[i], t.size[i], t.turn[i],
						i % 3 == 0 ? palette.ice : WHITE, (.42f + .42f * d + .16f * fast) * clear);
			} else {
				float shimmer = .5f + .5f * (float) Math.sin(time * 2.6 + t.phase[i]);
				sprite(LoadingArt.GLOW, t.x[i], t.y[i], t.size[i] * 1.9f, 0f, palette.accent, (.20f + .16f * shimmer + .25f * fast) * clear);
				sprite(LoadingArt.STAR, t.x[i], t.y[i], t.size[i] * (1.05f + .35f * shimmer), t.turn[i] * .5f, WHITE, (.55f + .45f * shimmer) * clear);
			}
		}
	}

	private int hue(int i) {
		return i == 0 ? palette.auroraLow : i == 1 ? palette.ice : palette.auroraHigh;
	}

	private void sparks() {
		for (int i = 0; i < SnowToy.SPARKS; i++) {
			float light = toy.sparkLight(i);
			if (light <= 0f) {
				continue;
			}
			float x = toy.sx[i], y = toy.sy[i], pulse = .5f + .5f * (float) Math.sin(time * 3.1 + i * 2);
			int color = i % 3 == 1 ? palette.auroraMid : hue(i % 3);
			sprite(LoadingArt.GLOW, x, y, 104f + 18f * pulse, 0f, color, .50f * light);
			sprite(LoadingArt.GLOW, x, y, 38f, 0f, Draw.mix(color, WHITE, .55f), .95f * light);
			sprite(LoadingArt.STAR, x, y, 40f + 12f * pulse, (float) (time * 40 % 360), WHITE, .9f * light);
		}
	}

	private void cursor() {
		SnowToy t = toy;
		for (int i = 0; i < SnowToy.BITS; i++) {
			if (t.life[i] > 0f) {
				float left = t.life[i] / t.span[i];
				int color = hue(t.hue[i]);
				sprite(LoadingArt.DOT, t.bx[i], t.by[i], t.bsize[i] * .42f, 0f, color, left);
				sprite(LoadingArt.STAR, t.bx[i], t.by[i], t.bsize[i] * (.7f + .5f * left), 0f, Draw.mix(color, WHITE, .55f), left);
			}
		}
		if (t.waveAge < SnowToy.WAVE_LIFE) {
			float left = 1f - t.waveAge / SnowToy.WAVE_LIFE, r = t.waveRadius();
			sprite(LoadingArt.GLOW, t.waveX, t.waveY, r * 2.1f, 0f, palette.accent, .34f * left * left * t.wavePower);
			sprite(LoadingArt.RING, t.waveX, t.waveY, r * 2f / .9f, 0f, palette.ice, left * (.35f + .6f * t.wavePower));
		}
		if (!t.cursor) {
			return;
		}
		trail();
		if (t.holding) {
			vortex();
		}
		sprite(LoadingArt.GLOW, t.cx, t.cy, 54f + 60f * t.charge, 0f, palette.accent, .40f + .25f * t.charge);
		sprite(LoadingArt.DOT, t.cx, t.cy, 11f + 8f * t.charge, 0f, WHITE, .95f);
	}

	/** An icy comet tail behind the cursor: soft light underneath, a bright core on top. */
	private void trail() {
		SnowToy t = toy;
		float px = t.cx, py = t.cy, pa = 0f;
		for (int k = 0; k < t.trailCount; k++) {
			int p = (t.trailHead - k + SnowToy.TRAIL) % SnowToy.TRAIL;
			float a = Math.min(1f, t.age[p] / SnowToy.TRAIL_LIFE);
			float dx = t.tx[p] - px, dy = t.ty[p] - py;
			int parts = Math.max(1, Math.min(6, (int) (Math.sqrt(dx * dx + dy * dy) / 5f)));
			for (int i = 1; i <= parts; i++) {
				float f = i / (float) parts, left = 1f - (pa + (a - pa) * f);
				float x = px + dx * f, y = py + dy * f;
				if (i == parts) {
					sprite(LoadingArt.GLOW, x, y, 20f + 62f * left, 0f, palette.accent, .34f * left);
				}
				sprite(LoadingArt.DOT, x, y, 2f + 15f * left, 0f, Draw.mix(palette.accent, WHITE, left), .85f * left * left);
			}
			if (k % 5 == 2) {
				float left = 1f - a;
				sprite(LoadingArt.STAR, t.tx[p] + 9f * (float) Math.sin(p * 2.3), t.ty[p] + 9f * (float) Math.cos(p * 3.1) + 16f * a, 20f * left, p * 31f,
						WHITE, .8f * left);
			}
			px = t.tx[p];
			py = t.ty[p];
			pa = a;
		}
	}

	/** Three frost arms wind into the cursor while the button is held. */
	private void vortex() {
		SnowToy t = toy;
		float reach = t.vortexRadius(), light = .25f + .75f * t.charge;
		sprite(LoadingArt.GLOW, t.cx, t.cy, reach * 1.7f, 0f, palette.auroraMid, .26f * light);
		for (int arm = 0; arm < 3; arm++) {
			for (int i = 0; i < 18; i++) {
				float f = (i + 1) / 18f;
				double a = Math.toRadians(t.vortexTurn + arm * 120f - f * 230f);
				float r = 12f + reach * .46f * f;
				sprite(LoadingArt.DOT, t.cx + r * (float) Math.cos(a), t.cy + r * (float) Math.sin(a), 30f - 19f * f, 0f,
						Draw.mix(WHITE, hue(arm), .20f + .7f * f), light * (1f - f) * .80f);
			}
		}
		// The rim tightens as it charges.
		sprite(LoadingArt.RING, t.cx, t.cy, reach * (1.5f - .5f * t.charge), 0f, palette.ice, .26f * light);
	}

	/** Caught sparks, once there are any. */
	private void counter() {
		if (toy.caught == 0) {
			return;
		}
		int shown = Math.min(999, toy.caught);
		float pop = Math.max(0f, 1f - toy.sinceCatch / .35f);
		float right = w - 34f, y = h - 34f;
		float width = numberWidth(shown, false);
		number(shown, false, right - width / 2f, y, 1f + .30f * pop, palette.text, .85f);
		sprite(LoadingArt.GLOW, right - width - 18f, y, 40f + 40f * pop, 0f, palette.auroraLow, .30f + .5f * pop);
		sprite(LoadingArt.STAR, right - width - 18f, y, 30f + 18f * pop, 0f, Draw.mix(palette.auroraLow, WHITE, .5f), .95f);
	}
}
