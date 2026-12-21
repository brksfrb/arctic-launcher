package com.arcticlauncher.client.feature;

import java.util.Locale;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;

/**
 * High-resolution screenshots (1080p to 8K) from the Screenshots mod. Everything here is version-independent:
 * the presets, the size maths, the key handling and the capture state machine. Each Minecraft version supplies a
 * {@link Backend} that renders one extra frame into a temporarily enlarged main framebuffer and saves it; the frame
 * hook (a mixin at the start of the game renderer's frame) calls {@link #frame}.
 */
public final class HiresScreenshot {
	/** Longest edge allowed while a shader pack is active: its own buffers grow with the main target and cost memory. */
	public static final int SHADER_MAX_EDGE = 3840;
	/** How long a saved screenshot may stay unreported before the state machine goes back to idle by itself. */
	public static final long SAVING_TIMEOUT_NANOS = 60_000_000_000L;
	/** How long a requested capture may wait for the frame hook before it is dropped (the hook never ran: a mod or screen swallowed the frame). */
	public static final long REQUESTED_TIMEOUT_NANOS = 5_000_000_000L;
	/** The key value of an unbound key. */
	public static final String UNBOUND = "key.keyboard.unknown";

	private HiresScreenshot() {}

	/** The size presets. The longest edge of the picture is the preset's width; the other edge follows the window's shape. */
	public enum Resolution {
		P1080("1080p", 1920, 1080),
		P1440("1440p", 2560, 1440),
		P4K("4k", 3840, 2160),
		P8K("8k", 7680, 4320);

		public static final Resolution DEFAULT = P4K;

		private final String id;
		private final int width;
		private final int height;

		Resolution(String id, int width, int height) {
			this.id = id;
			this.width = width;
			this.height = height;
		}

		/** What the config stores. */
		public String id() {
			return id;
		}

		public int width() {
			return width;
		}

		public int height() {
			return height;
		}

		/** What the settings show ("1080p (1920x1080)"). */
		public String label() {
			return (this == P4K ? "4K" : this == P8K ? "8K" : id) + " (" + width + "x" + height + ")"; // i18n-ignore: a size
		}

		/** The preset named by a stored value; anything unknown or missing is the default (4K). */
		public static Resolution parse(String value) {
			if (value != null) {
				String v = value.trim().toLowerCase(Locale.ROOT);
				for (Resolution r : values()) {
					if (r.id.equals(v) || r.name().toLowerCase(Locale.ROOT).equals(v)) {
						return r;
					}
				}
			}
			return DEFAULT;
		}
	}

	/** The size a capture will have, and why it differs from the preset, if it does. */
	public static final class Plan {
		public final int width;
		public final int height;
		/** Cut down to the graphics card's largest texture. */
		public final boolean clamped;
		/** Cut down because a shader pack is on. */
		public final boolean shaderCapped;
		/** Cut down to the version's own limit (see {@link Backend#edgeCap}). */
		public final boolean edgeCapped;

		Plan(int width, int height, boolean clamped, boolean shaderCapped, boolean edgeCapped) {
			this.width = width;
			this.height = height;
			this.clamped = clamped;
			this.shaderCapped = shaderCapped;
			this.edgeCapped = edgeCapped;
		}
	}

	/**
	 * The picture's size: its longest edge is the preset's width and the shorter edge keeps the window's aspect ratio;
	 * both are then scaled down together, never up, until they fit {@code maxTexture} (GL_MAX_TEXTURE_SIZE, 0 or less
	 * when unknown). A shader pack lowers the longest edge to {@link #SHADER_MAX_EDGE}. Edges are at least 1.
	 */
	public static Plan plan(Resolution resolution, int windowWidth, int windowHeight, int maxTexture, boolean shaders) {
		return plan(resolution, windowWidth, windowHeight, maxTexture, shaders, 0);
	}

	/** {@link #plan(Resolution, int, int, int, boolean)} with a version's own cap on the longest edge ({@code edgeCap} 0 or less: none). */
	public static Plan plan(Resolution resolution, int windowWidth, int windowHeight, int maxTexture, boolean shaders, int edgeCap) {
		long ww = windowWidth > 0 ? windowWidth : 16;
		long wh = windowHeight > 0 ? windowHeight : 9;
		long longEdge = resolution.width();
		boolean shaderCapped = false;
		if (shaders && longEdge > SHADER_MAX_EDGE) {
			longEdge = SHADER_MAX_EDGE;
			shaderCapped = true;
		}
		boolean edgeCapped = false;
		if (edgeCap > 0 && longEdge > edgeCap) {
			longEdge = edgeCap;
			edgeCapped = true;
		}
		boolean clamped = false;
		if (maxTexture > 0 && longEdge > maxTexture) {
			longEdge = maxTexture;
			clamped = true;
		}
		long w;
		long h;
		if (ww >= wh) {
			w = longEdge;
			h = Math.round((double) longEdge * wh / ww);
		} else {
			h = longEdge;
			w = Math.round((double) longEdge * ww / wh);
		}
		return new Plan((int) Math.max(1, w), (int) Math.max(1, h), clamped, shaderCapped, edgeCapped);
	}

