package com.arcticlauncher.legacy;
//#if MC >= 1.8
import net.minecraft.client.texture.Sprite;

/** Ordinary atlas sprite; a subclass also works with Forge's older Mixin runtime. */
public final class LegacyGlassSprite extends Sprite {
	public LegacyGlassSprite(String name) { super(name); }
}
//#endif
