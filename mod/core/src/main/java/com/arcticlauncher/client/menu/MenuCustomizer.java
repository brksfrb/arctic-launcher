package com.arcticlauncher.client.menu;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.config.MenuTweak;
import com.arcticlauncher.client.style.NativeMenuButton;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The player's own title and pause screens: which button is renamed, moved, resized or hidden, and the
 * named layouts they saved. The adapters ask here after the game (and other mods) laid a screen out, and
 * change the real buttons, so clicks and other mods keep working. Edited on {@link MenuEditor}.
 */
public final class MenuCustomizer {
	public static final String TITLE = "title";
	public static final String PAUSE = "pause";
	/** Arctic's own buttons (their labels aren't the game's). */
	public static final String HUB = "arctic.hub";
	public static final String EDIT_HUD = "arctic.hud";
	public static final String REPLAYS = "arctic.replays";

	/** Saved layouts fit on the Layouts page without scrolling. */
	static final int MAX_LAYOUTS = 6;
	static final int MAX_NAME = 24;

	/** This close to a screen edge, a button belongs to the edge. */
	private static final int EDGE = 12;
	/** Within this of the middle, it belongs to the game's column (200 wide, with icon buttons beside it). */
	private static final int COLUMN = 140;
	/** The game's column of buttons, around the line a quarter of the way down. */
	private static final int COLUMN_UP = 60;
	private static final int COLUMN_DOWN = 160;
	private static final long ASK_NANOS = 5_000_000_000L;

	/** Labels a version without translatable buttons (before 1.16) is matched against, in this order. */
	public static final Collection<String> KEYS;

	static {
		Set<String> keys = new LinkedHashSet<String>(NativeMenuButton.LABELS);
		Collections.addAll(keys, "gui.achievements", "narrator.button.language", "narrator.button.accessibility",
				"menu.modded", "fml.menu.mods", "fml.menu.modoptions", "modmenu.title");
		KEYS = Collections.unmodifiableCollection(keys);
	}

	private static int revision;
	private static long askedAt;
	private static MenuEditor opening;

	private MenuCustomizer() {}

	public static boolean enabled() {
		ClientConfig c = ArcticClient.config();
		return c != null && c.menuEditor;
	}

	public static boolean showPencil() {
		ClientConfig c = ArcticClient.config();
		return c != null && c.menuEditor && c.menuEditorPencil;
	}

	public static int pencilCorner() {
		ClientConfig c = ArcticClient.config();
		return c == null ? 0 : Math.max(0, Math.min(3, c.menuEditorCorner));
	}

	/** Goes up with every change, so a screen knows to lay itself out again. */
	public static int revision() {
		return revision;
	}

	static void changed() {
		revision++;
	}

	/** What the player changed about a button; null for nothing (or while the Menu Editor is off). */
	public static MenuTweak tweak(String menu, String id) {
		if (!enabled()) {
			return null;
		}
		Map<String, MenuTweak> buttons = ArcticClient.config().menuButtons.get(menu);
		MenuTweak tweak = buttons == null ? null : buttons.get(id);
		return tweak == null || tweak.isEmpty() ? null : tweak;
	}

	/** The game draws its Realms news icons where the Realms button normally is: not once it's elsewhere. */
	public static boolean realmsMoved() {
		MenuTweak tweak = tweak(TITLE, "menu.online");
		return tweak != null && (tweak.hidden || tweak.placed || tweak.w > 0 || tweak.h > 0);
	}

	/** The button's changes, to change further. */
	static MenuTweak edit(String menu, String id) {
		Map<String, Map<String, MenuTweak>> menus = ArcticClient.config().menuButtons;
		Map<String, MenuTweak> buttons = menus.get(menu);
		if (buttons == null) {
			buttons = new LinkedHashMap<String, MenuTweak>();
			menus.put(menu, buttons);
		}
		MenuTweak tweak = buttons.get(id);
		if (tweak == null) {
			tweak = new MenuTweak();
			buttons.put(id, tweak);
		}
		changed();
		return tweak;
	}

	static void reset(String menu, String id) {
		Map<String, MenuTweak> buttons = ArcticClient.config().menuButtons.get(menu);
		if (buttons != null) {
			buttons.remove(id);
		}
		changed();
	}

	static void resetAll(String menu) {
		ArcticClient.config().menuButtons.remove(menu);
		changed();
	}

	// ---- Where buttons go ------------------------------------------------------------

