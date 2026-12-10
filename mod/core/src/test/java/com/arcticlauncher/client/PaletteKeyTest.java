package com.arcticlauncher.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.PaletteKey.Over;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.ui.Page;
import com.arcticlauncher.client.ui.TextField;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The search shortcut (Ctrl+K): which screens allow it, and that typing / choosing a key blocks it. */
class PaletteKeyTest {
	private final List<Object> opened = new ArrayList<Object>();
	private final Set<String> down = new HashSet<String>();
	private Object oldPlatform;
	private Object oldConfig;
	private Object oldHud;
	private ClientConfig config;

	private static Field field(String name) throws Exception {
		Field f = ArcticClient.class.getDeclaredField(name);
		f.setAccessible(true);
		return f;
	}

	@BeforeEach
	void install() throws Exception {
		oldPlatform = field("platform").get(null);
		oldConfig = field("config").get(null);
		oldHud = field("hud").get(null);
		config = new ClientConfig();
		config.commandPalette = true;
		field("config").set(null, config);
		field("platform").set(null, Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class},
				(proxy, method, args) -> {
					switch (method.getName()) {
						case "hasFeatures":
							return true;
						case "isKeyDown":
							return down.contains(args[0]);
						case "openPage":
						case "openPageOver":
							opened.add(args[0]);
							return null;
						default:
							return method.getReturnType() == boolean.class ? Boolean.FALSE : null;
					}
				}));
		field("hud").set(null, new com.arcticlauncher.client.hud.Hud(config));
		down.add("key.keyboard.left.control");
	}

	@AfterEach
	void restore() throws Exception {
		field("platform").set(null, oldPlatform);
		field("config").set(null, oldConfig);
		field("hud").set(null, oldHud);
	}

	@Test
	void theKeyIsTheSearchShortcut() {
		assertTrue(PaletteKey.matches(Keys.SEARCH));
		assertFalse(PaletteKey.matches(Keys.K));
		assertFalse(PaletteKey.matches(Keys.A));
	}

	@Test
	void everyScreenWithNothingToTypeIntoAllowsIt() {
		for (Over over : new Over[] {Over.GAME, Over.TITLE, Over.PAGE, Over.SCREEN}) {
			assertTrue(PaletteKey.opens(Keys.SEARCH, over), String.valueOf(over));
		}
	}

	@Test
	void typingChoosingAKeyAndInventoriesBlockIt() {
		for (Over over : new Over[] {Over.TEXT_FIELD, Over.TEXT_SCREEN, Over.KEY_REBIND, Over.CONTAINER}) {
			assertFalse(PaletteKey.opens(Keys.SEARCH, over), String.valueOf(over));
		}
		assertFalse(PaletteKey.opens(Keys.SEARCH, null));
	}

	@Test
	void opensOverTheTitleScreenAndOtherScreens() {
		assertTrue(ArcticClient.titleKeyPressed(Keys.SEARCH));
		assertTrue(ArcticClient.screenKeyPressed(Keys.SEARCH));
		assertTrue(ArcticClient.keyPressed(Keys.SEARCH));
		assertEquals(3, opened.size());
	}

	@Test
	void needsTheSettingAndTheSearchShortcut() {
		assertFalse(ArcticClient.titleKeyPressed(Keys.K), "a plain K is not the shortcut");
		assertFalse(ArcticClient.titleKeyPressed(Keys.A));
		assertTrue(opened.isEmpty());
		config.commandPalette = false;
		assertFalse(ArcticClient.titleKeyPressed(Keys.SEARCH));
		assertFalse(ArcticClient.paletteKey(Keys.SEARCH, Over.PAGE));
		assertTrue(opened.isEmpty());
	}

	/** A page with no text box: Arctic's own menus. */
	private static final class Plain extends Page {
		@Override
		protected void build() {}
	}

	/** A page whose search box has the keyboard. */
	private static final class Searching extends Page {
		@Override
		protected void build() {
			TextField search = new TextField("search", 20, TextField.ANY);
			add(search).bounds(0, 0, 50, 16);
			focus(search);
		}
	}

	@Test
	void arcticPagesOpenItUnlessTheSearchBoxHasTheKeyboard() {
		Plain plain = new Plain();
		plain.init(200, 100);
		assertTrue(plain.keyPressed(Keys.SEARCH, Keys.SEARCH));
		assertEquals(1, opened.size());

		Searching searching = new Searching();
		searching.init(200, 100);
		assertFalse(searching.keyPressed(Keys.SEARCH, Keys.SEARCH), "a focused text box is typing");
		assertEquals(1, opened.size());
	}

	@Test
	void theOpenPalettesOwnSearchBoxDoesNotOpenAnotherOne() {
		com.arcticlauncher.client.menu.CommandPalette palette = new com.arcticlauncher.client.menu.CommandPalette();
		palette.init(400, 300);
		opened.clear();
		palette.keyPressed(Keys.SEARCH, Keys.SEARCH);
		assertTrue(opened.isEmpty());
	}
}
