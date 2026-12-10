package com.arcticlauncher.agent;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.Charset;
import java.util.function.BiConsumer;

/**
 * 1.13+: the badge as two glyphs of the game's default font, which the game draws like any letter
 * (player list, name tags, see-through name tag pass, fading). The game's own resources (its
 * "vanilla" resource pack) are asked for two more things: its {@code font/default.json} and
 * {@code font/uniform.json} (the font "Force Unicode Font" switches to, 1.16+) get two
 * bitmap providers in front, and their textures ({@code textures/font/arctic_agent_badge_*.png},
 * made from the badge masters) are served from the agent. Resource packs keep everything they set;
 * the glyphs are private-use characters no vanilla font has.
 *
 * <p>Glyph = {@link #TAG_BASE} or {@link #TAB_BASE} + {@link BadgeArt#variant}. The name text gets
 * {@code MARKER glyph §r} in front ({@link #MARKER} ends in {@code §f}: white, so the badge keeps its
 * own colours), then the name's own style again.
 *
 * <p>Known limits of drawing the badge as a character of a shared font: (1) the glyphs are
 * private-use characters, so a player typing or pasting U+F3A0-F3B1 or U+F3C0-F3D1 would make a
 * badge show. Every string the font draws or measures therefore goes through {@link Hooks#clean}
 * first (1.16+: the string decomposer; 1.13-1.15: the flat font's entry points; 1.8.9-1.12.2: the
 * font renderer, which draws no glyphs but is cleaned the same way), which drops a badge character
 * unless the text right before it ends with {@link #MARKER}, a per-process random run of colour codes that
 * {@link #prefix} writes and nobody else can know (a plain {@code §f} is not enough: servers turn
 * {@code &f} into it). Only text that knows the marker could fake a badge, i.e. nothing outside this
 * process. A server resource pack that defines the same characters is overridden by ours (they are listed first). A
 * dedicated font id would be stricter, but the name is made into text by the game's own call
 * ({@code Component.literal(name)}), which cannot carry a style without rewriting every call site.
 * (2) 1.13-1.15 with "Force Unicode Font" on: the game drops every
 * provider but the legacy unicode ones from the default font, so no badge is added then
 * ({@link #unicodeForced}).
 */
final class BadgeFont {
	static final char TAG_BASE = '';
	static final char TAB_BASE = '';
	static final String DEFAULT_FONT = "minecraft:font/default.json";
	/** The font the game draws everything in with "Force Unicode Font" on (1.16+; 1.13-1.15 have no such file). */
	static final String UNIFORM_FONT = "minecraft:font/uniform.json";
	static final String TAG_SHEET = "arctic_agent_badge_tag";
	static final String TAB_SHEET = "arctic_agent_badge_tab";
	private static final String TEXTURES = "minecraft:textures/font/";
	private static final Charset UTF_8 = Charset.forName("UTF-8");

	/** The game read the patched default font and both sheets: the glyphs exist. */
	private volatile boolean fontPatched;
	/** The uniform font was asked for (so it exists in this game) / was read patched. */
	private volatile boolean uniformSeen;
	private volatile boolean uniformPatched;
	/** When the game first asked for a font of ours, nanoTime (0: not yet). */
	private volatile long firstSeen;
	private volatile boolean tagServed;
	private volatile boolean tabServed;
	/** Why there is no badge, said once. */
	private volatile String off;
	private volatile byte[] tagPng;
	private volatile byte[] tabPng;
	/** The game's resource supplier interface (authlib 6 era, 1.19.3+), learnt from what the pack gives out. */
	private volatile Class<?> supplierType;

	/** The location the vanilla pack method running on this thread was asked for. */
	private final ThreadLocal<Object> at = new ThreadLocal<Object>();

	void at(Object location) {
		at.set(location);
	}

	Object at() {
		return at.get();
	}

	/**
	 * Written right before every glyph and required by {@link Hooks#clean}: six random colour codes
	 * (0-9a-f, so they exist in every version) and {@code §f}, made once per process from a
	 * {@link java.security.SecureRandom}. Nobody outside this process can know it, so no server or
	 * player can write text that makes a badge show. Never logged, never leaves the agent (the hooks
	 * are objects of the agent's own classes). Colour codes are zero width and the last one is white.
	 */
	static final String MARKER = marker();

