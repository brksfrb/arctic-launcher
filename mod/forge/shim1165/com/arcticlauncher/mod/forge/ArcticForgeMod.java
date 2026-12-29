package com.arcticlauncher.mod.forge;

import net.minecraftforge.fml.common.Mod;

/** Forge 1.16.5 entrypoint: initializes ArcticMod on the client. */
@Mod("arctic")
public final class ArcticForgeMod {
	public ArcticForgeMod() {
		try {
			Class<?> cls = Class.forName("com.arcticlauncher.mod.ArcticMod");
			Object mod = cls.getDeclaredConstructor().newInstance();
			cls.getMethod("onInitializeClient").invoke(mod);
		} catch (Throwable t) {
			System.err.println("[Arctic Forge 1.16.5] init failed: " + t);
			t.printStackTrace();
		}
	}
}
