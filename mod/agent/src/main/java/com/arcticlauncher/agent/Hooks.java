package com.arcticlauncher.agent;

import java.io.DataOutput;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.Charset;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * What the patched game code calls. The patches reach these through {@link System#getProperties()}
 * and {@code java.util.function} types only, which every class loader sees (Fabric's, Forge's and
 * LaunchWrapper's keep the agent's own classes out of sight).
 *
 * <p>Every hook gives back what it was given when anything goes wrong, when the agent was stopped,
 * or when the player has no Arctic look.
 */
final class Hooks {
	/** authlib 1.5-5 {@code getTextures(GameProfile, boolean)}: (result map, profile) → map. */
	static final String TEXTURES = "arctic.agent.hook.textures";
	/** authlib 6+ {@code getPackedTextures(GameProfile)}: (result property, profile) → property. */
	static final String PACKED = "arctic.agent.hook.packed";
	/** authlib 6+ {@code unpackTextures(Property)}: (result textures, property) → textures. */
	static final String UNPACK = "arctic.agent.hook.unpack";
	/** 1.13+ a player name made into chat text for a name tag (and elsewhere): (profile, text class) → name. */
	static final String NAME = "arctic.agent.hook.name";
	/** 1.13+ a player name made into chat text for the player list: (profile, text class) → name. */
	static final String NAME_TAB = "arctic.agent.hook.name.tab";
	/** 1.8.9-1.12.2 font renderer, at the start of drawing or measuring: string → the same string. */
	static final String TEXT = "arctic.agent.hook.text";
	/** 1.8.9-1.12.2 font renderer draw: (x and y as float bits, colour) → x as float bits. */
	static final String DRAW = "arctic.agent.hook.draw";
	/** 1.8.9-1.12.2 font renderer width: width → width. */
	static final String WIDTH = "arctic.agent.hook.width";
	/** 1.16+ string decomposer (every string the font draws or measures): string → string without badge characters not made by the agent. */
	static final String CLEAN = "arctic.agent.hook.clean";
	/** Like {@link #CLEAN} but keeps every index valid: a dropped glyph becomes a space (for code that walks the string by index). */
	static final String CLEAN_SAME = "arctic.agent.hook.clean.same";
	/** Forge's cached {@code Player.displayname}: (cached component or null, player) → the cache, or null when it was made before the badge state was known. */
	static final String DISPLAY = "arctic.agent.hook.displayname";
	/** The game's "may this character be typed or pasted" check (all versions): code point → whether the badge allows it. */
	static final String ALLOWED = "arctic.agent.hook.allowed";
	/** 1.13-1.15 font: string → string (the name's colour after the badge). */
	static final String FLAT = "arctic.agent.hook.flat";
	/** The vanilla resource pack's stream (1.13-1.19.2): (stream, location) → stream. */
	static final String PACK_STREAM = "arctic.agent.hook.pack.stream";
	/** The vanilla resource pack's "has resource" (1.13-1.19.2): (Boolean, location) → Boolean. */
	static final String PACK_HAS = "arctic.agent.hook.pack.has";
	/** The vanilla resource pack's supplier (1.19.3+): (supplier, location) → supplier. */
	static final String PACK_SUPPLIER = "arctic.agent.hook.pack.supplier";
	/** A vanilla resource pack method starts for a location: location → null. */
	static final String PACK_AT = "arctic.agent.hook.pack.at";
	/** The vanilla resource pack's listing (1.19.3+): (output, listed path) → output. */
	static final String PACK_LIST = "arctic.agent.hook.pack.list";
	/** 1.8.9-1.12.2 text being typed is drawn (true) or done (false): Boolean → null. */
	static final String EDITING = "arctic.agent.hook.editing";

	/**
	 * The longest a skin loader thread of authlib 1.5-5 (1.8.9-1.20.1) waits for the Arctic server.
	 * Those versions ask for a player's textures once, so an answer that comes later is only used
	 * after the player comes back: worth a longer wait (the loader threads draw nothing).
	 */
	static final long WAIT_MS = 4000;
	/**
	 * authlib 6+ (1.20.2+) unpacks textures on the game's shared worker threads, which other work
	 * queues behind: they wait less. An answer that comes later is used at the next lookup.
	 */
	static final long SHARED_WAIT_MS = 800;
	private static final int MAX_REMEMBERED = 5000;
	private static final Charset UTF_8 = Charset.forName("UTF-8");

	private final Looks looks;
	private final String server;
	/** Java 8 games: textures through 127.0.0.1 (see {@link LocalTextures}); null otherwise. */
	private final LocalTextures local;
	/** Names seen in profiles → their UUID (the old font hook only sees text). */
	final ConcurrentHashMap<String, UUID> names = new ConcurrentHashMap<String, UUID>();
	/** Packed textures values → the profile they came with (servers copy other players' signed textures). */
	private final ConcurrentHashMap<String, UUID> owners = new ConcurrentHashMap<String, UUID>();
	private final Set<UUID> reported = java.util.Collections.newSetFromMap(new ConcurrentHashMap<UUID, Boolean>());
	/** Text classes → {@link #NOT_TEXT}, {@link #FLAT_TEXT} or {@link #STYLED_TEXT}. */
	private final ConcurrentHashMap<Class<?>, Integer> textClasses = new ConcurrentHashMap<Class<?>, Integer>();
	static final int NOT_TEXT = 0;
	/** 1.13-1.15: drawn as one §-coded string. */
	static final int FLAT_TEXT = 1;
	/** 1.16+: styles kept per part. */
	static final int STYLED_TEXT = 2;
	/**
	 * The 1.8.9-1.12.2 font renderer is hooked: it draws the badge itself, so names going into
	 * (flat) text stay plain there and look as everywhere else in those versions.
	 */
	static volatile boolean oldFontHooked;
	/** The 1.13-1.15 font is hooked: flat text can have the badge with the name's colour after it. */
	static volatile boolean flatFontHooked;
	/** 1.13+: the game's vanilla resource pack is hooked (the badge font can be read through it). */
	static volatile boolean packHooked;
	/** 1.13+: the badge glyphs in the game's font. */
	final BadgeFont font = new BadgeFont();
	/** 1.8.9-1.12.2: the badge drawn with OpenGL. */
	LegacyBadge legacy = new LegacyBadge();
	/** 1.8.9-1.12.2, render thread: the badge variant for the string being drawn or measured, or -1. */
	private int pending = -1;
	private volatile boolean saidOff;
	/** 1.8.9-1.12.2: text fields and signs being drawn, on the render thread (no icon in what is typed). */
	private int editing;
	private final ConcurrentHashMap<ClassLoader, Authlib> authlibs = new ConcurrentHashMap<ClassLoader, Authlib>();
	/** The account the game was started with (null: the launcher didn't say): the UUID Arctic knows it by. */
	private final UUID self;
	private final String selfName;
	/**
	 * Other UUIDs the account has in this game: offline-mode servers (most big "cracked" servers)
	 * give every player, the account too, an offline UUID made from the name, which Arctic doesn't
	 * know for a Microsoft account.
	 */
	/** The UUID the account was last seen with in a world, and the one Presence checked in as. */
	private volatile UUID world;
	private volatile UUID checkedInAs;
	private final Set<UUID> selfAliases = java.util.Collections.newSetFromMap(new ConcurrentHashMap<UUID, Boolean>());

	Hooks(Looks looks, String server) {
		this(looks, server, null);
	}

	Hooks(Looks looks, String server, LocalTextures local) {
		this(looks, server, local, null, null);
	}

	Hooks(Looks looks, String server, LocalTextures local, UUID self, String selfName) {
		this.looks = looks;
		this.server = server;
		this.local = local;
		this.self = selfName != null ? self : null;
		this.selfName = self != null ? selfName : null;
	}

	/**
	 * The UUID to ask Arctic about for a profile: the account's own for the account under another
	 * UUID (same name, as offline-mode servers give it), else the profile's.
	 */
	UUID lookupId(UUID id, String name) {
		if (self == null || id == null) {
			return id;
		}
		boolean mine = id.equals(self) || name != null && name.equalsIgnoreCase(selfName);
		if (mine) {
			// The account's UUID in this world: what Presence checks in as.
			world = id;
		}
		if (id.equals(self)) {
			return id;
		}
		if (mine) {
			if (id.equals(checkedInAs)) {
				// On Arctic as this UUID: the server knows it (and its look) by exactly this one.
				return id;
			}
			if (selfAliases.size() < 64 && selfAliases.add(id)) {
				Log.info("this server gives your account the UUID " + id + " (an offline-mode server?); its Arctic look is asked for as "
						+ self);
			}
			return self;
		}
		return selfAliases.contains(id) && !id.equals(checkedInAs) ? self : id;
	}

	/** The UUID the account has in the world it was last seen in (null: not seen yet, or no account known). */
	UUID worldSelf() {
		return world;
	}

	/**
	 * Arctic was told this account is on Arctic as {@code id}: from now on the server answers {@code arctic: true}
	 * for that UUID, so the account's name is looked up by it (the look still comes with it).
	 */
	void checkedIn(UUID id) {
		if (id == null || selfName == null) {
			return;
		}
		boolean first = !id.equals(checkedInAs);
		checkedInAs = id;
		if (first) {
			names.put(selfName, id);
			looks.refresh(id);
			if (!id.equals(self)) {
				looks.refresh(self);
			}
		}
	}

	/** Where the game downloads a texture from. */
	String textureUrl(String hash) {
		return local != null ? local.url(hash) : Looks.textureUrl(server, hash);
	}

	static void install(final Hooks h) {
		Properties p = System.getProperties();
		p.put(TEXTURES, new BiFunction<Object, Object, Object>() {
			@Override
			public Object apply(Object result, Object profile) {
				return h.textures(result, profile);
			}
		});
		p.put(PACKED, new BiFunction<Object, Object, Object>() {
			@Override
			public Object apply(Object result, Object profile) {
				return h.packed(result, profile);
			}
		});
		p.put(UNPACK, new BiFunction<Object, Object, Object>() {
			@Override
			public Object apply(Object result, Object property) {
				return h.unpack(result, property);
			}
		});
		p.put(NAME, new BiFunction<Object, Object, Object>() {
			@Override
			public Object apply(Object profile, Object textClass) {
				return h.name(profile, textClass, false);
			}
		});
		p.put(NAME_TAB, new BiFunction<Object, Object, Object>() {
			@Override
			public Object apply(Object profile, Object textClass) {
				return h.name(profile, textClass, true);
			}
		});
		p.put(TEXT, new Function<Object, Object>() {
			@Override
			public Object apply(Object text) {
				return h.text(text);
			}
		});
		p.put(DRAW, new java.util.function.LongBinaryOperator() {
			@Override
			public long applyAsLong(long xy, long color) {
				return h.draw(xy, (int) color);
			}
		});
		p.put(WIDTH, new java.util.function.IntUnaryOperator() {
			@Override
			public int applyAsInt(int width) {
				return h.width(width);
			}
		});
		p.put(CLEAN, new Function<Object, Object>() {
			@Override
			public Object apply(Object text) {
				return clean(text);
			}
		});
		p.put(CLEAN_SAME, new Function<Object, Object>() {
			@Override
			public Object apply(Object text) {
				return scrub(text, true);
			}
		});
		p.put(DISPLAY, new BiFunction<Object, Object, Object>() {
			@Override
			public Object apply(Object cached, Object player) {
				return h.displayName(cached, player);
			}
		});
		p.put(ALLOWED, new java.util.function.IntPredicate() {
			@Override
			public boolean test(int c) {
				return allowed(c);
			}
		});
		p.put(FLAT, new Function<Object, Object>() {
			@Override
			public Object apply(Object text) {
				return flat(text);
			}
		});
		p.put(PACK_STREAM, pack(h, BadgeFont.STREAM));
		p.put(PACK_HAS, pack(h, BadgeFont.HAS));
		p.put(PACK_SUPPLIER, pack(h, BadgeFont.SUPPLIER));
		p.put(PACK_AT, new Function<Object, Object>() {
			@Override
			public Object apply(Object location) {
				h.font.at(location);
				return null;
			}
		});
		p.put(PACK_LIST, new BiFunction<Object, Object, Object>() {
			@Override
			public Object apply(Object output, Object path) {
				return Agent.active() ? h.font.listing(output, path) : output;
			}
		});
		p.put(EDITING, new Function<Object, Object>() {
			@Override
			public Object apply(Object start) {
				h.editing(Boolean.TRUE.equals(start));
				return null;
			}
		});
	}

	private static BiFunction<Object, Object, Object> pack(final Hooks h, final int kind) {
		return new BiFunction<Object, Object, Object>() {
			@Override
			public Object apply(Object result, Object location) {
				return Agent.active() ? h.font.resource(result, location != null ? location : h.font.at(), kind) : result;
			}
		};
	}

	// ---- skins and capes --------------------------------------------------------------------

	/** authlib 1.5-5: the textures map of a profile, Arctic's skin and cape put in. */
	Object textures(Object result, Object profile) {
		try {
			if (!Agent.active() || profile == null) {
				return result;
			}
			String name = Profiles.name(profile);
			UUID id = lookupId(Profiles.id(profile), name);
			if (id == null) {
				return result;
			}
			remember(name, id);
			Looks.Look look = looks.get(id, mayWait() ? WAIT_MS : 0);
			if (Log.DEBUG) {
				Log.debug("getTextures " + id + ": " + (look == null ? "not known yet" : look.hasTextures() ? "Arctic look" : "no Arctic look"));
			}
			if (look == null || !look.hasTextures()) {
				return result;
			}
			Authlib a = authlib(profile.getClass().getClassLoader());
			Map<Object, Object> out = new HashMap<Object, Object>();
			if (result instanceof Map) {
				out.putAll((Map<?, ?>) result);
			}
			if (look.skin != null) {
				out.put(a.type("SKIN"), a.texture(textureUrl(look.skin), look.slim));
			}
			if (look.cape != null) {
				out.put(a.type("CAPE"), a.texture(textureUrl(look.cape), false));
			}
			report(id, look);
			return out;
		} catch (Throwable t) {
			Log.problem("textures: " + t);
			return result;
		}
	}

	/**
	 * authlib 6+: the packed textures of a profile. A profile without any (offline accounts and
	 * servers) gets an unsigned, empty stand-in while Arctic may have a look for it, so that
	 * {@link #unpack} runs for it on the skin loader's thread.
	 */
	Object packed(Object result, Object profile) {
		try {
			if (!Agent.active() || profile == null) {
				return result;
			}
			String name = Profiles.name(profile);
			UUID id = lookupId(Profiles.id(profile), name);
			if (id == null) {
				return result;
			}
			remember(name, id);
			Looks.Look look = looks.peek(id);
			if (Log.DEBUG) {
				Log.debug("getPackedTextures " + id + ": " + (result != null ? "has textures" : "none") + ", "
						+ (look == null ? "not known yet" : look.hasTextures() ? "Arctic look" : "no Arctic look"));
			}
			if (result != null) {
				String value = Profiles.value(result);
				if (value != null) {
					if (owners.size() >= MAX_REMEMBERED) {
						owners.clear();
					}
					owners.put(value, id);
				}
				return result;
			}
			if (serverThread() || look != null && !look.hasTextures()) {
				return result;
			}
			Authlib a = authlib(profile.getClass().getClassLoader());
			return a.property("textures", Base64.getEncoder().encodeToString(standIn(id, name).getBytes(UTF_8)));
		} catch (Throwable t) {
			Log.problem("packed textures: " + t);
			return result;
		}
	}

	/**
	 * authlib 6+: textures unpacked (signature and URLs checked by authlib) with Arctic's skin and
	 * cape put in. Arctic's own textures count as signed; anything authlib did not find signed is
	 * dropped when Arctic's are added, so nothing else is passed off as signed.
	 */
	Object unpack(Object result, Object property) {
		try {
			if (!Agent.active() || result == null || property == null) {
				return result;
			}
			String value = Profiles.value(property);
			UUID id = value == null ? null : owners.get(value);
			if (id == null) {
				id = lookupId(payloadProfile(value), null);
			}
			if (id == null) {
				return result;
			}
			Looks.Look look = looks.get(id, mayWait() ? SHARED_WAIT_MS : 0);
			if (Log.DEBUG) {
				Log.debug("unpackTextures " + id + ": " + (look == null ? "not known yet" : look.hasTextures() ? "Arctic look" : "no Arctic look"));
			}
			if (look == null || !look.hasTextures()) {
				return result;
			}
			Authlib a = authlib(result.getClass().getClassLoader());
			boolean signed = a.signed.equals(a.state.invoke(result));
			Object skin = signed ? a.skin.invoke(result) : null;
			Object cape = signed ? a.cape.invoke(result) : null;
			Object elytra = signed ? a.elytra.invoke(result) : null;
			if (look.skin != null) {
				skin = a.texture(textureUrl(look.skin), look.slim);
			}
			if (look.cape != null) {
				cape = a.texture(textureUrl(look.cape), false);
			}
			report(id, look);
			return a.textures.newInstance(skin, cape, elytra, a.signed);
		} catch (Throwable t) {
			Log.problem("unpack textures: " + t);
			return result;
		}
	}

	/** A textures payload with no textures, saying whose it is (read back by {@link #payloadProfile}). */
	static String standIn(UUID id, String name) {
		StringBuilder json = new StringBuilder("{\"timestamp\":0,\"profileId\":\"").append(Looks.compact(id)).append('"');
		if (name != null) {
			json.append(",\"profileName\":\"");
			for (int i = 0; i < name.length(); i++) {
				char c = name.charAt(i);
				if (c == '"' || c == '\\') {
					json.append('\\').append(c);
				} else if (c < 0x20) {
					json.append(String.format("\\u%04x", (int) c));
				} else {
					json.append(c);
				}
			}
			json.append('"');
		}
		return json.append(",\"textures\":{}}").toString();
	}

	/** The profile id inside a packed textures value, or null. */
	static UUID payloadProfile(String value) {
		if (value == null || value.length() > 64 * 1024) {
			return null;
		}
		try {
			Object payload = Json.parse(new String(Base64.getDecoder().decode(value), UTF_8));
			if (payload instanceof Map) {
				Object id = ((Map<?, ?>) payload).get("profileId");
				return id instanceof String ? Looks.uuid((String) id) : null;
			}
		} catch (Exception e) {
			// Not a payload: nothing to add.
		}
		return null;
	}

	private void report(UUID id, Looks.Look look) {
		if (reported.size() < MAX_REMEMBERED && reported.add(id)) {
			Log.player("using Arctic " + (look.skin != null ? "skin" : "") + (look.skin != null && look.cape != null ? " and " : "")
					+ (look.cape != null ? "cape" : "") + " for " + id);
		}
	}

	// ---- the Arctic icon ----------------------------------------------------------------------

	/**
	 * 1.13+: a player's name as it goes into chat text; the badge glyph in front for Arctic players
	 * ({@code tab}: player list size), on the render thread only.
	 */
	Object name(Object profile, Object textClass, boolean tab) {
		String name = null;
		try {
			name = Profiles.name(profile);
			if (name == null || !Agent.active() || !onRenderThread() || !(textClass instanceof Class)) {
				return name;
			}
			int kind = textKind((Class<?>) textClass);
			if (kind == NOT_TEXT) {
				return name;
			}
			UUID id = lookupId(Profiles.id(profile), name);
			remember(name, id);
			if (kind == FLAT_TEXT && (oldFontHooked || !flatFontHooked)) {
				return name;
			}
			Looks.Look look = looks.peek(id);
			if (look == null || !look.arctic) {
				return name;
			}
			if (!font.ready()) {
				off(font.why());
				return name;
			}
			return BadgeFont.prefix(look.badge, tab) + name;
		} catch (Throwable t) {
			return name;
		}
	}

	/**
	 * Text that anyone else could have written (chat, signs, books, anvil names, MOTDs, team and
	 * scoreboard names, a name with odd characters) must not show the Arctic badge: the badge glyphs
	 * are private-use characters of the shared font, so every string the game's font draws or
	 * measures goes through here first. A glyph stays only right after {@link BadgeFont#MARKER}
	 * (compared exactly, case-sensitive), which is how {@link BadgeFont#prefix} (the only thing that
	 * adds one) writes it and which no one outside this process knows; every other badge character
	 * (also after a plain or upper-case {@code §f}) is dropped. The same string is
	 * returned when there is nothing to drop (no allocation per frame).
	 */
	static Object clean(Object text) {
		return scrub(text, false);
	}

	/** {@link #clean}; with {@code keepLength} a glyph that is not ours becomes a space instead of going, so indices into the string stay valid. */
	static Object scrub(Object text, boolean keepLength) {
		if (!(text instanceof String) || !Agent.active()) {
			return text;
		}
		try {
			String s = (String) text;
			int n = s.length();
			int i = 0;
			while (i < n && !BadgeFont.isGlyph(s.charAt(i))) {
				i++;
			}
			if (i == n) {
				return text;
			}
			StringBuilder out = null;
			for (; i < n; i++) {
				char c = s.charAt(i);
				if (BadgeFont.isGlyph(c) && !afterMarker(s, i)) {
					if (out == null) {
						out = new StringBuilder(n).append(s, 0, i);
					}
					if (keepLength) {
						out.append(' ');
					}
				} else if (out != null) {
					out.append(c);
				}
			}
			return out == null ? text : out.toString();
		} catch (Throwable t) {
			return text;
		}
	}

	private static final String[] ALL = {TEXTURES, PACKED, UNPACK, NAME, NAME_TAB, TEXT, DRAW, WIDTH, CLEAN, CLEAN_SAME, DISPLAY, ALLOWED, FLAT,
			PACK_STREAM, PACK_HAS, PACK_SUPPLIER, PACK_AT, PACK_LIST, EDITING};

	/**
	 * Whether every hook the transformed code calls is there. Patched code reads its hooks without a
	 * null check (a branch would need stack map frames), so the transformer changes nothing unless
	 * they all are: a missing hook means "no change", not an exception on every keystroke or draw.
	 */
	static boolean present() {
		java.util.Properties p = System.getProperties();
		for (String key : ALL) {
			if (p.get(key) == null) {
				return false;
			}
		}
		return true;
	}

	// ---- Forge's cached display name ------------------------------------------------------------

	/** Player → whether the badge was known when its cached display name was made (render thread). */
	private final Map<Object, Boolean> stamps = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<Object, Boolean>());
	private final ClassValue<java.lang.reflect.Field> profileFields = new ClassValue<java.lang.reflect.Field>() {
		@Override
		protected java.lang.reflect.Field computeValue(Class<?> c) {
			for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
				for (java.lang.reflect.Field f : k.getDeclaredFields()) {
					if (!java.lang.reflect.Modifier.isStatic(f.getModifiers()) && f.getType().getName().equals("com.mojang.authlib.GameProfile")) {
						try {
							f.setAccessible(true);
							return f;
						} catch (Throwable t) {
							return null;
						}
					}
				}
			}
			return null;
		}
	};

	/**
	 * Forge keeps {@code Player.getDisplayName()} in a field, filled once from {@code getName()} (where
	 * the badge is added): a name made before the Arctic lookup answered stayed plain for good. Called
	 * at the start of that method: the cache is emptied (null) when the badge became known after it
	 * was made, so it is made again, once, through {@code getName()}. Nothing else is touched, and
	 * the badge is only ever added in {@code getName()}, so it can't show twice.
	 */
	Object displayName(Object cached, Object player) {
		try {
			if (!Agent.active() || player == null || !onRenderThread()) {
				return cached;
			}
			boolean known = badgeKnown(player);
			Boolean stamp = stamps.get(player);
			if (cached == null) {
				stamps.put(player, known);
				return null;
			}
			if ((stamp != null && stamp) == known) {
				return cached;
			}
			stamps.put(player, known);
			once("badge: display name made again for a player whose badge is " + (known ? "known now" : "gone"));
			return null;
		} catch (Throwable t) {
			return cached;
		}
	}

	private final Set<String> said = java.util.Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

	private void once(String line) {
		if (said.size() < 20 && said.add(line)) {
			Log.info(line);
		}
	}

	/** Whether {@link #name} would put the badge in front of this player's name now. */
	private boolean badgeKnown(Object player) throws Exception {
		java.lang.reflect.Field f = profileFields.get(player.getClass());
		Object profile = f == null ? null : f.get(player);
		if (profile == null) {
			return false;
		}
		String name = Profiles.name(profile);
		UUID id = lookupId(Profiles.id(profile), name);
		if (id == null) {
			return false;
		}
		Looks.Look look = looks.peek(id);
		return look != null && look.arctic && font.ready();
	}

	/** Whether the text right before index {@code at} ends with the session marker. */
	private static boolean afterMarker(String s, int at) {
		String m = BadgeFont.MARKER;
		int start = at - m.length();
		return start >= 0 && s.regionMatches(start, m, 0, m.length());
	}

	/** Whether a typed or pasted character is accepted: not one of the badge's (when the agent is on). */
	static boolean allowed(int c) {
		return c > 0xffff || !BadgeFont.isGlyph((char) c) || !Agent.active();
	}

	/**
	 * 1.13-1.15 flat text resets to the drawing colour at {@code §r}, which would also wipe a team
	 * colour given before the name: the reset after a badge becomes the codes in force before it.
	 */
	static Object flat(Object text) {
		text = clean(text);
		if (!(text instanceof String)) {
			return text;
		}
		String s = (String) text;
		// Most strings have no badge: found out without allocating anything.
		boolean badge = false;
		for (int i = 0, n = s.length(); i < n; i++) {
			if (BadgeFont.isGlyph(s.charAt(i))) {
				badge = true;
				break;
			}
		}
		if (!badge) {
			return text;
		}
		try {
			StringBuilder out = null;
			char color = 0;
			StringBuilder formats = new StringBuilder();
			for (int i = 0; i + 1 < s.length(); i++) {
				char c = s.charAt(i);
				if (c != '§') {
					continue;
				}
				String m = BadgeFont.MARKER;
				int g = i + m.length();
				if (s.startsWith(m, i) && g + 2 < s.length() && BadgeFont.isGlyph(s.charAt(g)) && s.charAt(g + 1) == '§'
						&& Character.toLowerCase(s.charAt(g + 2)) == 'r') {
					if (color != 0 || formats.length() > 0) {
						if (out == null) {
							out = new StringBuilder(s);
						}
						String restore = (color != 0 ? "§" + color : "§r") + formats;
						int offset = out.length() - s.length();
						out.replace(g + 1 + offset, g + 3 + offset, restore);
					}
					i = g + 2;
					continue;
				}
				char code = Character.toLowerCase(s.charAt(i + 1));
				if (code >= '0' && code <= '9' || code >= 'a' && code <= 'f') {
					color = code;
					formats.setLength(0);
				} else if (code == 'r') {
					color = 0;
					formats.setLength(0);
				} else if (code >= 'k' && code <= 'o') {
					formats.append('§').append(code);
				}
				i++;
			}
			return out == null ? text : out.toString();
		} catch (Throwable t) {
			return text;
		}
	}

	/** 1.8.9-1.12.2: a string about to be measured or drawn; notes the badge if it's an Arctic player's name. */
	Object text(Object text) {
		text = clean(text);
		if (!onRenderThread()) {
			return text;
		}
		pending = -1;
		try {
			if (!(text instanceof String) || names.isEmpty() || !Agent.active()) {
				return text;
			}
			String s = (String) text;
			if (s.length() > 64 || editing > 0) {
				return text;
			}
			UUID id = match(s, names);
			if (id == null) {
				return text;
			}
			Looks.Look look = looks.peek(id);
			if (look == null) {
				// Not answered yet: the usual picture is made ready meanwhile, off the render thread.
				legacy.warm(0);
				return text;
			}
			if (!look.arctic) {
				return text;
			}
			if (!legacy.usable()) {
				off(legacy.why());
				return text;
			}
			legacy.warm(look.badge);
			pending = look.badge;
		} catch (Throwable t) {
			pending = -1;
		}
		return text;
	}

	/** 1.8.9-1.12.2 draw: the badge at the text's origin, and the text's new x after it (float bits in, float bits out). */
	long draw(long xy, int color) {
		if (!onRenderThread()) {
			return xy >>> 32;
		}
		int badge = pending;
		pending = -1;
		float x = Float.intBitsToFloat((int) (xy >>> 32));
		if (badge < 0) {
			return xy >>> 32;
		}
		try {
			boolean tab = !legacy.world();
			legacy.draw(badge, x, Float.intBitsToFloat((int) xy), color, tab);
			if (!legacy.usable()) {
				return xy >>> 32;
			}
			return Float.floatToRawIntBits(x + BadgeArt.advance(tab)) & 0xffffffffL;
		} catch (Throwable t) {
			return xy >>> 32;
		}
	}

	/** 1.8.9-1.12.2 width: with room for the badge when the string measured is an Arctic player's name. */
	int width(int width) {
		if (!onRenderThread()) {
			return width;
		}
		int badge = pending;
		pending = -1;
		if (badge < 0) {
			return width;
		}
		try {
			boolean tab = !legacy.world();
			return legacy.usable() ? width + BadgeArt.advance(tab) : width;
		} catch (Throwable t) {
			return width;
		}
	}

	private void off(String why) {
		if (!saidOff && why != null) {
			saidOff = true;
			Log.info("badge: not shown (" + why + ")");
		}
	}

	/** 1.8.9-1.12.2: a text field or sign starts (true) or ends (false) being drawn. */
	void editing(boolean start) {
		if (!onRenderThread()) {
			return;
		}
		if (start) {
			editing++;
		} else if (editing > 0) {
			editing--;
		}
	}

	/**
	 * The player a drawn string names: the whole string without formatting codes, or one of at most
	 * three words of it (team prefixes and suffixes), never chat lines ({@code <name>}, {@code name:}).
	 */
	static UUID match(String text, Map<String, UUID> names) {
		String plain = strip(text).trim();
		UUID id = names.get(plain);
		if (id != null || plain.isEmpty()) {
			return id;
		}
		if (plain.indexOf(':') >= 0 || plain.indexOf('<') >= 0 || plain.indexOf('>') >= 0) {
			return null;
		}
		String[] words = plain.split(" +");
		if (words.length > 3) {
			return null;
		}
		for (String w : words) {
			id = names.get(w);
			if (id != null) {
				return id;
			}
		}
		return null;
	}

	/** Without § formatting codes. */
	static String strip(String s) {
		if (s.indexOf('§') < 0) {
			return s;
		}
		StringBuilder out = new StringBuilder(s.length());
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c == '§') {
				i++;
			} else {
				out.append(c);
			}
		}
		return out.toString();
	}

	/** Whether a class the name is handed to is chat text (see {@link #textKind}). */
	boolean isTextClass(Class<?> c) {
		return textKind(c) != NOT_TEXT;
	}

	/**
	 * What a class the name is handed to is: chat text has {@code getSiblings()}, NBT strings write
	 * to a {@code DataOutput} (player heads picked in creative put the name into NBT that goes to the
	 * server: that must stay the plain name). Text of 1.16+ can be visited part by part
	 * ({@code FormattedText.visit}, returning an {@code Optional}); 1.13-1.15 text has no such method.
	 */
	int textKind(Class<?> c) {
		Integer known = textClasses.get(c);
		if (known != null) {
			return known;
		}
		boolean list = false;
		boolean nbt = false;
		boolean styled = false;
		try {
			for (Method m : c.getMethods()) {
				Class<?>[] params = m.getParameterTypes();
				if (params.length == 0 && m.getReturnType() == List.class) {
					list = true;
				}
				if (m.getReturnType() == Optional.class) {
					styled = true;
				}
				for (Class<?> p : params) {
					if (p == DataOutput.class) {
						nbt = true;
					}
				}
			}
		} catch (Throwable t) {
			nbt = true;
		}
		int kind = list && !nbt ? (styled ? STYLED_TEXT : FLAT_TEXT) : NOT_TEXT;
		textClasses.put(c, kind);
		if (kind != NOT_TEXT) {
			Log.info("badge: player names in " + c.getName() + " get the Arctic badge glyph (on the render thread"
					+ (kind == FLAT_TEXT ? ", flat text" : "") + ")");
		}
		return kind;
	}

	private void remember(String name, UUID id) {
		if (name == null || id == null) {
			return;
		}
		if (names.size() >= MAX_REMEMBERED) {
			names.clear();
		}
		names.put(name, id);
	}

	// ---- threads ------------------------------------------------------------------------------

	/** The game's main (render) thread: 1.14+ "Render thread", older "Client thread". */
	static boolean onRenderThread() {
		String n = Thread.currentThread().getName();
		return n.equals("Render thread") || n.equals("Client thread");
	}

	private static boolean serverThread() {
		return Thread.currentThread().getName().equals("Server thread");
	}

	/** Skin loader threads may wait a moment for the Arctic server; the render, server and network threads never. */
	boolean mayWait() {
		if (onRenderThread() || serverThread()) {
			return false;
		}
		String n = Thread.currentThread().getName();
		return !n.startsWith("Netty") && !n.startsWith("IO-Worker");
	}

	// ---- authlib, by reflection ---------------------------------------------------------------

	private Authlib authlib(ClassLoader loader) throws Exception {
		ClassLoader key = loader != null ? loader : ClassLoader.getSystemClassLoader();
		Authlib a = authlibs.get(key);
		if (a == null) {
			a = new Authlib(key);
			authlibs.put(key, a);
		}
		return a;
	}

	/** The authlib types the game has, from its own class loader (the agent links against none). */
	static final class Authlib {
		final ClassLoader loader;
		final Constructor<?> texture;
		final Class<?> property;
		/** authlib 6+ only: */
		Constructor<?> textures;
		Object signed;
		Method skin;
		Method cape;
		Method elytra;
		Method state;

		Authlib(ClassLoader loader) throws Exception {
			this.loader = loader;
			texture = Class.forName("com.mojang.authlib.minecraft.MinecraftProfileTexture", false, loader)
					.getConstructor(String.class, Map.class);
			property = Class.forName("com.mojang.authlib.properties.Property", false, loader);
			try {
				Class<?> t = Class.forName("com.mojang.authlib.minecraft.MinecraftProfileTextures", false, loader);
				Class<?> s = Class.forName("com.mojang.authlib.SignatureState", false, loader);
				textures = t.getConstructor(texture.getDeclaringClass(), texture.getDeclaringClass(), texture.getDeclaringClass(), s);
				signed = s.getField("SIGNED").get(null);
				skin = t.getMethod("skin");
				cape = t.getMethod("cape");
				elytra = t.getMethod("elytra");
				state = t.getMethod("signatureState");
			} catch (ClassNotFoundException old) {
				// authlib 1.5-5: textures are a map.
			}
		}

		@SuppressWarnings({"unchecked", "rawtypes"})
		Object type(String name) throws Exception {
			Class<?> type = Class.forName("com.mojang.authlib.minecraft.MinecraftProfileTexture$Type", false, loader);
			return Enum.valueOf((Class) type, name);
		}

		Object texture(String url, boolean slim) throws Exception {
			Map<String, String> metadata = null;
			if (slim) {
				metadata = new HashMap<String, String>();
				metadata.put("model", "slim");
			}
			return texture.newInstance(url, metadata);
		}

		Object property(String name, String value) throws Exception {
			return property.getConstructor(String.class, String.class).newInstance(name, value);
		}
	}

	/** GameProfile and Property accessors of every authlib (getters before 1.21.9, record accessors after). */
	static final class Profiles {
		private static final ClassValue<Method> ID = accessor("getId", "id");
		private static final ClassValue<Method> NAME = accessor("getName", "name");
		private static final ClassValue<Method> VALUE = accessor("getValue", "value");

		private Profiles() {}

		static UUID id(Object profile) throws Exception {
			Object id = call(ID, profile);
			return id instanceof UUID ? (UUID) id : null;
		}

		static String name(Object profile) throws Exception {
			Object name = call(NAME, profile);
			return name instanceof String ? (String) name : null;
		}

		static String value(Object property) throws Exception {
			Object value = call(VALUE, property);
			return value instanceof String ? (String) value : null;
		}

		private static Object call(ClassValue<Method> method, Object target) throws Exception {
			Method m = method.get(target.getClass());
			return m == null ? null : m.invoke(target);
		}

		private static ClassValue<Method> accessor(final String getter, final String record) {
			return new ClassValue<Method>() {
				@Override
				protected Method computeValue(Class<?> c) {
					try {
						return c.getMethod(getter);
					} catch (NoSuchMethodException e) {
						try {
							return c.getMethod(record);
						} catch (NoSuchMethodException e2) {
							return null;
						}
					}
				}
			};
		}
	}
}
