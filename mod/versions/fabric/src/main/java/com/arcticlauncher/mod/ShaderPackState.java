package com.arcticlauncher.mod;

import java.lang.reflect.Method;

/**
 * Whether Iris is drawing the world with a shader pack right now. A shader pack replaces the sky's programs and
 * render targets, so things the client draws into the sky by itself (Custom Sky) stand down while one is on.
 */
public final class ShaderPackState {
	private static final Object API;
	private static final Method IN_USE;
	private static long checkedAt;
	private static boolean inUse;

	static {
		Object api = null;
		Method method = null;
		for (String name : new String[] {"net.irisshaders.iris.api.v0.IrisApi", "net.coderbot.iris.api.v0.IrisApi"}) {
			try {
				Class<?> type = Class.forName(name, false, ShaderPackState.class.getClassLoader());
				api = type.getMethod("getInstance").invoke(null);
				method = type.getMethod("isShaderPackInUse");
				break;
			} catch (Throwable e) {
				// Another Iris generation, or no Iris at all.
				api = null;
				method = null;
			}
		}
		API = api;
		IN_USE = method;
	}

	private ShaderPackState() {}

	/** Asked every frame; Iris itself is asked a few times a second. */
	public static boolean inUse() {
		if (IN_USE == null) {
			return false;
		}
		long now = System.nanoTime();
		if (now - checkedAt > 250_000_000L || checkedAt == 0L) {
			checkedAt = now;
			try {
				inUse = Boolean.TRUE.equals(IN_USE.invoke(API, (Object[]) null));
			} catch (Throwable e) {
				inUse = false;
			}
		}
		return inUse;
	}
}
