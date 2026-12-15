package com.arcticlauncher.client.hud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.config.CrosshairConfig;
import com.arcticlauncher.client.gfx.Gfx;
import java.lang.reflect.Proxy;
import org.junit.jupiter.api.Test;

class CrosshairTest {
	@Test
	void noteReadoutClearsCooldownBarAndCustomCrosshairs() {
		CrosshairConfig c = new CrosshairConfig();
		assertEquals(9 + 4, Crosshair.bottomExtent(c));
		c.enabled = true;
		c.style = "image";
		assertTrue(Crosshair.bottomExtent(c) >= 16);

		int[] bottom = {0};
		Gfx g = (Gfx) Proxy.newProxyInstance(Gfx.class.getClassLoader(), new Class<?>[] {Gfx.class},
				(proxy, method, args) -> {
					if (method.getName().equals("fill")) bottom[0] = Math.max(bottom[0], (int) args[3]);
					return null;
				});
		c.gap = 8;
		c.size = 12;
		c.thickness = 4;
		for (String style : new String[] {"cross", "cross-dot", "dot", "circle"}) {
			c.style = style;
			bottom[0] = 0;
			Crosshair.render(g, c, 0, 0);
			assertTrue(bottom[0] > 0 && bottom[0] <= Crosshair.bottomExtent(c), style);
		}
	}
}
