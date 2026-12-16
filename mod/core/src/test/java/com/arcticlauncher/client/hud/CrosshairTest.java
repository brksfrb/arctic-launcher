package com.arcticlauncher.client.hud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.config.CrosshairConfig;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.hud.Crosshair.Aim;
import com.arcticlauncher.client.share.Shares;
import com.google.gson.JsonObject;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class CrosshairTest {
	private final CrosshairConfig c = new CrosshairConfig();
	private final List<int[]> fills = new ArrayList<>();
	private final Gfx g = (Gfx) Proxy.newProxyInstance(Gfx.class.getClassLoader(), new Class<?>[] {Gfx.class},
			(proxy, method, args) -> {
				if ("fill".equals(method.getName())) {
					fills.add(new int[] {(int) args[0], (int) args[1], (int) args[2], (int) args[3], (int) args[4]});
				}
				return null;
			});

	@Test
	void shareRoundTripAndOlderCodes() throws Exception {
		ClientConfig source = new ClientConfig();
		assertFalse(source.crosshair.dynamic);
		source.crosshair.dynamic = true;
		JsonObject bundle = Shares.bundle(Shares.CROSSHAIR, source);
		ClientConfig target = new ClientConfig();
		Shares.apply(Shares.parse(Shares.toText(bundle)), target);
		assertTrue(target.crosshair.dynamic);
		assertFalse(target.crosshair.enabled);
		JsonObject data = bundle.getAsJsonObject("data").getAsJsonObject("crosshair");
		data.remove("dynamic");
		Shares.apply(bundle, target);
		assertFalse(target.crosshair.dynamic);
		data.addProperty("dynamic", 1);
		assertThrows(Shares.ShareException.class, () -> Shares.apply(bundle, target));
	}

	@Test
	void vanillaKeepsOnlyItsBlockSpriteAndMissPaintsNothing() {
		assertTrue(Aim.HIDDEN.replacesVanilla(c));
		assertTrue(Aim.ENTITY.replacesVanilla(c));
		assertTrue(Aim.ranged(0).replacesVanilla(c));
		assertFalse(Aim.HARVEST.replacesVanilla(c));
		assertFalse(Aim.WRONG_TOOL.replacesVanilla(c));
		Aim.HIDDEN.draw(g, c, 0, 0, 1, true);
		assertTrue(fills.isEmpty());
		assertEquals(0, Aim.HIDDEN.cooldownShift(c));
		c.color = 0xFFFF0000;
		Aim.HARVEST.draw(g, c, 0, 0, 0, false);
		assertTrue(fills.stream().allMatch(r -> r[0] > 8));
		assertTrue(fills.stream().anyMatch(r -> r[4] == 0xFFFFFFFF));
	}

	@Test
	void blockKeepsEachShapeAndAddsOnlyTheMark() {
		c.enabled = true;
		c.outline = false;
		assertTrue(Aim.HARVEST.replacesVanilla(c));
		for (String style : CrosshairConfig.STYLES) {
			c.style = style; // Picture uses its normal missing-file fallback here.
			fills.clear();
			Crosshair.render(g, c, 0, 0);
			int shape = fills.size();
			Aim.HARVEST.draw(g, c, 0, 0, 0, false);
			assertEquals(2 * shape + 5, fills.size());
			for (int i = 0; i < shape; i++) {
				org.junit.jupiter.api.Assertions.assertArrayEquals(fills.get(i), fills.get(shape + i));
			}
			fills.clear();
			Aim.WRONG_TOOL.draw(g, c, 0, 0, 0, false);
			assertEquals(shape + 9, fills.size());
		}
	}

	@Test
	void entityUsesTargetColorAndAvoidsDuplicateCorners() {
		c.enabled = true;
		c.outline = false;
		c.style = "image";
		Aim.ENTITY.draw(g, c, 0, 0, 2, true);
		assertEquals(8, fills.size());
		assertTrue(fills.stream().allMatch(r -> r[4] == c.color));
		fills.clear();
		c.targetColors = true;
		Aim.ENTITY.draw(g, c, 0, 0, 2, true);
		assertTrue(fills.stream().allMatch(r -> r[4] == c.hostileColor));
		fills.clear();
		Aim.ranged(1).draw(g, c, 0, 0, 2, true);
		assertEquals(16 + 5, fills.size());
	}

	@Test
	void armsContractAndLeaveTheCooldownClear() {
		c.enabled = true;
		c.thickness = 4;
		c.size = 12;
		c.gap = 8;
		int last = Integer.MAX_VALUE;
		for (float charge : new float[] {0, 0.5f, 1}) {
			Aim aim = Aim.ranged(charge);
			fills.clear();
			aim.draw(g, c, 0, 0, 0, false);
			int bottom = fills.stream().mapToInt(r -> r[3]).max().getAsInt();
			assertTrue(bottom < last);
			assertTrue(bottom < 9 + aim.cooldownShift(c));
			last = bottom;
		}
	}
}
