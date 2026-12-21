package com.arcticlauncher.client;

import com.arcticlauncher.client.config.ClientConfig;
import java.lang.reflect.Method;

/**
 * Smooth Skies' arithmetic and switches, shared by every version module. The hooks only ask this class what to do and
 * pass the numbers the game is about to use; every method returns the game's own value when the mod (or the one
 * sub-setting) is off, when a shader pack owns the sky, or when an input is not a plain finite number, so a target
 * that changes between versions falls back to vanilla instead of breaking the picture.
 */
public final class SmoothSkies {
	/**
	 * How far the sky pass must reach: the sky disc is 512 blocks wide on 26.x, and about 540 on 1.8 to 1.12 (the
	 * 384-block corners of its grid). The far plane never drops below this, whatever the render distance.
	 */
	public static final float SKY_REACH = 576f;
	/** The void darkens this many blocks above the lowest block of the world (vanilla: at sea level). */
	public static final int VOID_MARGIN = 4;
	/** Terrain fog ends below this are left alone: the ramp is already long relative to the view. */
	public static final float FOG_FROM = 128f;
	/** From this fog end up the ramp is fully widened. */
	public static final float FOG_TO = 512f;
	/** At full widening the fog starts at this share of where it ends (vanilla: 0.75 on 1.8 to 1.12, up to 0.9+ later). */
	public static final float FOG_MIN_START_RATIO = 0.5f;

	private static volatile boolean shadersChecked;
	private static volatile Method shaderProbe;
	private static volatile Object shaderApi;
	/** Test hook: forces "a shader pack is in use". */
	static volatile boolean forceShaders;

	private SmoothSkies() {}

	/** The master switch, and no shader pack taking over the sky. */
	public static boolean on(ClientConfig c) {
		return c != null && c.smoothSkies && !shadersActive();
	}

	public static boolean fixClipping(ClientConfig c) {
		return on(c) && c.skyFixClipping;
	}

	public static boolean lowerVoid(ClientConfig c) {
		return on(c) && c.skyLowerVoid;
	}

	public static boolean smoothFog(ClientConfig c) {
		return on(c) && c.skySmoothFog;
	}

	public static boolean clearSkies(ClientConfig c) {
		return on(c) && c.skyClear;
	}

	public static boolean removeInVoid(ClientConfig c) {
		return on(c) && c.skyRemoveInVoid;
	}

	/** Shortcuts that read the live config (the hooks call these). */
	public static boolean fixClipping() { return fixClipping(ArcticClient.config()); }
	public static boolean lowerVoid() { return lowerVoid(ArcticClient.config()); }
	public static boolean smoothFog() { return smoothFog(ArcticClient.config()); }
	public static boolean clearSkies() { return clearSkies(ArcticClient.config()); }
	public static boolean removeInVoid() { return removeInVoid(ArcticClient.config()); }

	/** The projection far plane: the game's, but never short of {@link #SKY_REACH} so the sky disc is not cut off. */
	public static float farPlane(float vanillaFar, ClientConfig c) {
		if (!fixClipping(c) || Float.isNaN(vanillaFar)) {
			return vanillaFar;
		}
		return Math.max(vanillaFar, SKY_REACH);
	}

	public static float farPlane(float vanillaFar) {
		return farPlane(vanillaFar, ArcticClient.config());
	}

	/**
	 * The height under which the camera sees the dark void disc. Vanilla uses the horizon (sea level, 0 in flat worlds);
	 * this brings it down to just above the world's lowest block, never above the vanilla one.
	 */
	public static double voidHorizon(double vanillaHorizon, int minY, ClientConfig c) {
		if (!lowerVoid(c) || Double.isNaN(vanillaHorizon)) {
			return vanillaHorizon;
		}
		return Math.min(vanillaHorizon, (double) minY + VOID_MARGIN);
	}

	public static double voidHorizon(double vanillaHorizon, int minY) {
		return voidHorizon(vanillaHorizon, minY, ArcticClient.config());
	}

