package com.arcticlauncher.client.loading;

/**
 * Paints everything the loading screen shows as pictures on its own thread: the still art once per window
 * size, then the moving sky about thirty times a second. The render thread, which is also loading the game,
 * only copies finished pixels. While the game is too busy to draw, it waits; it stops by itself only when the
 * overlay seems to have been thrown away (a big modpack can hold up the game for a long time).
 */
final class LoadingPainter implements Runnable {
	private static final long FRAME_NANOS = 100_000_000L;
	private static final long IDLE_NANOS = 300_000_000_000L;
	private static final String[] RIDGE_NAMES = {"far", "mid", "near"};

	/** Finished art on its way to the renderer: pictures already copied for it. */
	static final class Ready {
		final LoadingArt art;
		final Object atlas;
		final Object[] ridge = new Object[LoadingArt.RIDGES];

		Ready(LoadingArt art, LoadingTextures textures, int number) {
			this.art = art;
			atlas = textures.stage("atlas-" + number, art.atlas, art.atlasW, art.atlasH);
			art.atlas = null;
			for (int i = 0; i < ridge.length; i++) {
				ridge[i] = textures.stage("ridge-" + RIDGE_NAMES[i] + "-" + number, art.ridge[i], art.ridgeW[i], art.ridgeH[i]);
				art.ridge[i] = null;
			}
		}

		void discard(LoadingTextures textures) {
			textures.discard(atlas);
			for (Object r : ridge) {
				textures.discard(r);
			}
		}
	}

	private static int numbers;

	private final LoadingTextures textures;
	private final LoadingPalette palette;
	private final long started = System.nanoTime();
	private volatile int wantW, wantH;
	private volatile long asked = started;
	private volatile boolean stopped;
	private volatile Throwable failure;

	private Ready ready;
	private int[] back = new int[AuroraSky.W * AuroraSky.H];
	private int[] fresh = new int[AuroraSky.W * AuroraSky.H];
	private int[] shown = new int[AuroraSky.W * AuroraSky.H];
	private boolean hasFresh;

	LoadingPainter(LoadingTextures textures, LoadingPalette palette) {
		this.textures = textures;
		this.palette = palette;
	}

	void start() {
		Thread thread = new Thread(this, "Arctic loading screen painter"); // i18n-ignore: thread name
		thread.setDaemon(true);
		thread.setPriority(Thread.NORM_PRIORITY - 1);
		thread.start();
	}

	/** The window's size in pixels; called every frame. */
	void want(int width, int height) {
		wantW = width;
		wantH = height;
		asked = System.nanoTime();
	}

	/** Newly finished art, once; null if there is none. */
	synchronized Ready takeArt() {
		Ready r = ready;
		ready = null;
		return r;
	}

	/** The latest sky if it is one the caller has not had yet, else null. Valid until the next call. */
	synchronized int[] takeSky() {
		if (!hasFresh) {
			return null;
		}
		hasFresh = false;
		int[] taken = fresh;
		fresh = shown;
		shown = taken;
		return taken;
	}

	Throwable failure() {
		return failure;
	}

	synchronized void stop() {
		stopped = true;
		notifyAll();
		if (ready != null) {
			ready.discard(textures);
			ready = null;
		}
	}

	@Override
	public void run() {
		try {
			AuroraSky sky = new AuroraSky(palette);
			paintSky(sky);
			int artW = 0, artH = 0;
			while (!stopped && System.nanoTime() - asked < IDLE_NANOS) {
				long from = System.nanoTime();
				int w = wantW, h = wantH;
				if (w > 0 && h > 0 && (w != artW || h != artH)) {
					int number;
					synchronized (LoadingPainter.class) {
						number = numbers++;
					}
					Ready made = new Ready(new LoadingArt(w, h, palette), textures, number);
					artW = w;
					artH = h;
					offer(made);
					Thread.currentThread().setPriority(Thread.MIN_PRIORITY);
				}
				boolean taken;
				synchronized (this) {
					taken = !hasFresh;
				}
				if (taken) {
					paintSky(sky);
				}
				long left = FRAME_NANOS - (System.nanoTime() - from);
				synchronized (this) {
					if (left > 0 && !stopped) {
						wait(left / 1_000_000L, (int) (left % 1_000_000L));
					}
				}
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (Throwable e) {
			failure = e;
		}
	}

	private synchronized void offer(Ready made) {
		if (ready != null) {
			ready.discard(textures);
		}
		if (stopped) {
			made.discard(textures);
			ready = null;
		} else {
			ready = made;
		}
	}

	private void paintSky(AuroraSky sky) {
		sky.paint((System.nanoTime() - started) / 1e9 + 40.0, back);
		synchronized (this) {
			int[] painted = back;
			back = fresh;
			fresh = painted;
			hasFresh = true;
		}
	}

	/** {@code from} toward {@code to}, RGB only. */
	static int blend(int from, int to, float t) {
		t = t < 0f ? 0f : t > 1f ? 1f : t;
		int r = from >> 16 & 255, g = from >> 8 & 255, b = from & 255;
		return (int) (r + ((to >> 16 & 255) - r) * t + .5f) << 16 | (int) (g + ((to >> 8 & 255) - g) * t + .5f) << 8 | (int) (b + ((to & 255) - b) * t + .5f);
	}

	/** RGB made lighter or darker. */
	static int shade(int rgb, float by) {
		return Math.min(255, (int) ((rgb >> 16 & 255) * by)) << 16 | Math.min(255, (int) ((rgb >> 8 & 255) * by)) << 8 | Math.min(255, (int) ((rgb & 255) * by));
	}
}
