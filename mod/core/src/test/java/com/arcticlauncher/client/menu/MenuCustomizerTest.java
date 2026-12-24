package com.arcticlauncher.client.menu;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.config.MenuTweak;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.hud.Hud;
import com.arcticlauncher.client.ui.Page;
import com.arcticlauncher.client.ui.Widget;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class MenuCustomizerTest {
	private static final int W = 480;
	private static final int H = 270;
	private static final String TITLE = MenuCustomizer.TITLE;
	private static final String PAUSE = MenuCustomizer.PAUSE;

	@TempDir Path directory;
	private Object oldPlatform;
	private Object oldConfig;
	private Object oldHud;
	private ClientConfig config;
	private final List<Page> opened = new ArrayList<>();
	private int gameMenus;
	private int closed;

	private final Gfx gfx = (Gfx) Proxy.newProxyInstance(Gfx.class.getClassLoader(), new Class<?>[] {Gfx.class}, (proxy, method, args) -> {
		switch (method.getName()) {
			case "width": return W;
			case "height": return H;
			case "pixelScale": return 1f;
			case "opacity": return 1f;
			case "textWidth": return ((String) args[0]).length() * 6;
			default: return method.getReturnType() == boolean.class ? Boolean.FALSE : null;
		}
	});

	@BeforeEach
	void start() throws Exception {
		oldPlatform = field("platform").get(null);
		oldConfig = field("config").get(null);
		oldHud = field("hud").get(null);
		field("platform").set(null, Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class}, (proxy, method, args) -> {
			switch (method.getName()) {
				case "openPage": opened.add((Page) args[0]); return null;
				case "openGameMenu": gameMenus++; return null;
				case "closePage": closed++; return null;
				case "translate": return args[1];
				case "playerName": return "Steve";
				case "minecraftVersion": return "test";
				default: return method.getReturnType() == boolean.class ? Boolean.FALSE : method.getReturnType() == int.class ? (Object) 0 : null;
			}
		}));
		config = ClientConfig.load(directory.toFile());
		config.menuEditor = true;
		field("config").set(null, config);
		field("hud").set(null, new Hud(config));
	}

	@AfterEach
	void stop() throws Exception {
		MenuCustomizer.tick();
		field("platform").set(null, oldPlatform);
		field("config").set(null, oldConfig);
		field("hud").set(null, oldHud);
	}

	private static Field field(String name) throws ReflectiveOperationException {
		Field field = ArcticClient.class.getDeclaredField(name);
		field.setAccessible(true);
		return field;
	}

	// ---- Places ----------------------------------------------------------------------

	@Test
	void aPlaceComesBackExactlyOnTheSameScreen() {
		for (int sw : new int[] {320, 427, 480, 855}) {
			for (int sh : new int[] {240, 271, 480}) {
				for (int w : new int[] {20, 65, 98, 200}) {
					for (int x = 0; x + w <= sw; x += 7) {
						for (int y = 0; y + 20 <= sh; y += 5) {
							MenuTweak t = new MenuTweak();
							MenuCustomizer.place(t, x, y, w, 20, sw, sh);
							assertArrayEquals(new int[] {x, y, w, 20}, MenuCustomizer.rect(t, 1, 2, w, 20, sw, sh), sw + "x" + sh + " " + x + "," + y);
						}
					}
				}
			}
		}
	}

	@Test
	void aButtonInTheColumnKeepsItsPlaceBesideTheGamesOwn() {
		// The title screen's column: 200 wide, from a quarter down plus 48. This one goes one row under Realms.
		int row = H / 4 + 48 + 24 * 3;
		MenuTweak t = new MenuTweak();
		MenuCustomizer.place(t, W / 2 - 100, row, 200, 20, W, H);
		for (int[] screen : new int[][] {{320, 240}, {427, 240}, {640, 360}, {960, 540}, {1920, 1080}}) {
			int[] r = MenuCustomizer.rect(t, 0, 0, 200, 20, screen[0], screen[1]);
			assertEquals(screen[0] / 2 - 100, r[0]);
			assertEquals(Math.min(screen[1] - 20, screen[1] / 4 + 48 + 24 * 3), r[1]);
		}
	}

	@Test
	void aButtonAtAnEdgeStaysAtTheEdge() {
		MenuTweak corner = new MenuTweak();
		MenuCustomizer.place(corner, W - 82, H - 26, 76, 20, W, H);
		assertArrayEquals(new int[] {1000 - 82, 700 - 26, 76, 20}, MenuCustomizer.rect(corner, 0, 0, 76, 20, 1000, 700));
		MenuTweak topLeft = new MenuTweak();
		MenuCustomizer.place(topLeft, 4, 6, 76, 20, W, H);
		assertArrayEquals(new int[] {4, 6, 76, 20}, MenuCustomizer.rect(topLeft, 0, 0, 76, 20, 1000, 700));
	}

	@Test
	void whatWasChangedNeverLeavesTheScreen() {
		MenuTweak t = new MenuTweak();
		t.w = 400;
		t.h = 40;
		MenuCustomizer.place(t, 500, 480, 400, 40, 1000, 540);
		for (int sw : new int[] {320, 333, 427}) {
			int[] r = MenuCustomizer.rect(t, 0, 0, 200, 20, sw, 240);
			assertTrue(r[0] >= 0 && r[1] >= 0 && r[0] + r[2] <= sw && r[1] + r[3] <= 240, Arrays.toString(r));
		}
	}

	@Test
	void withoutAPlaceTheGamesIsKept() {
		MenuTweak renamed = new MenuTweak();
		renamed.label = "Hello";
		// Even one the game put partly off the screen.
		assertArrayEquals(new int[] {-5, 300, 98, 20}, MenuCustomizer.rect(renamed, -5, 300, 98, 20, W, H));
		assertArrayEquals(new int[] {-5, 300, 98, 20}, MenuCustomizer.rect(null, -5, 300, 98, 20, W, H));
	}

	// ---- Names -----------------------------------------------------------------------

	@Test
	void buttonsAreNamedByKeyThenByOrder() {
		MenuCustomizer.Ids ids = new MenuCustomizer.Ids();
		assertEquals("menu.singleplayer", ids.next("menu.singleplayer"));
		assertEquals("button#1", ids.next(null));
		assertEquals("menu.options", ids.next("menu.options"));
		assertEquals("button#2", ids.next(""));
		assertEquals("menu.options#2", ids.next("menu.options"));
	}

	@Test
	void leavingIsOneButtonInYourWorldAndOnAServer() {
		assertEquals("menu.disconnect", new MenuCustomizer.Ids().next("menu.returnToMenu"));
		assertEquals("menu.disconnect", new MenuCustomizer.Ids().next("menu.disconnect"));
		assertEquals("options.language", new MenuCustomizer.Ids().next("narrator.button.language"));
	}

	@Test
	void theUsualKeysAreMatchedOnVersionsWithPlainLabels() {
		for (String key : new String[] {"menu.singleplayer", "menu.multiplayer", "menu.options", "menu.quit", "menu.returnToGame",
				"menu.disconnect", "menu.returnToMenu", "menu.shareToLan", "menu.online", "gui.advancements", "gui.achievements", "gui.stats"}) {
			assertTrue(MenuCustomizer.KEYS.contains(key), key);
		}
	}

	// ---- Settings --------------------------------------------------------------------

	@Test
	void offByDefaultAndNothingAppliesWhileOff() {
		assertFalse(new ClientConfig().menuEditor);
		MenuCustomizer.edit(TITLE, "menu.quit").label = "Bye";
		assertEquals("Bye", MenuCustomizer.tweak(TITLE, "menu.quit").label);
		assertNull(MenuCustomizer.tweak(PAUSE, "menu.quit"));
		config.menuEditor = false;
		assertNull(MenuCustomizer.tweak(TITLE, "menu.quit"));
		config.menuEditor = true;
		assertEquals("Bye", MenuCustomizer.tweak(TITLE, "menu.quit").label);
	}

	@Test
	void changesSurviveSavingAndLoading() {
		MenuTweak t = MenuCustomizer.edit(TITLE, "menu.options");
		t.label = "Hello §";
		t.hidden = true;
		t.w = 120;
		t.h = 30;
		MenuCustomizer.place(t, 10, 40, 120, 30, W, H);
		assertTrue(MenuCustomizer.saveLayout("Mine"));
		assertNull(config.save());
		ClientConfig loaded = ClientConfig.load(directory.toFile());
		assertTrue(loaded.menuEditor);
		assertEquals(config.menuButtons, loaded.menuButtons);
		assertEquals(config.menuLayouts, loaded.menuLayouts);
	}

	@Test
	void aDamagedFileIsMadeSafe() throws Exception {
		Files.write(directory.resolve("arctic.json"), ("{\"menuEditor\":true,\"menuButtons\":{\"title\":{\"a\":null,\"b\":{},"
				+ "\"c\":{\"w\":99999,\"h\":-4,\"ax\":9,\"label\":\"  \"}},\"pause\":null},\"menuLayouts\":{\"x\":null}}").getBytes(StandardCharsets.UTF_8));
		ClientConfig loaded = ClientConfig.load(directory.toFile());
		assertEquals(1, loaded.menuButtons.size());
		assertEquals(1, loaded.menuButtons.get(TITLE).size());
		MenuTweak c = loaded.menuButtons.get(TITLE).get("c");
		assertEquals(MenuTweak.MAX_W, c.w);
		assertEquals(0, c.h);
		assertEquals(MenuTweak.END, c.ax);
		assertNull(c.label);
		assertTrue(loaded.menuLayouts.get("x").isEmpty());
	}

	@Test
	void realmsNewsHidesOnlyOnceRealmsIsElsewhere() {
		assertFalse(MenuCustomizer.realmsMoved());
		MenuCustomizer.edit(TITLE, "menu.online").label = "Realms!";
		assertFalse(MenuCustomizer.realmsMoved());
		MenuCustomizer.edit(TITLE, "menu.online").hidden = true;
		assertTrue(MenuCustomizer.realmsMoved());
	}

	// ---- Layouts ---------------------------------------------------------------------

	@Test
	void layoutsKeepBothMenusAndAreCopies() {
		MenuCustomizer.edit(TITLE, "menu.quit").label = "Bye";
		MenuCustomizer.edit(PAUSE, "menu.options").hidden = true;
		assertTrue(MenuCustomizer.unsaved());
		assertTrue(MenuCustomizer.saveLayout("  One "));
		assertEquals(Arrays.asList("One"), MenuCustomizer.layouts());
		assertFalse(MenuCustomizer.unsaved());

		MenuCustomizer.edit(TITLE, "menu.quit").label = "Later";
		MenuCustomizer.resetAll(PAUSE);
		assertTrue(MenuCustomizer.unsaved());
		int before = MenuCustomizer.revision();
		MenuCustomizer.loadLayout("One");
		assertNotEquals(before, MenuCustomizer.revision());
		assertEquals("Bye", MenuCustomizer.tweak(TITLE, "menu.quit").label);
		assertTrue(MenuCustomizer.tweak(PAUSE, "menu.options").hidden);

		// Changing what was loaded leaves the saved one as it was.
		MenuCustomizer.edit(TITLE, "menu.quit").label = "Other";
		MenuCustomizer.loadLayout("One");
		assertEquals("Bye", MenuCustomizer.tweak(TITLE, "menu.quit").label);
		MenuCustomizer.deleteLayout("One");
		assertTrue(MenuCustomizer.layouts().isEmpty());
		assertEquals("Bye", MenuCustomizer.tweak(TITLE, "menu.quit").label);
	}

	@Test
	void layoutsNeedANameAndRoom() {
		assertFalse(MenuCustomizer.saveLayout("   "));
		for (int i = 0; i < MenuCustomizer.MAX_LAYOUTS; i++) {
			assertTrue(MenuCustomizer.saveLayout("L" + i));
		}
		assertFalse(MenuCustomizer.saveLayout("one too many"));
		assertTrue(MenuCustomizer.saveLayout("L0"));
		assertFalse(MenuCustomizer.unsaved());
	}

	@Test
	void theLayoutsPageSavesUnderTheTypedNameAndReplacesIt() {
		MenuEditor editor = editor(TITLE);
		MenuLayouts page = new MenuLayouts(editor);
		page.init(320, 240);
		for (int i = 0; i < MenuCustomizer.MAX_LAYOUTS; i++) MenuCustomizer.saveLayout("L" + i);
		page.init(320, 240);
		for (Widget w : widgets(page)) assertTrue(w.y >= 0 && w.y + w.h <= 240 && w.x >= 0 && w.x + w.w <= 320);
		MenuCustomizer.deleteLayout("L5");
		MenuCustomizer.edit(TITLE, "menu.quit").label = "Bye";
		page.keyPressed(Keys.TAB, 0);
		for (char c : "L1".toCharArray()) page.charTyped(c);
		page.keyPressed(Keys.ENTER, 0);
		assertEquals("Bye", config.menuLayouts.get("L1").get(TITLE).get("menu.quit").label);
		page.render(gfx, 0, 0);
	}

	// ---- The editor ------------------------------------------------------------------

	private static final MenuButton SINGLE = MenuButton.text("menu.singleplayer", "Singleplayer", W / 2 - 100, 115, 200, 20);
	private static final MenuButton QUIT = MenuButton.text("menu.quit", "Quit Game", W / 2 + 2, 199, 98, 20);
	private static final MenuButton GLOBE = MenuButton.picture("options.language", "", W / 2 - 124, 199, 20, 20, true);

	private MenuEditor editor(String menu) {
		MenuEditor editor = new MenuEditor(menu, Arrays.asList(SINGLE, QUIT, GLOBE), W, H);
		editor.init(W, H);
		return editor;
	}

	@SuppressWarnings("unchecked")
	private static List<Widget> widgets(Page page) {
		try {
			Field f = Page.class.getDeclaredField("widgets");
			f.setAccessible(true);
			return new ArrayList<Widget>((List<Widget>) f.get(page));
		} catch (ReflectiveOperationException e) {
			throw new AssertionError(e);
		}
	}

	private void drag(MenuEditor e, int fromX, int fromY, int toX, int toY) {
		e.render(gfx, fromX, fromY);
		assertTrue(e.mouseClicked(fromX, fromY, Keys.MOUSE_LEFT));
		e.render(gfx, (fromX + toX) / 2, (fromY + toY) / 2);
		e.render(gfx, toX, toY);
		assertTrue(e.mouseReleased(toX, toY, Keys.MOUSE_LEFT));
	}

	@Test
	void draggingMovesAndSavesOnRelease() {
		MenuEditor e = editor(TITLE);
		drag(e, QUIT.x + 40, QUIT.y + 10, QUIT.x + 40 + 60, QUIT.y + 10 + 35);
		assertArrayEquals(new int[] {QUIT.x + 60, QUIT.y + 35, 98, 20}, e.rect(QUIT));
		MenuTweak saved = ClientConfig.load(directory.toFile()).menuButtons.get(TITLE).get("menu.quit");
		assertTrue(saved.placed);
		assertEquals(0, saved.w, "moving keeps the game's size");
		assertArrayEquals(new int[] {SINGLE.x, SINGLE.y, 200, 20}, e.rect(SINGLE));
	}

	@Test
	void draggingStopsAtTheScreensEdge() {
		MenuEditor e = editor(TITLE);
		drag(e, QUIT.x + 40, QUIT.y + 10, W + 300, H + 300);
		assertArrayEquals(new int[] {W - 98, H - 20, 98, 20}, e.rect(QUIT));
	}

	@Test
	void aButtonSnapsToAnothersEdge() {
		MenuEditor e = editor(TITLE);
		// 3 pixels off Singleplayer's left edge.
		drag(e, QUIT.x + 40, QUIT.y + 10, SINGLE.x + 3 + 40, QUIT.y + 10 - 40);
		assertEquals(SINGLE.x, e.rect(QUIT)[0]);
	}

	@Test
	void everyCornerResizesAndTheOppositeOneStays() {
		int[][] corners = {{0, 0}, {1, 0}, {0, 1}, {1, 1}};
		for (int[] c : corners) {
			MenuCustomizer.resetAll(TITLE);
			MenuEditor e = editor(TITLE);
			// Select it first: only then it has corners to drag.
			e.mouseClicked(QUIT.x + 40, QUIT.y + 10, Keys.MOUSE_LEFT);
			e.mouseReleased(QUIT.x + 40, QUIT.y + 10, Keys.MOUSE_LEFT);
			int x = QUIT.x + c[0] * QUIT.w, y = QUIT.y + c[1] * QUIT.h;
			int dx = c[0] == 0 ? -17 : 17, dy = c[1] == 0 ? -11 : 11;
			drag(e, x, y, x + dx, y + dy);
			int[] r = e.rect(QUIT);
			assertEquals(98 + 17, r[2]);
			assertEquals(20 + 11, r[3]);
			assertEquals(c[0] == 0 ? QUIT.x - 17 : QUIT.x, r[0]);
			assertEquals(c[1] == 0 ? QUIT.y - 11 : QUIT.y, r[1]);
		}
	}

	@Test
	void resizingHasLimits() {
		MenuEditor e = editor(TITLE);
		e.mouseClicked(QUIT.x + 40, QUIT.y + 10, Keys.MOUSE_LEFT);
		e.mouseReleased(QUIT.x + 40, QUIT.y + 10, Keys.MOUSE_LEFT);
		drag(e, QUIT.x + QUIT.w, QUIT.y + QUIT.h, QUIT.x - 200, QUIT.y - 200);
		assertArrayEquals(new int[] {QUIT.x, QUIT.y, MenuTweak.MIN_W, MenuTweak.MIN_H}, e.rect(QUIT));
	}

	@Test
	void anIconOfFixedSizeOnlyMoves() {
		MenuEditor e = editor(TITLE);
		e.mouseClicked(GLOBE.x + 10, GLOBE.y + 10, Keys.MOUSE_LEFT);
		e.mouseReleased(GLOBE.x + 10, GLOBE.y + 10, Keys.MOUSE_LEFT);
		drag(e, GLOBE.x + 1, GLOBE.y + 1, GLOBE.x - 40, GLOBE.y - 60);
		int[] r = e.rect(GLOBE);
		assertEquals(20, r[2]);
		assertEquals(20, r[3]);
		assertNotEquals(GLOBE.x, r[0]);
	}

	@Test
	void rightClickRenamesHidesAndResets() {
		MenuEditor e = editor(PAUSE);
		int bar = widgets(e).size();
		assertTrue(e.mouseClicked(QUIT.x + 40, QUIT.y + 10, Keys.MOUSE_RIGHT));
		List<Widget> box = widgets(e).subList(bar, widgets(e).size());
		assertEquals(3, box.size(), "name, hide, reset");
		e.render(gfx, 0, 0);
		assertFalse(box.get(2).enabled, "nothing to reset yet");
		e.keyPressed(Keys.BACKSPACE, 0);
		assertEquals("Quit Game", e.label(QUIT), "no name: the game's");
		for (char c : "Bye".toCharArray()) assertTrue(e.charTyped(c));
		assertEquals("Bye", e.label(QUIT));
		assertEquals("Bye", MenuCustomizer.tweak(PAUSE, "menu.quit").label);
		assertNull(MenuCustomizer.tweak(TITLE, "menu.quit"));

		e.render(gfx, 0, 0);
		assertTrue(box.get(2).enabled);
		click(e, box.get(1));
		assertTrue(MenuCustomizer.tweak(PAUSE, "menu.quit").hidden);
		e.render(gfx, 0, 0);
		box = widgets(e).subList(bar, widgets(e).size());
		click(e, box.get(2));
		assertNull(MenuCustomizer.tweak(PAUSE, "menu.quit"));
		e.removed();
		assertFalse(ClientConfig.load(directory.toFile()).menuButtons.containsKey(PAUSE));
	}

	private static void click(MenuEditor e, Widget w) {
		assertTrue(e.mouseClicked(w.x + w.w / 2, w.y + w.h / 2, Keys.MOUSE_LEFT));
		e.mouseReleased(w.x + w.w / 2, w.y + w.h / 2, Keys.MOUSE_LEFT);
	}

	@Test
	void aSecondClickOpensTheBoxAndEscapeClosesItFirst() {
		MenuEditor e = editor(TITLE);
		int bar = widgets(e).size();
		for (int i = 0; i < 2; i++) {
			assertEquals(bar, widgets(e).size());
			e.mouseClicked(QUIT.x + 40, QUIT.y + 10, Keys.MOUSE_LEFT);
			e.mouseReleased(QUIT.x + 40, QUIT.y + 10, Keys.MOUSE_LEFT);
		}
		assertTrue(widgets(e).size() > bar);
		assertNull(MenuCustomizer.tweak(TITLE, "menu.quit"), "clicking changes nothing");
		e.keyPressed(Keys.ESCAPE, 0);
		assertEquals(bar, widgets(e).size());
		assertEquals(0, closed);
		e.keyPressed(Keys.ESCAPE, 0);
		assertEquals(1, closed);
	}

	@Test
	void arrowKeysNudgeTheSelectedButton() {
		MenuEditor e = editor(TITLE);
		e.mouseClicked(QUIT.x + 40, QUIT.y + 10, Keys.MOUSE_LEFT);
		e.mouseReleased(QUIT.x + 40, QUIT.y + 10, Keys.MOUSE_LEFT);
		e.keyPressed(Keys.LEFT, 0);
		e.keyPressed(Keys.DOWN, 0);
		assertArrayEquals(new int[] {QUIT.x - 1, QUIT.y + 1, 98, 20}, e.rect(QUIT));
	}

	@Test
	void theBarNeverStartsOverAButton() {
		MenuButton wide = MenuButton.text("button#1", "Mod", 0, 20, W, 40);
		MenuEditor e = new MenuEditor(TITLE, Arrays.asList(SINGLE, QUIT, wide), W, H);
		e.init(W, H);
		for (Widget w : widgets(e)) assertTrue(w.y >= 60 || w.y + w.h <= 20);
	}

	@Test
	void resizingTheWindowCarriesTheGamesLayoutAlong() {
		MenuEditor e = editor(TITLE);
		e.init(640, 360);
		assertArrayEquals(new int[] {640 / 2 - 100, 360 / 4 + (115 - H / 4), 200, 20}, e.rect(SINGLE));
	}

	// ---- Opening ---------------------------------------------------------------------

	@Test
	void thePaletteAsksForTheMenuAndItsButtonsOpenTheEditorOnTheNextTick() {
		assertFalse(MenuCustomizer.asked());
		MenuCustomizer.ask();
		assertEquals(1, gameMenus);
		assertTrue(MenuCustomizer.asked());
		MenuCustomizer.open(PAUSE, Arrays.asList(QUIT), W, H);
		assertFalse(MenuCustomizer.asked());
		assertTrue(opened.isEmpty(), "not while the screen draws");
		MenuCustomizer.tick();
		MenuCustomizer.tick();
		assertEquals(1, opened.size());
		assertTrue(opened.get(0) instanceof MenuEditor);
	}

	@Test
	void arcticsOwnTitleMenuFollowsTheChanges() {
		MenuTweak t = MenuCustomizer.edit(TITLE, "menu.quit");
		t.w = 50;
		t.h = 30;
		MenuCustomizer.place(t, 4, 100, 50, 30, W, H);
		MenuCustomizer.edit(TITLE, "menu.online").hidden = true;
		TitleMenu menu = new TitleMenu();
		menu.init(W, H);
		int hidden = 0;
		boolean moved = false;
		for (Widget w : widgets(menu)) {
			hidden += w.visible ? 0 : 1;
			moved |= w.x == 4 && w.y == 100 && w.w == 50 && w.h == 30;
		}
		assertEquals(1, hidden);
		assertTrue(moved);
		int withEdit = widgets(menu).size();
		config.menuEditor = false;
		menu.init(W, H);
		assertEquals(withEdit - 1, widgets(menu).size(), "the Edit Menu button goes with the setting");
	}
}
