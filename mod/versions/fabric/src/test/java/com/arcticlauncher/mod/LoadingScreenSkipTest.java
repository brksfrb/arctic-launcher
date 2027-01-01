package com.arcticlauncher.mod;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LoadingScreenSkipTest {
	private static final String LOADING = "com.arcticlauncher.mod.mixin.LoadingOverlayMixin";
	private static final String FADE = "com.arcticlauncher.mod.mixin.LoadingFadeMixin";

	@Test
	void stepsAsideForEveryOtherLoadingScreenMod() {
		for (String id : new String[] {"dark-loading-screen", "fancymenu", "drippyloadingscreen", "22mod", "mod22", "bhmenu", "custom-splash-screen", "rrls"}) {
			assertTrue(GlassRenderMixinPlugin.skipsLoadingScreen(LOADING, id::equals), id);
			assertTrue(GlassRenderMixinPlugin.skipsLoadingScreen(FADE, id::equals), id);
		}
		assertFalse(GlassRenderMixinPlugin.skipsLoadingScreen(LOADING, id -> false));
		assertFalse(GlassRenderMixinPlugin.skipsLoadingScreen(FADE, id -> false));
		assertFalse(GlassRenderMixinPlugin.skipsLoadingScreen("com.arcticlauncher.mod.mixin.GlassRenderMixin", id -> true));
	}
}
