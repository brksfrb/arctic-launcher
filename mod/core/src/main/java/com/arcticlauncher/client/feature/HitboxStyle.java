package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.config.ClientConfig;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Hitboxes: what color each entity's box gets, and which parts of it are drawn. The game draws every box in
 * white (plus a red eye line and a blue look line); while the mod is on and one option differs from that, the
 * version adapters ask here for each entity's color and parts, as the game draws it. Nothing here touches the
 * game, so the adapters only classify the entity (kind, name, team color) and read the answer.
 *
 * <p>A color is taken from the first of: the player's own color ({@link ClientConfig#hitboxPlayerColors}), the
 * team color (when switched on, for players on a colored team), the kind's color, the default color.
 */
public final class HitboxStyle {
	/** What an entity is, for its color. */
	public enum Kind {
		PLAYER, HOSTILE, PASSIVE, PROJECTILE, ITEM, OTHER
	}

	/** The kinds' option labels (text keys), in {@link Kind} order. */
	public static final String[] LABELS = {"mods.hitbox_players", "mods.hitbox_hostile", "mods.hitbox_passive",
			"mods.hitbox_projectiles", "mods.hitbox_items", "mods.hitbox_other"};
	/** The game's own color. */
	public static final int VANILLA = 0xFFFFFF;
	/** A kind that uses the default color. */
	public static final int DEFAULT = -1;
	/** No team color. */
	public static final int NO_TEAM = -1;
	/** Longest list of player colors that is read. */
	static final int MAX_PLAYERS = 64;

	private static String parsedText;
	private static Map<String, Integer> parsed = new HashMap<String, Integer>();

	// The entity being drawn: set before the game draws its box, read by the hooks inside that drawing.
	private static boolean drawing;
	private static int drawRgb = VANILLA;
	private static boolean showBox = true;
	private static boolean showEye = true;
	private static boolean showLook = true;

	private HitboxStyle() {}

	/** Keeps a loaded config's values in range (a hand-edited file may hold anything). */
	public static void sanitize(ClientConfig c) {
		c.hitboxColor = c.hitboxColor & 0xFFFFFF;
		c.hitboxColorPlayers = override(c.hitboxColorPlayers);
		c.hitboxColorHostile = override(c.hitboxColorHostile);
		c.hitboxColorPassive = override(c.hitboxColorPassive);
		c.hitboxColorProjectiles = override(c.hitboxColorProjectiles);
		c.hitboxColorItems = override(c.hitboxColorItems);
		c.hitboxColorOther = override(c.hitboxColorOther);
		if (c.hitboxPlayerColors == null) {
			c.hitboxPlayerColors = "";
		}
		if (c.hitboxPlayerColors.length() > 2000) {
			c.hitboxPlayerColors = c.hitboxPlayerColors.substring(0, 2000);
		}
	}

	/** A kind's color: -1 (the default color) or an RGB value. */
	static int override(int value) {
		return value < 0 ? DEFAULT : value & 0xFFFFFF;
	}

	/** The color option of one kind (-1: the default color). */
	public static int kindColor(ClientConfig c, Kind kind) {
		switch (kind) {
			case PLAYER:
				return override(c.hitboxColorPlayers);
			case HOSTILE:
				return override(c.hitboxColorHostile);
			case PASSIVE:
				return override(c.hitboxColorPassive);
			case PROJECTILE:
				return override(c.hitboxColorProjectiles);
			case ITEM:
				return override(c.hitboxColorItems);
			default:
				return override(c.hitboxColorOther);
		}
	}

	public static void setKindColor(ClientConfig c, int kind, int value) {
		int v = override(value);
		switch (kind) {
			case 0:
				c.hitboxColorPlayers = v;
				break;
			case 1:
				c.hitboxColorHostile = v;
				break;
			case 2:
				c.hitboxColorPassive = v;
				break;
			case 3:
				c.hitboxColorProjectiles = v;
				break;
			case 4:
				c.hitboxColorItems = v;
				break;
			default:
				c.hitboxColorOther = v;
				break;
		}
	}

	/** Anything set that the game does not draw this way: until then the game draws the boxes itself. */
	public static boolean customized(ClientConfig c) {
		if (c == null) {
			return false;
		}
		if ((c.hitboxColor & 0xFFFFFF) != VANILLA || !c.hitboxBox || !c.hitboxEyeLine || !c.hitboxLookLine || c.hitboxTeamColors) {
			return true;
		}
		for (Kind kind : Kind.values()) {
			if (kindColor(c, kind) != DEFAULT) {
				return true;
			}
		}
		return !playerColors(c.hitboxPlayerColors).isEmpty();
	}

	/** The mod is on and something is set: the hooks change what the game draws. */
	public static boolean active(ClientConfig c) {
		return c != null && c.hitboxes && customized(c);
	}

	/**
	 * The color of one entity's box (RGB).
	 *
	 * @param name the entity's name (a player's name picks that player's own color; may be null)
	 * @param teamColor its team's color, or {@link #NO_TEAM}
	 */
	public static int color(ClientConfig c, Kind kind, String name, int teamColor) {
		if (kind == Kind.PLAYER && name != null) {
			Integer own = playerColors(c.hitboxPlayerColors).get(name.toLowerCase(Locale.ROOT));
			if (own != null) {
				return own;
			}
		}
		if (kind == Kind.PLAYER && c.hitboxTeamColors && teamColor != NO_TEAM) {
			return teamColor & 0xFFFFFF;
		}
		int byKind = kindColor(c, kind);
		return byKind != DEFAULT ? byKind : c.hitboxColor & 0xFFFFFF;
	}

