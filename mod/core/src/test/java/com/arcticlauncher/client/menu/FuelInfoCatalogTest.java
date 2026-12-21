package com.arcticlauncher.client.menu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.FuelInfo;
import com.arcticlauncher.client.hud.Hud;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import org.junit.jupiter.api.Test;

class FuelInfoCatalogTest {
	@Test
	void bothSwitchesStartOnAndSurviveARestart() throws Exception {
		ClientConfig fresh = new ClientConfig();
		assertTrue(fresh.fuelInfo);
		assertTrue(fresh.fuelInfoTooltip);
		File dir = Files.createTempDirectory("fuelinfo").toFile();
		try {
			ClientConfig c = ClientConfig.load(dir);
			c.fuelInfoTooltip = false;
			assertNull(c.save());
			ClientConfig again = ClientConfig.load(dir);
			assertTrue(again.fuelInfo);
			assertFalse(again.fuelInfoTooltip);
			again.fuelInfo = false;
			assertNull(again.save());
			assertFalse(ClientConfig.load(dir).fuelInfo);
		} finally {
			for (File f : dir.listFiles()) {
				f.delete();
			}
			dir.delete();
		}
	}

	@Test
	void theModIsListedWithItsSwitchAndItsOneSetting() throws Exception {
		Lang.init(null, "en");
		Field platform = field("platform"), config = field("config"), hud = field("hud");
		Object previousPlatform = platform.get(null), previousConfig = config.get(null), previousHud = hud.get(null);
		try {
			ClientConfig c = new ClientConfig();
			config.set(null, c);
			platform.set(null, Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class},
					(proxy, method, args) -> method.getName().equals("hasFeatures") ? Boolean.TRUE
							: method.getReturnType() == boolean.class ? Boolean.FALSE : null));
			hud.set(null, new Hud(c));
			Mod mod = null;
			for (Mod m : ModCatalog.all()) {
				if (m.id.equals("fuelinfo")) {
					mod = m;
				}
			}
			assertNotNull(mod, "Fuel Info is in the catalog");
			assertEquals("Fuel Info", mod.name);
			assertTrue(mod.hasSwitch());
			assertTrue(mod.on(), "on by default");
			assertTrue(mod.hasSettings());
			assertTrue(mod.inlineSettings);
			assertTrue(FuelInfoCatalogTest.class.getResource("/assets/arctic/icons/" + mod.icon + ".png") != null);
			c.fuelInfo = false;
			assertFalse(mod.on());
			assertFalse(FuelInfo.active());
			assertFalse(FuelInfo.tooltipActive());
			c.fuelInfo = true;
			assertTrue(FuelInfo.active());
			assertTrue(FuelInfo.tooltipActive());
			// the sub-setting switches only the tooltip
			c.fuelInfoTooltip = false;
			assertTrue(FuelInfo.active());
			assertFalse(FuelInfo.tooltipActive());
			assertNull(FuelInfo.itemLine(1600));
		} finally {
			platform.set(null, previousPlatform);
			config.set(null, previousConfig);
			hud.set(null, previousHud);
		}
	}

	private static Field field(String name) throws Exception {
		Field field = ArcticClient.class.getDeclaredField(name);
		field.setAccessible(true);
		return field;
	}
}