	private static String marker() {
		java.security.SecureRandom random = new java.security.SecureRandom();
		StringBuilder out = new StringBuilder(14);
		for (int i = 0; i < 6; i++) {
			out.append('§').append("0123456789abcdef".charAt(random.nextInt(16)));
		}
		return out.append("§f").toString();
	}

	static char glyph(int variant, boolean tab) {
		return (char) ((tab ? TAB_BASE : TAG_BASE) + variant);
	}

	static boolean isGlyph(char c) {
		return c >= TAG_BASE && c < TAG_BASE + BadgeArt.variants() || c >= TAB_BASE && c < TAB_BASE + BadgeArt.variants();
	}

	/** What goes in front of a name in 1.13+ text. */
	static String prefix(int variant, boolean tab) {
		return MARKER + glyph(variant, tab) + "§r";
	}

	boolean ready() {
		return fontPatched && (uniformSeen ? uniformPatched : !unicodeForced()) && tagServed && tabServed && off == null;
	}

	/** The game's options, where "Force Unicode Font" is read for 1.13-1.15 (no uniform font file there). */
	volatile java.io.File options = new java.io.File(System.getProperty("user.dir", "."), "options.txt");
	private volatile long optionsChecked;
	private volatile boolean forced;

	/**
	 * 1.13-1.15 with "Force Unicode Font" on: the game drops every font provider but the legacy unicode
	 * ones from the default font, so the badge glyphs would draw as missing-glyph boxes: no badge then.
	 * Read from options.txt (at most every 3 seconds; the file is small and only read when such a game
	 * shows an Arctic name).
	 */
	boolean unicodeForced() {
		long now = System.nanoTime();
		if (optionsChecked == 0 || now - optionsChecked > 3_000_000_000L) {
			optionsChecked = now;
			boolean on = false;
			try {
				java.io.File f = options;
				if (f != null && f.length() < (1 << 20)) {
					for (String line : java.nio.file.Files.readAllLines(f.toPath(), UTF_8)) {
						if (line.trim().equals("forceUnicodeFont:true")) {
							on = true;
							break;
						}
					}
				}
			} catch (Throwable t) {
				// No readable options: as if off.
			}
			forced = on;
		}
		return forced;
	}

	/** How long the game may take to read the fonts and sheets before a missing one is a reason ("Force Unicode" reloads too). */
	private static final long LOADING_NANOS = 30_000_000_000L;

	/** Why the 1.13+ badge isn't shown (null: it is, or the game is still loading its fonts: nothing to say yet). */
	String why() {
		if (off != null) {
			return off;
		}
		long since = firstSeen;
		if (since == 0) {
			return Hooks.packHooked ? null : "the game's resources were not read through a known resource pack shape";
		}
		boolean late = System.nanoTime() - since > LOADING_NANOS;
		if (!fontPatched) {
			return late ? "the game's default font was not read through a known resource pack shape" : null;
		}
		if (uniformSeen && !uniformPatched) {
			return late ? "the game's uniform font (Force Unicode Font) was not patched" : null;
		}
		if (!uniformSeen && unicodeForced()) {
			return "Force Unicode Font is on, which this game's font cannot show the badge with";
		}
		return late && (!tagServed || !tabServed) ? "the badge textures were not asked for" : null;
	}

	private void seen() {
		if (firstSeen == 0) {
			firstSeen = System.nanoTime();
		}
	}

	private static boolean isFont(String at) {
		return at.equals(DEFAULT_FONT) || at.equals(UNIFORM_FONT);
	}

	/** What a vanilla pack method gives out: an {@code InputStream} (1.13-1.19.2), whether it has a resource, a supplier (1.19.3+). */
	static final int STREAM = 0;
	static final int HAS = 1;
	static final int SUPPLIER = 2;