	/** Scales a width/height pair down so neither edge is above {@code max}, keeping the aspect ratio ({@code max} 0 or less: unchanged). */
	public static int[] fit(int width, int height, int max) {
		if (max <= 0 || (width <= max && height <= max)) {
			return new int[] {width, height};
		}
		double scale = (double) max / Math.max(width, height);
		return new int[] {(int) Math.max(1, Math.min(max, Math.round(width * scale))), (int) Math.max(1, Math.min(max, Math.round(height * scale)))};
	}

	/** Thrown by a backend when the enlarged framebuffer could not be made (out of memory, incomplete framebuffer, GL error). */
	public static final class AllocationException extends RuntimeException {
		private static final long serialVersionUID = 1L;

		public AllocationException(String message, Throwable cause) {
			super(message, cause);
		}
	}

	public enum State { IDLE, REQUESTED, CAPTURING, SAVING }

	/** One capture at a time: IDLE, REQUESTED (key pressed), CAPTURING (the frame is rendering), SAVING (PNG being written), IDLE. */
	public static final class Controller {
		private State state = State.IDLE;
		private long savingSince;
		private long requestedSince;
		/** False after a press until the key is let go: a held key (auto-repeat) is one press. */
		private boolean armed = true;
		private boolean wasDown;

		public State state() {
			return state;
		}

		public boolean busy() {
			return state != State.IDLE;
		}

		/** Feeds the key state once per tick; true when it just went down and a capture should be requested. */
		public boolean edge(boolean down) {
			boolean pressed = down && !wasDown;
			wasDown = down;
			if (!down) {
				armed = true;
			}
			if (pressed && armed) {
				armed = false;
				return true;
			}
			return false;
		}

		/** IDLE → REQUESTED. Ignored (false) while another capture runs, outside a world, with a screen open or where unsupported. */
		public boolean request(boolean inWorld, boolean screenOpen, boolean supported) {
			return request(inWorld, screenOpen, supported, System.nanoTime());
		}

		/** {@link #request(boolean, boolean, boolean)} noting the time, so {@link #poll} can drop a request nobody picks up. */
		public boolean request(boolean inWorld, boolean screenOpen, boolean supported, long nowNanos) {
			if (state != State.IDLE || !inWorld || screenOpen || !supported) {
				return false;
			}
			state = State.REQUESTED;
			requestedSince = nowNanos;
			return true;
		}

		/** REQUESTED → CAPTURING, at the start of the next frame. */
		public boolean begin() {
			if (state != State.REQUESTED) {
				return false;
			}
			state = State.CAPTURING;
			return true;
		}

		/** CAPTURING → SAVING: the frame was rendered and its pixels handed to the writer. */
		public boolean captured(long nowNanos) {
			if (state != State.CAPTURING) {
				return false;
			}
			state = State.SAVING;
			savingSince = nowNanos;
			return true;
		}

		/** SAVING → IDLE: the file was written (or the writer reported that it couldn't). */
		public boolean saved() {
			if (state != State.SAVING) {
				return false;
			}
			state = State.IDLE;
			return true;
		}

		/** Back to IDLE from anywhere: the failure path, after the backend restored the game's state. */
		public void fail() {
			state = State.IDLE;
		}

		/** True when a request or a save never reported back for too long and the state was reset. */
		public boolean poll(long nowNanos) {
			if ((state == State.SAVING && nowNanos - savingSince > SAVING_TIMEOUT_NANOS)
					|| (state == State.REQUESTED && nowNanos - requestedSince > REQUESTED_TIMEOUT_NANOS)) {
				state = State.IDLE;
				return true;
			}
			return false;
		}
	}

	/** What one Minecraft version provides. All methods run on the render thread. */
	public interface Backend {
		/** The graphics card's largest texture (GL_MAX_TEXTURE_SIZE, also bounding renderbuffers and viewports in practice), or 0 if unknown. */
		int maxTextureSize();

