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
 * "vanilla" resource pack) are asked for two more things: its {@code font/default.json} gets two
 * bitmap providers in front, and their textures ({@code textures/font/arctic_agent_badge_*.png},
 * made from the badge masters) are served from the agent. Resource packs keep everything they set;
 * the glyphs are private-use characters no vanilla font has.
 *
 * <p>Glyph = {@link #TAG_BASE} or {@link #TAB_BASE} + {@link BadgeArt#variant}. The name text gets
 * {@code §f glyph §r} in front: white, so the badge keeps its own colours, then the name's own style
 * again.
 */
final class BadgeFont {
	static final char TAG_BASE = '';
	static final char TAB_BASE = '';
	static final String DEFAULT_FONT = "minecraft:font/default.json";
	static final String TAG_SHEET = "arctic_agent_badge_tag";
	static final String TAB_SHEET = "arctic_agent_badge_tab";
	private static final String TEXTURES = "minecraft:textures/font/";
	private static final Charset UTF_8 = Charset.forName("UTF-8");

	/** The game read the patched default font and both sheets: the glyphs exist. */
	private volatile boolean fontPatched;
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

	static char glyph(int variant, boolean tab) {
		return (char) ((tab ? TAB_BASE : TAG_BASE) + variant);
	}

	static boolean isGlyph(char c) {
		return c >= TAG_BASE && c < TAG_BASE + BadgeArt.variants() || c >= TAB_BASE && c < TAB_BASE + BadgeArt.variants();
	}

	/** What goes in front of a name in 1.13+ text. */
	static String prefix(int variant, boolean tab) {
		return "§f" + glyph(variant, tab) + "§r";
	}

	boolean ready() {
		return fontPatched && tagServed && tabServed && off == null;
	}

	/** Why the 1.13+ badge isn't shown (null: it is, or the game hasn't loaded its fonts yet). */
	String why() {
		if (off != null) {
			return off;
		}
		if (!fontPatched) {
			return "the game's default font was not read through a known resource pack shape";
		}
		return !tagServed || !tabServed ? "the badge textures were not asked for" : null;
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
			if (at.equals(DEFAULT_FONT)) {
				return kind == HAS ? result : withProviders(result);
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
			Object out = supplier(png(tab), null);
			served(tab);
			return out;
		} catch (Throwable t) {
			fail("serving the badge font: " + t);
			return result;
		}
	}

	/** 1.19.3+ resource listings: the default font's supplier is wrapped as in {@link #resource}. */
	Object listing(final Object output) {
		if (!(output instanceof BiConsumer) || off != null) {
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
						if (args[0] != null && DEFAULT_FONT.equals(args[0].toString())) {
							supplier = withProviders(supplier);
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

	private Object withProviders(Object result) throws Exception {
		if (result instanceof InputStream) {
			InputStream in = (InputStream) result;
			try {
				return new ByteArrayInputStream(patched(BadgeArt.readAll(in, 1 << 20)));
			} finally {
				in.close();
			}
		}
		if (result == null || result instanceof Boolean || supplierType == null || !supplierType.isInstance(result)) {
			return result;
		}
		return supplier(null, result);
	}

	private byte[] patched(byte[] json) {
		String text = new String(json, UTF_8);
		String out = addProviders(text);
		if (out == null) {
			fail("the game's default font has no provider list");
			return json;
		}
		fontPatched = true;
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
	private Object supplier(final byte[] png, final Object original) throws IOException {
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
					return withProviders(in);
				}
				return objectMethod(proxy, m, args, original != null ? original : this);
			}
		});
	}

	private static Object objectMethod(Object proxy, Method m, Object[] args, Object target) {
		String name = m.getName();
		if (name.equals("equals") && args != null && args.length == 1) {
			return proxy == args[0];
		}
		if (name.equals("hashCode")) {
			return System.identityHashCode(proxy);
		}
		if (name.equals("toString")) {
			return "ArcticAgent(" + target + ")";
		}
		throw new UnsupportedOperationException(name);
	}

	/** No badge from here on (names stay plain), said once. */
	void fail(String why) {
		if (off == null) {
			off = why;
			Log.info("badge off: " + why + "; names show without it");
		}
	}
}