	/**
	 * The player colors in a "name=#RRGGBB, name2=#RRGGBB" list, by lower-case name. An entry that does not
	 * read as a name and a color is left out, and so is everything after the {@link #MAX_PLAYERS}th.
	 */
	public static Map<String, Integer> playerColors(String text) {
		if (text == null || text.isEmpty()) {
			return java.util.Collections.emptyMap();
		}
		if (!text.equals(parsedText)) {
			parsed = parse(text);
			parsedText = text;
		}
		return parsed;
	}

	static Map<String, Integer> parse(String text) {
		Map<String, Integer> out = new HashMap<String, Integer>();
		for (String entry : text.split("[,;\\n]")) {
			int eq = entry.indexOf('=');
			if (eq < 0 || out.size() >= MAX_PLAYERS) {
				continue;
			}
			String name = entry.substring(0, eq).trim();
			int rgb = rgb(entry.substring(eq + 1));
			if (rgb >= 0 && validName(name)) {
				out.put(name.toLowerCase(Locale.ROOT), rgb);
			}
		}
		return out;
	}

	private static boolean validName(String name) {
		if (name.isEmpty() || name.length() > 16) {
			return false;
		}
		for (int i = 0; i < name.length(); i++) {
			char ch = name.charAt(i);
			if (!(ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z' || ch >= '0' && ch <= '9' || ch == '_')) {
				return false;
			}
		}
		return true;
	}

	private static final int[] CHAT_COLORS = {0x000000, 0x0000AA, 0x00AA00, 0x00AAAA, 0xAA0000, 0xAA00AA, 0xFFAA00, 0xAAAAAA,
			0x555555, 0x5555FF, 0x55FF55, 0x55FFFF, 0xFF5555, 0xFF55FF, 0xFFFF55, 0xFFFFFF};

	/** The RGB of a chat color by its index (0 to 15, as the game numbers them), or {@link #NO_TEAM} for anything else. */
	public static int chatColor(int index) {
		return index >= 0 && index < CHAT_COLORS.length ? CHAT_COLORS[index] : NO_TEAM;
	}

	/**
	 * The color a team's name prefix sets (the last "§0" to "§f" in it), or {@link #NO_TEAM}. Before 1.9 a team's color
	 * is only that: {@code /scoreboard teams option <team> color} puts the color code in the prefix.
	 */
	public static int prefixColor(String prefix) {
		int found = NO_TEAM;
		if (prefix != null) {
			for (int i = 0; i + 1 < prefix.length(); i++) {
				int digit = prefix.charAt(i) == '\u00a7' ? Character.digit(prefix.charAt(i + 1), 16) : -1;
				if (digit >= 0) {
					found = CHAT_COLORS[digit];
				}
			}
		}
		return found;
	}

	/** "#RRGGBB", "RRGGBB" or "0xRRGGBB" as RGB, or -1. */
	static int rgb(String text) {
		String t = text.trim();
		if (t.startsWith("#")) {
			t = t.substring(1);
		} else if (t.startsWith("0x") || t.startsWith("0X")) {
			t = t.substring(2);
		}
		if (t.length() != 6) {
			return -1;
		}
		for (int i = 0; i < 6; i++) {
			if (Character.digit(t.charAt(i), 16) < 0) {
				return -1;
			}
		}
		return Integer.parseInt(t, 16);
	}

	// What the hooks inside the game's drawing of one box read.

	/** Called before the game draws an entity's box. */
	public static void begin(ClientConfig c, Kind kind, String name, int teamColor) {
		drawing = active(c);
		if (drawing) {
			drawRgb = color(c, kind, name, teamColor);
			showBox = c.hitboxBox;
			showEye = c.hitboxEyeLine;
			showLook = c.hitboxLookLine;
		}
	}

	/** Called after the game has drawn the box. */
	public static void end() {
		drawing = false;
	}

	/** A box is being drawn with Arctic's options. */
	public static boolean drawing() {
		return drawing;
	}

	public static int rgb() {
		return drawRgb;
	}

	public static float red() {
		return (drawRgb >> 16 & 0xFF) / 255f;
	}

	public static float green() {
		return (drawRgb >> 8 & 0xFF) / 255f;
	}

	public static float blue() {
		return (drawRgb & 0xFF) / 255f;
	}

	public static boolean box() {
		return !drawing || showBox;
	}

	public static boolean eye() {
		return !drawing || showEye;
	}

	public static boolean look() {
		return !drawing || showLook;
	}

	/** Whether the game's box, in this color (0-1 each), is the main one: white. */
	public static boolean isWhite(float r, float g, float b) {
		return r == 1f && g == 1f && b == 1f;
	}

	/** Whether this is the game's red eye line. */
	public static boolean isRed(float r, float g, float b) {
		return r == 1f && g == 0f && b == 0f;
	}
}