	/**
	 * Remember a place on a screen {@code sw}×{@code sh}: from the edge it touches, from the game's own column
	 * when it's near that (so it keeps its place among the buttons that weren't moved), else from the nearest edge.
	 */
	static void place(MenuTweak t, int x, int y, int w, int h, int sw, int sh) {
		t.placed = true;
		int right = sw - x - w;
		if (x > EDGE && right > EDGE && Math.abs(x + w / 2 - sw / 2) <= COLUMN) {
			t.ax = MenuTweak.MIDDLE;
			t.dx = x + w / 2 - sw / 2;
		} else {
			t.ax = x <= right ? MenuTweak.START : MenuTweak.END;
			t.dx = Math.min(x, right);
		}
		int bottom = sh - y - h;
		int line = y - sh / 4;
		if (y > EDGE && bottom > EDGE && line >= -COLUMN_UP && line <= COLUMN_DOWN) {
			t.ay = MenuTweak.MIDDLE;
			t.dy = line;
		} else {
			t.ay = y <= bottom ? MenuTweak.START : MenuTweak.END;
			t.dy = Math.min(y, bottom);
		}
	}

	/** Where a button goes: {x, y, w, h}, from the game's own {@code x, y, w, h}; what was moved or resized stays on the screen. */
	public static int[] rect(MenuTweak t, int x, int y, int w, int h, int sw, int sh) {
		if (t == null || !t.placed && t.w <= 0 && t.h <= 0) {
			return new int[] {x, y, w, h};
		}
		int nw = Math.min(sw, t.w > 0 ? t.w : w);
		int nh = Math.min(sh, t.h > 0 ? t.h : h);
		if (t.placed) {
			x = t.ax == MenuTweak.START ? t.dx : t.ax == MenuTweak.END ? sw - nw - t.dx : sw / 2 + t.dx - nw / 2;
			y = t.ay == MenuTweak.START ? t.dy : t.ay == MenuTweak.END ? sh - nh - t.dy : sh / 4 + t.dy;
		}
		return new int[] {Math.max(0, Math.min(sw - nw, x)), Math.max(0, Math.min(sh - nh, y)), nw, nh};
	}

	/** Where the game would put a button on another screen size, near enough to show it while the editor is resized. */
	static int[] carry(int x, int y, int w, int h, int fromW, int fromH, int toW, int toH) {
		if (fromW == toW && fromH == toH) {
			return new int[] {x, y, w, h};
		}
		MenuTweak t = new MenuTweak();
		place(t, x, y, w, h, fromW, fromH);
		return rect(t, x, y, w, h, toW, toH);
	}

	// ---- Which button is which -------------------------------------------------------

	/** Names a screen's buttons, asked in the order they're in: by translation key, else by their place among the unnamed ones. */
	public static final class Ids {
		private final Map<String, Integer> seen = new HashMap<String, Integer>();

		public String next(String key) {
			String id = key == null || key.isEmpty() ? "button" : canonical(key);
			Integer before = seen.get(id);
			int n = before == null ? 1 : before + 1;
			seen.put(id, n);
			return "button".equals(id) || n > 1 ? id + "#" + n : id;
		}
	}

	/** One name for a button whose key differs between versions, or between singleplayer and a server. */
	private static String canonical(String key) {
		switch (key) {
			// The same button: "Save and Quit to Title" in your own world, "Disconnect" on a server.
			case "menu.returnToMenu": return "menu.disconnect";
			case "narrator.button.language": return "options.language";
			case "narrator.button.accessibility": return "options.accessibility";
			case "menu.sendFeedback": return "menu.feedback";
			default: return key;
		}
	}

	// ---- Saved layouts ---------------------------------------------------------------

	static List<String> layouts() {
		return new ArrayList<String>(ArcticClient.config().menuLayouts.keySet());
	}

	/** Keep how both menus are now under a name (replacing what had it); false without a name or room. */
	static boolean saveLayout(String name) {
		String key = name.trim();
		Map<String, Map<String, Map<String, MenuTweak>>> all = ArcticClient.config().menuLayouts;
		if (key.isEmpty() || !all.containsKey(key) && all.size() >= MAX_LAYOUTS) {
			return false;
		}
		all.put(key, MenuTweak.cleaned(MenuTweak.copy(ArcticClient.config().menuButtons)));
		return true;
	}

	static void loadLayout(String name) {
		Map<String, Map<String, MenuTweak>> layout = ArcticClient.config().menuLayouts.get(name);
		if (layout != null) {
			ArcticClient.config().menuButtons = MenuTweak.copy(layout);
			changed();
		}
	}

	static void deleteLayout(String name) {
		ArcticClient.config().menuLayouts.remove(name);
	}

	/** Loading another layout would lose something: there are changes no saved layout has. */
	static boolean unsaved() {
		Map<String, Map<String, MenuTweak>> now = MenuTweak.cleaned(MenuTweak.copy(ArcticClient.config().menuButtons));
		return !now.isEmpty() && !ArcticClient.config().menuLayouts.containsValue(now);
	}

