package com.arcticlauncher.mod;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LoadingScreenSkipTest {
	private static final String LOADING = "com.arcticlauncher.mod.mixin.LoadingOverlayMixin";

	@Test
	void stepsAsideForEveryOtherLoadingScreenMod() {
		for (String id : new String[] {"dark-loading-screen", "fancymenu", "drippyloadingscreen", "22mod", "mod22", "bhmenu", "custom-splash-screen"}) {
			assertTrue(GlassRenderMixinPlugin.skipsLoadingScreen(LOADING, id::equals), id);
		}
		assertFalse(GlassRenderMixinPlugin.skipsLoadingScreen(LOADING, "rrls"::equals));
		assertFalse(GlassRenderMixinPlugin.skipsLoadingScreen(LOADING, id -> false));
		assertFalse(GlassRenderMixinPlugin.skipsLoadingScreen("com.arcticlauncher.mod.mixin.LoadingFadeMixin", id -> true));
	}
}