	/** Whether to skip the sky for a camera at {@code cameraY}: Remove Sky in the Void, below the world's lowest block. */
	public static boolean hideSky(double cameraY, int minY, ClientConfig c) {
		return removeInVoid(c) && !Double.isNaN(cameraY) && cameraY < minY;
	}

	public static boolean hideSky(double cameraY, int minY) {
		return hideSky(cameraY, minY, ArcticClient.config());
	}

	/**
	 * Where the terrain fog starts, given where it ends. A ramp that is a fixed few blocks (or a fixed share) of a very
	 * long view is a hard edge at the horizon; the start moves in with the view up to
	 * {@link #FOG_MIN_START_RATIO} of the end. Never moves the start out, and only for a usable pair (0 &lt; start &lt;
	 * end): the game's other fogs (water, lava, blindness, the Nether) already start close and stay as they are.
	 */
	public static float fogStart(float start, float end, ClientConfig c) {
		if (!smoothFog(c) || !(start > 0f) || !(end > start) || Float.isInfinite(end) || end >= Fog.MAX_DISTANCE) {
			return start;
		}
		return Math.min(start, end * startRatio(end));
	}

	public static float fogStart(float start, float end) {
		return fogStart(start, end, ArcticClient.config());
	}

	/** Start/end ratio for a fog end: 1 up to {@link #FOG_FROM}, falling linearly to {@link #FOG_MIN_START_RATIO} at {@link #FOG_TO}. */
	public static float startRatio(float end) {
		float t = Math.max(0f, Math.min(1f, (end - FOG_FROM) / (FOG_TO - FOG_FROM)));
		return 1f - (1f - FOG_MIN_START_RATIO) * t;
	}

	/**
	 * Sky fog end with Clear Skies: the sky's own fog is pushed out of sight ({@link Fog#NO_FOG_FACTOR} times), so the
	 * sky keeps its one color to the horizon. Unchanged when off or when the distance is not a plain finite one.
	 */
	public static float skyFogEnd(float vanillaEnd, ClientConfig c) {
		if (!clearSkies(c) || !(vanillaEnd > 0f) || !Float.isFinite(vanillaEnd) || vanillaEnd >= Fog.MAX_DISTANCE) {
			return vanillaEnd;
		}
		return Math.min(vanillaEnd * Fog.NO_FOG_FACTOR, Fog.MAX_DISTANCE);
	}

	public static float skyFogEnd(float vanillaEnd) {
		return skyFogEnd(vanillaEnd, ArcticClient.config());
	}

	/**
	 * Whether a fog setup is the plain sky's fog, and so the only one Clear Skies may push out of sight. The sky is
	 * identified explicitly, never by a start of 0: lava with Fire Resistance, powder snow, blindness and darkness also
	 * start at 0 (and end a few blocks out). The game's sky fog is the one that starts at 0 and ends exactly at the view
	 * distance, in the sky pass; every special fog ends far short of it. Any other combination is not sky fog.
	 */
	public static boolean isPlainSkyFog(boolean skyPass, float start, float end, float viewDistance) {
		return skyPass && start == 0f && end == viewDistance && viewDistance > 0f && Float.isFinite(viewDistance);
	}

	/** Whether Iris has a shader pack loaded (it then draws the sky itself). Never throws; false when Iris is absent. */
	public static boolean shadersActive() {
		if (forceShaders) {
			return true;
		}
		if (!shadersChecked) {
			synchronized (SmoothSkies.class) {
				if (!shadersChecked) {
					try {
						Class<?> api = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
						shaderApi = api.getMethod("getInstance").invoke(null);
						shaderProbe = api.getMethod("isShaderPackInUse");
					} catch (Throwable absent) {
						shaderProbe = null;
					}
					shadersChecked = true;
				}
			}
		}
		Method probe = shaderProbe;
		if (probe == null) {
			return false;
		}
		try {
			return Boolean.TRUE.equals(probe.invoke(shaderApi));
		} catch (Throwable broken) {
			return false;
		}
	}
}