	// ---- Opening the editor ----------------------------------------------------------

	/** From the command palette: go to the title or pause screen, which then {@link #open opens} the editor with its buttons. */
	static void ask() {
		askedAt = System.nanoTime();
		ArcticClient.platform().openGameMenu();
	}

	/** The editor was asked for and waits for a screen's buttons. */
	public static boolean asked() {
		return askedAt != 0 && System.nanoTime() - askedAt < ASK_NANOS;
	}

	/** Edit this menu, laid out by the game on a screen {@code sw}×{@code sh}. Opens on the next tick: a screen can't change while it draws. */
	public static void open(String menu, List<MenuButton> buttons, int sw, int sh) {
		askedAt = 0;
		opening = new MenuEditor(menu, buttons, sw, sh);
	}

	private static final Map<String, List<MenuButton>> SNAPSHOTS = new HashMap<String, List<MenuButton>>();
	private static final Map<String, int[]> SNAPSHOT_SIZES = new HashMap<String, int[]>();

	/** Remembers the real buttons laid out on a Title or Pause screen so standalone editing uses them. */
	public static void remember(String menu, List<MenuButton> buttons, int sw, int sh) {
		if (menu == null || buttons == null || buttons.isEmpty() || sw <= 0 || sh <= 0) {
			return;
		}
		SNAPSHOTS.put(menu, new ArrayList<MenuButton>(buttons));
		SNAPSHOT_SIZES.put(menu, new int[] {sw, sh});
	}

	/** Opens the Menu Editor for Title or Pause directly from Settings without needing to be on that screen. */
	public static void openStandalone(String menu) {
		ClientConfig c = ArcticClient.config();
		if (c != null && !c.menuEditor) {
			c.menuEditor = true;
			ArcticClient.saveConfig();
			changed();
		}
		List<MenuButton> buttons = SNAPSHOTS.get(menu);
		int[] size = SNAPSHOT_SIZES.get(menu);
		if (buttons == null || buttons.isEmpty() || size == null) {
			int sw = 427;
			int sh = 240;
			buttons = defaultButtons(menu, sw, sh);
			size = new int[] {sw, sh};
		}
		ArcticClient.platform().openPage(new MenuEditor(menu, new ArrayList<MenuButton>(buttons), size[0], size[1]));
	}

	private static List<MenuButton> defaultButtons(String menu, int sw, int sh) {
		List<MenuButton> out = new ArrayList<MenuButton>();
		int cx = sw / 2;
		if (PAUSE.equals(menu)) {
			int y = sh / 4 + 8;
			out.add(MenuButton.text("menu.returnToGame", "Back to Game", cx - 102, y, 204, 20)); // i18n-ignore
			out.add(MenuButton.text("gui.advancements", "Advancements", cx - 102, y + 24, 98, 20)); // i18n-ignore
			out.add(MenuButton.text("gui.stats", "Statistics", cx + 4, y + 24, 98, 20)); // i18n-ignore
			out.add(MenuButton.text("menu.options", "Options...", cx - 102, y + 48, 98, 20)); // i18n-ignore
			out.add(MenuButton.text(HUB, ArcticClient.hubLabel(), cx + 4, y + 48, 98, 20));
			out.add(MenuButton.text("menu.disconnect", "Disconnect", cx - 102, y + 72, 204, 20)); // i18n-ignore
		} else {
			int y = sh / 4 + 48;
			out.add(MenuButton.text("menu.singleplayer", "Singleplayer", cx - 100, y, 200, 20)); // i18n-ignore
			out.add(MenuButton.text("menu.multiplayer", "Multiplayer", cx - 100, y + 24, 200, 20)); // i18n-ignore
			out.add(MenuButton.text("menu.online", "Minecraft Realms", cx - 100, y + 48, 200, 20)); // i18n-ignore
			out.add(MenuButton.text(HUB, ArcticClient.hubLabel(), cx - 100, y + 72, 200, 20));
			out.add(MenuButton.text("menu.options", "Options...", cx - 100, y + 96, 98, 20)); // i18n-ignore
			out.add(MenuButton.text("menu.quit", "Quit Game", cx + 2, y + 96, 98, 20)); // i18n-ignore
			out.add(MenuButton.picture("options.language", "Language", cx - 124, y + 96, 20, 20, true)); // i18n-ignore
			out.add(MenuButton.picture("options.accessibility", "Accessibility", cx + 104, y + 96, 20, 20, true)); // i18n-ignore
		}
		return out;
	}

	public static void tick() {
		MenuEditor editor = opening;
		if (editor != null) {
			opening = null;
			ArcticClient.platform().openPage(editor);
		}
	}
}
