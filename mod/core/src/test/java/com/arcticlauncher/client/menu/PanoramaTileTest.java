package com.arcticlauncher.client.menu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.hud.Hud;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The Panorama card in the Mods menu: only where the game has the capture key, and it says which key. */
class PanoramaTileTest {
	private static Optional<Mod> panorama() {
		return ModCatalog.all().stream().filter(m -> m.id.equals("panorama")).findFirst();
	}

	private static Field field(String name) throws Exception {
		Field field = ArcticClient.class.getDeclaredField(name);
		field.setAccessible(true);
		return field;
	}

	private static void with(String key, Runnable check) throws Exception {
		Field platform = field("platform"), config = field("config"), hud = field("hud");
		Object previousPlatform = platform.get(null), previousConfig = config.get(null), previousHud = hud.get(null);
		try {
			ClientConfig c = new ClientConfig();
			config.set(null, c);
			platform.set(null, Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class},
					(proxy, method, args) -> {
						switch (method.getName()) {
							case "hasFeatures":
								return true;
							case "panoramaKeyBinding":
								return key;
							case "keyLabel":
								return "P";
							default:
								return method.getReturnType() == boolean.class ? false : null;
						}
					}));
			hud.set(null, new Hud(c));
			check.run();
		} finally {
			platform.set(null, previousPlatform);
			config.set(null, previousConfig);
			hud.set(null, previousHud);
		}
	}

	@Test
	void theCardShowsTheBoundKeyAndIsFoundBySearch() throws Exception {
		with("key.keyboard.p", () -> {
			Mod m = panorama().orElseThrow(AssertionError::new);
			assertEquals(Lang.t("mods.panorama_press_key", "P"), m.description);
			assertTrue(m.hasSettings());
			assertFalse(m.hasSwitch(), "capturing has no on/off switch");
			assertEquals(Mod.Category.TOOLS, m.category);
			assertTrue(m.matches("panorama"));
			assertTrue(m.matches("360"));
		});
	}

	@Test
	void anUnboundKeyAsksForOne() throws Exception {
		with("key.keyboard.unknown", () -> assertEquals(Lang.t("mods.panorama_set_a_key"), panorama().orElseThrow(AssertionError::new).description));
	}

	@Test
	void versionsWithoutTheKeyHaveNoCard() throws Exception {
		with(null, () -> assertFalse(panorama().isPresent()));
	}
}
