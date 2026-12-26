package com.arcticlauncher.mod;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Compatibility with the 3D Skin Layers mod (dev.tr7zw.skinlayers):
 * 3D Skin Layers caches 3D voxel meshes on the player entity the first time it renders them.
 * Because Arctic downloads custom skins asynchronously, the mod can cache meshes from the
 * vanilla fallback skin before Arctic's texture is ready. Calling {@link #invalidate(Object)}
 * when a player's effective skin changes clears those cached meshes so 3D Skin Layers rebuilds
 * them from Arctic's skin texture on the next frame.
 */
public final class SkinLayersCompat {
	private static volatile boolean initialized;
	private static Class<?> settingsIface;
	private static Method[] resetMethods = new Method[0];
	private static Method clearSkinMethod;

	private SkinLayersCompat() {}

	private static void init() {
		if (initialized) {
			return;
		}
		initialized = true;
		String[] candidates = {
			"dev.tr7zw.skinlayers.accessor.PlayerSettings", // i18n-ignore
			"dev.tr7zw.skinlayers.api.PlayerSettings" // i18n-ignore
		};
		for (String name : candidates) {
			try {
				Class<?> iface = Class.forName(name, false, SkinLayersCompat.class.getClassLoader());
				List<Method> setters = new ArrayList<Method>();
				for (Method m : iface.getMethods()) {
					String mn = m.getName();
					if (m.getParameterCount() == 0 && "clearSkin".equals(mn)) { // i18n-ignore
						clearSkinMethod = m;
					} else if (m.getParameterCount() == 1 && mn.startsWith("set") && mn.endsWith("Mesh")) { // i18n-ignore
						setters.add(m);
					}
				}
				settingsIface = iface;
				resetMethods = setters.toArray(new Method[0]);
				return;
			} catch (Throwable ignored) {
			}
		}
	}

	public static void invalidate(Object player) {
		if (player == null) {
			return;
		}
		init();
		Class<?> iface = settingsIface;
		if (iface == null || !iface.isInstance(player)) {
			return;
		}
		try {
			if (clearSkinMethod != null) {
				clearSkinMethod.invoke(player);
			}
			for (Method m : resetMethods) {
				m.invoke(player, new Object[] {null});
			}
		} catch (Throwable ignored) {
		}
	}
}
