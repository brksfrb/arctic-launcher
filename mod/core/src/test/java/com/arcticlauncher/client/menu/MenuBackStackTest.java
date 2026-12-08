package com.arcticlauncher.client.menu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.hud.Hud;
import com.arcticlauncher.client.ui.Page;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Escape walks back through the Arctic menu: Mods opened from Edit HUD (or any
 * page, like a future Edit HUD card) returns there, and a feature opened from
 * that Mods returns to the same Mods, in a world and on the title screen alike.
 */
class MenuBackStackTest {
	private final List<Page> opened = new ArrayList<>();
	private int closed;
	private boolean inWorld;
	private Object previousPlatform, previousConfig, previousHud;

	@BeforeEach
	void stubPlatform() throws Exception {
		previousPlatform = field("platform").get(null);
		previousConfig = field("config").get(null);
		previousHud = field("hud").get(null);
		ClientConfig config = new ClientConfig();
		field("config").set(null, config);
		field("platform").set(null, Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class},
				(proxy, method, args) -> {
					switch (method.getName()) {
						case "openPage":
						case "openPageOver":
							opened.add((Page) args[0]);
							return null;
						case "closePage":
							closed++;
							return null;
						case "inWorld":
							return inWorld;
						case "hasFeatures":
							return true;
						case "playerName":
							return "Player";
						default:
							Class<?> type = method.getReturnType();
							if (type == boolean.class) return false;
							if (type == int.class) return 0;
							if (type == long.class) return 0L;
							if (type == float.class) return 0f;
							if (type == double.class) return 0d;
							return null;
					}
				}));
		field("hud").set(null, new Hud(config));
	}

	@AfterEach
	void restore() throws Exception {
		field("platform").set(null, previousPlatform);
		field("config").set(null, previousConfig);
		field("hud").set(null, previousHud);
	}

	@Test
	void escapeFromModsOpenedInEditHudReturnsToEditHud() {
		for (boolean world : new boolean[] {false, true}) {
			inWorld = world;
			opened.clear();
			closed = 0;
			HudEditor editor = new HudEditor();
			editor.init(480, 270);
			// The bar's Mods button, in the middle of the screen.
			editor.mouseClicked(240, (270 - 74) / 2 + 22 + 12, Keys.MOUSE_LEFT);
			Page mods = last();
			assertInstanceOf(ModsScreen.class, mods, "Mods opened from Edit HUD");
			assertSame(editor, ((ModsScreen) mods).back());

			// Into a feature and back out: the same Mods, which still returns to Edit HUD.
			Mod feature = new Mod("test", "Test", "", "mods", Mod.Category.CLIENT, "");
			Page settings = Menus.pageFor(feature, mods);
			assertTrue(settings.keyPressed(Keys.ESCAPE, 256));
			assertSame(mods, last());
			assertTrue(mods.keyPressed(Keys.ESCAPE, 256));
			assertSame(editor, last(), world ? "in a world" : "on the title screen");
			assertEquals(0, closed);
		}
	}

	@Test
	void escapeFromModsReturnsToWhicheverPageOpenedIt() {
		Page card = new Page() {
			@Override protected void build() {}
		};
		Page mods = Menus.modsPage(card);
		assertTrue(mods.keyPressed(Keys.ESCAPE, 256));
		assertSame(card, last());
		assertEquals(0, closed);
	}

	@Test
	void modsOpenedOnItsOwnClosesOnEscape() {
		Page mods = Menus.modsPage(null);
		assertNull(((ModsScreen) mods).back());
		mods.keyPressed(Keys.ESCAPE, 256);
		assertTrue(opened.isEmpty());
		assertEquals(1, closed);
	}

	@Test
	void sidebarPagesReturnToTheList() {
		ModsScreen mods = new ModsScreen();
		Page cosmetics = Menus.page(MenuFrame.COSMETICS, mods);
		assertTrue(cosmetics.keyPressed(Keys.ESCAPE, 256));
		assertSame(mods, last());
	}

	@Test
	void settingsIsASidebarPageAndOldMenuStyleShortcutsOpenIt() {
		ModsScreen mods = new ModsScreen();
		for (String id : new String[] {MenuFrame.SETTINGS, "style", "menukey", "palette", "mojangblocklist"}) {
			Page page = Menus.page(id, mods);
			assertInstanceOf(TabPage.class, page, id);
			// Lays out at a normal size and on a small (phone-sized) screen without the sidebar.
			page.init(480, 270);
			page.init(320, 180);
			assertTrue(page.keyPressed(Keys.ESCAPE, 256));
			assertSame(mods, last(), id);
		}
		Menus.select("style");
		assertInstanceOf(TabPage.class, Menus.selected());
	}

	@Test
	void clientSettingsAreNoLongerModCards() {
		for (Mod m : ModCatalog.all()) {
			assertFalse(java.util.Arrays.asList("style", "menukey", "palette", "mojangblocklist").contains(m.id), m.id);
		}
		// Their switches still answer a toggle key bound before the move.
		List<String> aliases = new ArrayList<>();
		for (Mod m : ModCatalog.withToggleAliases()) aliases.add(m.id);
		assertTrue(aliases.contains("palette"));
		assertTrue(aliases.contains("mojangblocklist"));
	}

	@Test
	void sidebarSettingsButtonOpensSettings() {
		ModsScreen mods = new ModsScreen();
		mods.init(480, 270);
		// The last sidebar row: frame bottom 255, Settings sits 8 above it.
		mods.mouseClicked(40, 255 - 8 - 4, Keys.MOUSE_LEFT);
		Page page = last();
		assertInstanceOf(TabPage.class, page);
		assertTrue(page.keyPressed(Keys.ESCAPE, 256));
		assertSame(mods, last());
	}

	@Test
	void moreCardsFitPerRowWithoutTheDetailCard() {
		// 480x270 (1080p at GUI scale 4) gives a 322-wide grid: four cards, where the old layout fit three.
		assertEquals(4, ModsScreen.columns(322));
		assertEquals(6, ModsScreen.columns(482));
		assertEquals(1, ModsScreen.columns(40));
	}

	@Test
	void tileSizeChangesColumns() {
		assertEquals(5, ModsScreen.columns(322, 0));
		assertEquals(4, ModsScreen.columns(322, 1));
		assertEquals(2, ModsScreen.columns(322, 2));
		assertEquals(2, ModsScreen.columns(322, 9));
		assertEquals(5, ModsScreen.columns(322, -3));
	}

	private Page last() {
		return opened.isEmpty() ? null : opened.get(opened.size() - 1);
	}

	private static Field field(String name) throws Exception {
		Field field = ArcticClient.class.getDeclaredField(name);
		field.setAccessible(true);
		return field;
	}
}
