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
import com.arcticlauncher.client.hud.Hud;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import org.junit.jupiter.api.Test;

/** Boat look is a card of its own in the Mods list (not hidden in Freelook's settings), off by default. */
class BoatLookCardTest {
	private static Mod card(boolean freelook, boolean boatLook, ClientConfig c) {
		Platform p = (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class},
				(proxy, method, args) -> {
					if (method.getReturnType() != boolean.class) return null;
					if (method.getName().equals("freelookWorks")) return freelook;
					if (method.getName().equals("boatLookWorks")) return boatLook;
					return true;
				});
		try {
			field("platform").set(null, p);
			field("config").set(null, c);
			field("hud").set(null, new Hud(c));
		} catch (ReflectiveOperationException e) {
			throw new AssertionError(e);
		}
		return ModCatalog.all().stream().filter(m -> m.id.equals("boatlook")).findFirst().orElse(null);
	}

	@Test
	void listedWithASwitchWhereItWorksAndExplainedOn189() throws Exception {
		Field platform = field("platform"), config = field("config"), hud = field("hud");
		Object oldP = platform.get(null), oldC = config.get(null), oldH = hud.get(null);
		String oldLanguage = Lang.code();
		try {
			Lang.init(null, "en");
			// 1.9 to 26.3 (and 1.14+ Fabric): a card with its own switch, off by default.
			ClientConfig c = new ClientConfig();
			Mod m = card(true, true, c);
			assertNotNull(m, "Boat look card missing");
			assertEquals(Mod.Category.MOVEMENT, m.category);
			assertTrue(m.hasSwitch());
			assertFalse(m.on());
			c.boatFreeLook = true;
			assertTrue(m.on());
			assertTrue((m.name + " " + m.keywords).toLowerCase().contains("boat"));

			// 1.8.9: listed, but without a switch (vanilla already turns all the way round there).
			Mod old = card(true, false, new ClientConfig());
			assertNotNull(old, "Boat look card missing on 1.8.9");
			assertFalse(old.hasSwitch());
			assertNotNull(old.settings);

			// No camera hook at all (1.13.2): gone with Freelook.
			assertNull(card(false, false, new ClientConfig()));
		} finally {
			platform.set(null, oldP);
			config.set(null, oldC);
			hud.set(null, oldH);
			Lang.init((Platform) oldP, oldLanguage);
		}
	}

	private static Field field(String name) throws ReflectiveOperationException {
		Field f = ArcticClient.class.getDeclaredField(name);
		f.setAccessible(true);
		return f;
	}
}
