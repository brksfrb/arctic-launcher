package com.arcticlauncher.client.hud;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.DistanceCounter;
import org.junit.jupiter.api.Test;

class DistanceWidgetTest {
	@Test
	void liveReadoutWins() {
		ClientConfig c = new ClientConfig();
		String[] live = {"Distance: 3"};
		assertArrayEquals(live, DistanceWidget.linesFor(false, live, c));
		assertArrayEquals(live, DistanceWidget.linesFor(true, live, c));
	}

	@Test
	void editorShowsTheSampleWithoutAPoint() {
		ClientConfig c = new ClientConfig();
		assertArrayEquals(DistanceCounter.sample(c), DistanceWidget.linesFor(true, null, c));
		// Even with the mod off (the editor is where it is placed).
		c.distanceCounter = false;
		assertEquals(3, DistanceWidget.linesFor(true, null, c).length);
	}

	@Test
	void hiddenInGameWithoutAPointUnlessKept() {
		ClientConfig c = new ClientConfig();
		c.distanceCounter = true;
		assertEquals(0, DistanceWidget.linesFor(false, null, c).length);
		c.distanceShowIdle = true;
		assertArrayEquals(new String[] {Lang.t("hud.distance_total") + "--"}, DistanceWidget.linesFor(false, null, c));
		c.distanceCounter = false;
		assertEquals(0, DistanceWidget.linesFor(false, null, c).length);
	}
}
