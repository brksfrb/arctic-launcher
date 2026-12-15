package com.arcticlauncher.client.menu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.CapsLock.Context;
import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.MenuKey;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.hud.Hud;
import com.arcticlauncher.client.ui.KeyButton;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** "/" with Right Shift focuses the mods menu's search; Esc and the menu key must still close it in one press. */
class ModsScreenKeysTest {
	private final List<String> calls = new ArrayList<String>();
	private Object previousPlatform;
	private Object previousConfig;
	private Object previousHud;

	@BeforeEach
	void setUp() throws Exception {
		previousPlatform = field("platform").get(null);
		previousConfig = field("config").get(null);
		previousHud = field("hud").get(null);
		ClientConfig c = new ClientConfig();
		field("platform").set(null, Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class},
				(proxy, method, args) -> {
					calls.add(method.getName());
					if ("keyName".equals(method.getName())) {
						return MenuKey.DEFAULT;
					}
					Class<?> t = method.getReturnType();
					if (t == boolean.class) {
						return "hasFeatures".equals(method.getName());
					}
					if (t == int.class) {
						return 0;
					}
					if (t == float.class) {
						return 0f;
					}
					if (t == double.class) {
						return 0d;
					}
					if (t == long.class) {
						return 0L;
					}
					return null;
				}));
		field("config").set(null, c);
		field("hud").set(null, new Hud(c));
		MenuKey.set(MenuKey.DEFAULT);
	}

	@AfterEach
	void tearDown() throws Exception {
		MenuKey.set(MenuKey.DEFAULT);
		field("platform").set(null, previousPlatform);
		field("config").set(null, previousConfig);
		field("hud").set(null, previousHud);
	}

	private ModsScreen searching() {
		ModsScreen s = new ModsScreen();
		s.init(854, 480);
		assertTrue(s.charTyped('/'), "a typed '/' goes to the search");
		calls.clear();
		return s;
	}

	@Test
	void escapeClosesTheMenuInOnePressAfterSlash() {
		ModsScreen s = searching();
		assertTrue(s.keyPressed(Keys.ESCAPE, 0));
		assertEquals(1, count("closePage"), calls.toString());
	}

	@Test
	void rightShiftIsIgnoredWhileTheSearchHasTheKeyboard() {
		ModsScreen s = searching();
		assertTrue(s.keyPressed(Keys.MENU, 0), "swallowed, not passed on");
		assertEquals(0, count("closePage"), calls.toString());
		assertTrue(s.keyPressed(Keys.ESCAPE, 0));
		assertEquals(1, count("closePage"), calls.toString());
	}

	@Test
	void tabPageGivesTheMenuKeyToAListeningKeyButton() {
		String[] binding = {KeyButton.UNBOUND};
		KeyButton button = new KeyButton(new KeyButton.Binding() {
			@Override public String get() { return binding[0]; }
			@Override public void set(String key) { binding[0] = key; }
		});
		TabPage page = new TabPage(new MenuTab() {
			@Override public String title() { return "Test"; }
			@Override public String hint() { return ""; }
			@Override public void build(Host host, int x, int top, int w, int bottom) {
				host.add(button);
				host.listenKeys(button);
			}
		});
		page.init(854, 480);
		assertTrue(button.click(0, 0, Keys.MOUSE_LEFT));
		assertTrue(button.listening());
		assertEquals(Context.REBIND, page.capsLockContext());
		calls.clear();

		assertTrue(page.keyPressed(Keys.MENU, 344));
		assertEquals(MenuKey.DEFAULT, binding[0]);
		assertFalse(button.listening());
		assertEquals(Context.SHORTCUTS, page.capsLockContext());
		assertEquals(0, count("closePage") + count("openPage") + count("openPageOver"));
	}

	private int count(String name) {
		int n = 0;
		for (String c : calls) {
			if (c.equals(name)) {
				n++;
			}
		}
		return n;
	}

	private static Field field(String name) throws Exception {
		Field f = ArcticClient.class.getDeclaredField(name);
		f.setAccessible(true);
		return f;
	}
}
