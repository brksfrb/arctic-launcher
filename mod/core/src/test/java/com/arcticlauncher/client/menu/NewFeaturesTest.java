package com.arcticlauncher.client.menu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class NewFeaturesTest {
	private static final String V = NewFeatures.LATEST_RELEASE;

	@Test
	void latestReleaseFeaturesAreNew() {
		assertTrue(NewFeatures.isLatest(V));
		assertFalse(NewFeatures.isLatest("0.6.17"));
		assertFalse(NewFeatures.isLatest(null));
		assertEquals(V, NewFeatures.addedIn("boatrotation"));
		assertNull(NewFeatures.addedIn("zoom"));
		assertNull(NewFeatures.addedIn("nonexistent"));
	}

	@Test
	void onlyFeaturesAbsentFromTheLastPublicReleaseAreNew() {
		for (String id : new String[] {"boatrotation"}) {
			assertEquals(V, NewFeatures.addedIn(id), id);
		}
		// Reworked or moved features existed in 0.6.17: no tag, no dot.
		for (String id : new String[] {"autotext", "combatfx", "durability", "freelook", "friends", "proxy", "motionblur", "zoom"}) {
			assertFalse(NewFeatures.isLatest(NewFeatures.addedIn(id)), id);
		}
	}

	@Test
	void newEntryIsHiddenWhenNoFeatureIsNew() {
		assertFalse(NewFeatures.anyNew(new ArrayList<String>()));
		assertFalse(NewFeatures.anyNew(java.util.Arrays.asList((String) null, "0.6.17")));
		assertTrue(NewFeatures.anyNew(java.util.Arrays.asList((String) null, V)));
	}

	@Test
	void oldConfigWithSeenModsStillLoads() {
		com.arcticlauncher.client.config.ClientConfig c = new com.google.gson.Gson().fromJson(
				"{\"seenMods\":[\"combatfx\"],\"seenNew\":[\"x@0.7.0\"]}", com.arcticlauncher.client.config.ClientConfig.class);
		assertTrue(c.seenNew.contains("x@0.7.0"));
	}

	@Test
	void hudWidgetsUseTheirWidgetId() {
		assertEquals(NewFeatures.addedIn("lows"), NewFeatures.addedIn("hud.lows"));
	}

	@Test
	void featureDotClearsOncePerVersion() {
		List<String> seen = new ArrayList<String>();
		assertTrue(NewFeatures.featureDot(V, "boatrotation", seen));
		assertTrue(NewFeatures.markFeature(V, "boatrotation", seen));
		assertFalse(NewFeatures.featureDot(V, "boatrotation", seen));
		assertFalse(NewFeatures.markFeature(V, "boatrotation", seen));
		assertTrue(NewFeatures.featureDot(V, "other", seen));
		// Another release shows it again.
		assertFalse(NewFeatures.featureDot("0.6.17", "boatrotation", seen));
		assertTrue(seen.contains("boatrotation@" + V));
	}

	@Test
	void oldFeaturesNeverShowADot() {
		assertFalse(NewFeatures.featureDot(null, "zoom", new ArrayList<String>()));
		assertFalse(NewFeatures.featureDot("0.6.0", "zoom", null));
	}

	@Test
	void categoryDotClearsOnceAndNullIsSafe() {
		List<String> seen = new ArrayList<String>();
		assertTrue(NewFeatures.categoryDot(null));
		assertTrue(NewFeatures.categoryDot(seen));
		assertTrue(NewFeatures.markCategory(seen));
		assertFalse(NewFeatures.categoryDot(seen));
		assertFalse(NewFeatures.markCategory(seen));
		// A seen state saved for an older release does not clear this one.
		List<String> old = new ArrayList<String>();
		old.add(NewFeatures.categoryKey("0.6.17"));
		assertTrue(NewFeatures.categoryDot(old));
	}

	@Test
	void seenStateSurvivesTheConfigFile() {
		Gson gson = new Gson();
		com.arcticlauncher.client.config.ClientConfig c = new com.arcticlauncher.client.config.ClientConfig();
		NewFeatures.markFeature(V, "boatrotation", c.seenNew);
		NewFeatures.markCategory(c.seenNew);
		com.arcticlauncher.client.config.ClientConfig back = gson.fromJson(gson.toJson(c), com.arcticlauncher.client.config.ClientConfig.class);
		assertFalse(NewFeatures.featureDot(V, "boatrotation", back.seenNew));
		assertFalse(NewFeatures.categoryDot(back.seenNew));
		// An old config without the key falls back to the default: every dot shows.
		com.arcticlauncher.client.config.ClientConfig old = gson.fromJson("{}", com.arcticlauncher.client.config.ClientConfig.class);
		assertTrue(NewFeatures.categoryDot(old.seenNew));
	}
}