		int windowWidth();

		int windowHeight();

		/** A cap on the picture's longest edge that only this version has (0: none); the player is told when it applies. */
		default int edgeCap() {
			return 0;
		}

		/** A shader pipeline (Iris, Oculus, OptiFine) manages the render targets. */
		boolean shaderPackActive();

		/** Still in a world with no screen open: the frame can be taken. */
		boolean ready();

		/**
		 * Enlarges the main framebuffer (and viewport, projection, GUI scale) to {@code width} x {@code height}, runs
		 * {@code renderFrame} once (the game's own frame, nested), reads the pixels back and hands them to the writer,
		 * which saves them off the render thread and then calls {@link HiresScreenshot#saved()} on the client thread.
		 * Whatever happens, the framebuffer size, viewport, GUI scale and HUD state are put back before it returns.
		 * Throws {@link AllocationException} when the enlarged framebuffer could not be made.
		 */
		void capture(int width, int height, boolean hideHud, Runnable renderFrame) throws Exception;

		/** A client-side chat line. */
		void chat(String message);
	}

	private static final Controller CONTROLLER = new Controller();
	private static volatile Backend backend;

	/** Set by a version when it can take high-res screenshots; null (the default) where it can't. */
	public static void backend(Backend value) {
		backend = value;
	}

	public static boolean supported() {
		return backend != null;
	}

	public static State state() {
		return CONTROLLER.state();
	}

	/** True from the start of the extra frame until it is over: the frame hook must not start another. */
	public static boolean capturing() {
		return CONTROLLER.state() == State.CAPTURING;
	}

	/** Once per client tick: reads the key and requests a capture for the next frame. */
	public static void tick(Platform platform, ClientConfig config, boolean screenOpen) {
		CONTROLLER.poll(System.nanoTime());
		String key = config.hiresScreenshotKey;
		boolean down = key != null && !UNBOUND.equals(key) && !screenOpen && platform.isKeyDown(key);
		if (CONTROLLER.edge(down)) {
			request(platform.inWorld(), screenOpen);
		}
	}

	/** Asks for a capture on the next frame; false when one is running, outside a world, with a screen open or unsupported. */
	static boolean request(boolean inWorld, boolean screenOpen) {
		return CONTROLLER.request(inWorld, screenOpen, backend != null, System.nanoTime());
	}

	/** At the start of each frame: takes the requested capture, if any, as an extra frame before the normal one. */
	public static void frame(Runnable renderFrame) {
		Backend b = backend;
		if (b == null || CONTROLLER.state() != State.REQUESTED || !CONTROLLER.begin()) {
			return;
		}
		ClientConfig config = ArcticClient.config();
		Resolution resolution = config == null ? Resolution.DEFAULT : Resolution.parse(config.hiresScreenshotResolution);
		boolean hideHud = config != null && config.hiresScreenshotHideHud;
		try {
			if (!b.ready()) {
				CONTROLLER.fail();
				return;
			}
			Plan plan = plan(resolution, b.windowWidth(), b.windowHeight(),
					b.maxTextureSize(), b.shaderPackActive(), b.edgeCap());
			if (plan.shaderCapped) {
				b.chat(Lang.t("platform.hires_shader_capped", plan.width, plan.height));
			}
			if (plan.edgeCapped) {
				b.chat(Lang.t("platform.hires_legacy_capped", plan.width, plan.height));
			}
			b.capture(plan.width, plan.height, hideHud, renderFrame);
			// The backend restored the game's state; the writer reports back with saved().
			if (!CONTROLLER.captured(System.nanoTime())) {
				CONTROLLER.fail();
			}
		} catch (AllocationException | OutOfMemoryError e) {
			fail(b, e, Lang.t(heap(e) ? "platform.hires_heap" : "platform.hires_memory"));
		} catch (Throwable e) {
			fail(b, e, Lang.t("platform.hires_failed"));
		}
	}

	/** The saved file was reported (called on the client thread by the backend). */
	public static void saved() {
		CONTROLLER.saved();
	}

	/** The game's own memory ran out (a Java heap or native buffer), as opposed to the graphics card's. */
	private static boolean heap(Throwable error) {
		for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
			if (t instanceof OutOfMemoryError) {
				return true;
			}
		}
		return false;
	}

	private static void fail(Backend b, Throwable error, String message) {
		CONTROLLER.fail();
		error.printStackTrace();
		try {
			b.chat(message);
		} catch (Throwable ignored) {
			// The chat may be gone (left the world mid-capture).
		}
	}
}