	/** A resource the vanilla pack gives out ({@code kind}: {@link #STREAM}, {@link #HAS}, {@link #SUPPLIER}) for a location. */
	Object resource(Object result, Object location, int kind) {
		if (location == null || off != null) {
			return result;
		}
		try {
			String at = location.toString();
			if (!at.startsWith("minecraft:")) {
				return result;
			}
			if (kind == SUPPLIER && result != null && supplierType == null) {
				learn(result);
			}
			if (isFont(at)) {
				if (kind == HAS) {
					return result;
				}
				return withProviders(result, at.equals(UNIFORM_FONT));
			}
			String sheet = sheetName(at);
			if (sheet == null) {
				return result;
			}
			boolean tab = sheet.equals(TAB_SHEET);
			if (kind == HAS) {
				return Boolean.TRUE;
			}
			if (kind == STREAM) {
				if (result instanceof InputStream) {
					((InputStream) result).close();
				}
				byte[] png = png(tab);
				served(tab);
				return new ByteArrayInputStream(png);
			}
			if (supplierType == null) {
				fail("the game's resource supplier type was not seen before the badge textures were asked for");
				return result;
			}
			Object out = supplier(png(tab), null, false);
			served(tab);
			return out;
		} catch (Throwable t) {
			fail("serving the badge font: " + t);
			return result;
		}
	}

	/** 1.19.3+ resource listings of {@code path} {@code font}: the default and uniform fonts' suppliers are wrapped as in {@link #resource}. */
	Object listing(final Object output, Object path) {
		if (!(output instanceof BiConsumer) || off != null || !"font".equals(path)) {
			return output;
		}
		try {
			Class<?> type = null;
			for (Class<?> i : output.getClass().getInterfaces()) {
				if (BiConsumer.class.isAssignableFrom(i) && i != BiConsumer.class) {
					type = i;
				}
			}
			if (type == null) {
				return output;
			}
			@SuppressWarnings("unchecked")
			final BiConsumer<Object, Object> original = (BiConsumer<Object, Object>) output;
			return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, new InvocationHandler() {
				@Override
				public Object invoke(Object proxy, Method m, Object[] args) throws Throwable {
					if (args != null && args.length == 2 && m.getReturnType() == void.class) {
						Object supplier = args[1];
						if (supplier != null && supplierType == null) {
							learn(supplier);
						}
						if (args[0] != null) {
							String at = args[0].toString();
							if (isFont(at)) {
								supplier = withProviders(supplier, at.equals(UNIFORM_FONT));
							}
						}
						original.accept(args[0], supplier);
						return null;
					}
					return objectMethod(proxy, m, args, original);
				}
			});
		} catch (Throwable t) {
			fail("listing the game's resources: " + t);
			return output;
		}
	}

	private static String sheetName(String location) {
		if (!location.startsWith(TEXTURES) || !location.endsWith(".png")) {
			return null;
		}
		String name = location.substring(TEXTURES.length(), location.length() - 4);
		return name.equals(TAG_SHEET) || name.equals(TAB_SHEET) ? name : null;
	}

	private Object withProviders(Object result, boolean uniform) throws Exception {
		if (result != null && !(result instanceof Boolean)) {
			seen();
			if (uniform) {
				uniformSeen = true;
			}
		}
		if (result instanceof InputStream) {
			InputStream in = (InputStream) result;
			try {
				return new ByteArrayInputStream(patched(BadgeArt.readAll(in, 1 << 20), uniform));
			} finally {
				in.close();
			}
		}
		if (result == null || result instanceof Boolean || supplierType == null || !supplierType.isInstance(result)) {
			return result;
		}
		return supplier(null, result, uniform);
	}

	private byte[] patched(byte[] json, boolean uniform) {
		String text = new String(json, UTF_8);
		String out = addProviders(text);
		if (out == null) {
			fail("the game's " + (uniform ? "uniform" : "default") + " font has no provider list");
			return json;
		}
		if (uniform) {
			uniformPatched = true;
		} else {
			fontPatched = true;
		}
		return out.getBytes(UTF_8);
	}

	/** The font definition with the badge providers first; null when it has no {@code "providers": [}. */
	static String addProviders(String json) {
		if (json.contains(TAG_SHEET)) {
			return json;
		}
		int key = json.indexOf("\"providers\"");
		int open = key < 0 ? -1 : json.indexOf('[', key);
		if (open < 0 || json.substring(key + 11, open).replace(':', ' ').trim().length() != 0) {
			return null;
		}
		int next = open + 1;
		while (next < json.length() && Character.isWhitespace(json.charAt(next))) {
			next++;
		}
		boolean empty = next < json.length() && json.charAt(next) == ']';
		return json.substring(0, open + 1) + provider(false) + "," + provider(true) + (empty ? "" : ",") + json.substring(open + 1);
	}

	/** A bitmap provider like the client's {@code font/badge.json} (tag 8/7) and {@code badge_tab.json} (tab 9/8). */
	static String provider(boolean tab) {
		StringBuilder chars = new StringBuilder();
		for (int v = 0; v < BadgeArt.variants(); v++) {
			chars.append(String.format("\\u%04x", (int) glyph(v, tab)));
		}
		int size = BadgeArt.size(tab);
		return "{\"type\":\"bitmap\",\"file\":\"minecraft:font/" + (tab ? TAB_SHEET : TAG_SHEET) + ".png\",\"height\":" + size
				+ ",\"ascent\":" + (size - 1) + ",\"chars\":[\"" + chars + "\"]}";
	}

	private byte[] png(boolean tab) throws IOException {
		byte[] png = tab ? tabPng : tagPng;
		if (png == null) {
			png = BadgeArt.encode(BadgeArt.sheet(tab), BadgeArt.sheetWidth(tab), BadgeArt.sheetHeight(tab));
			if (tab) {
				tabPng = png;
			} else {
				tagPng = png;
			}
		}
		return png;
	}

	private void served(boolean tab) {
		if (tab) {
			tabServed = true;
		} else {
			tagServed = true;
		}
	}

	/** The supplier interface: the one interface of a supplier the pack gave out that isn't the JDK's. */
	private void learn(Object supplier) {
		Class<?>[] types = supplier.getClass().getInterfaces();
		if (types.length == 1 && !types[0].getName().startsWith("java.")) {
			for (Method m : types[0].getMethods()) {
				if (m.getParameterTypes().length == 0 && java.lang.reflect.Modifier.isAbstract(m.getModifiers())) {
					supplierType = types[0];
					return;
				}
			}
		}
	}

	private Class<?> supplierType() throws IOException {
		Class<?> t = supplierType;
		if (t == null) {
			throw new IOException("the game's resource supplier type is not known yet");
		}
		return t;
	}

	/** A supplier of {@code png}, or of the patched font read through {@code original}. */
	private Object supplier(final byte[] png, final Object original, final boolean uniform) throws IOException {
		Class<?> type = supplierType();
		return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, new InvocationHandler() {
			@Override
			public Object invoke(Object proxy, Method m, Object[] args) throws Throwable {
				if ((args == null || args.length == 0) && java.lang.reflect.Modifier.isAbstract(m.getModifiers())) {
					if (png != null) {
						return new ByteArrayInputStream(png);
					}
					Object in;
					try {
						in = m.invoke(original);
					} catch (InvocationTargetException e) {
						throw e.getCause();
					}
					return withProviders(in, uniform);
				}
				return objectMethod(proxy, m, args, original);
			}
		});
	}

	/**
	 * Everything a proxy doesn't handle itself: the Object methods, and interface default methods
	 * ({@code BiConsumer.andThen}) which go to the proxied object when there is one. Never throws.
	 */
	private static Object objectMethod(Object proxy, Method m, Object[] args, Object target) throws Throwable {
		String name = m.getName();
		if (name.equals("equals") && args != null && args.length == 1) {
			return proxy == args[0];
		}
		if (name.equals("hashCode") && (args == null || args.length == 0)) {
			return System.identityHashCode(proxy);
		}
		if (name.equals("toString") && (args == null || args.length == 0)) {
			return "ArcticAgent(" + target + ")";
		}
		if (target != null && m.getDeclaringClass().isInstance(target)) {
			try {
				return m.invoke(target, args);
			} catch (InvocationTargetException e) {
				throw e.getCause();
			}
		}
		Class<?> r = m.getReturnType();
		if (!r.isPrimitive() || r == void.class) {
			return null;
		}
		return r == boolean.class ? (Object) Boolean.FALSE : r == char.class ? (Object) Character.valueOf((char) 0)
				: r == long.class ? (Object) Long.valueOf(0) : r == float.class ? (Object) Float.valueOf(0)
				: r == double.class ? (Object) Double.valueOf(0) : r == byte.class ? (Object) Byte.valueOf((byte) 0)
				: r == short.class ? (Object) Short.valueOf((short) 0) : (Object) Integer.valueOf(0);
	}

	/** No badge from here on (names stay plain), said once. */
	void fail(String why) {
		if (off == null) {
			off = why;
			Log.info("badge off: " + why + "; names show without it");
		}
	}
}
