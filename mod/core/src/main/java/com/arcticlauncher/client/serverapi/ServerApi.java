package com.arcticlauncher.client.serverapi;

import com.arcticlauncher.client.notice.Notices;
import com.arcticlauncher.client.waypoints.Waypoint;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Arctic Server API ({@code arctic:api}, JSON v1) and shared runtime state for server-driven
 * mod restrictions, temporary waypoints, custom cooldowns, teammate markers, notifications,
 * and Rich Presence overrides. Automatically cleared whenever the player leaves a server.
 */
public final class ServerApi {
	public static final int PROTOCOL_VERSION = 1;
	public static final String CHANNEL = "arctic:api";
	public static final String APOLLO_CHANNEL = "lunar:apollo";

	private static final int MAX_WAYPOINTS = 64;
	private static final int MAX_COOLDOWNS = 32;
	private static final int MAX_TEAMMATES = 64;
	private static final long NOTIFY_WINDOW_MS = 1000L;
	private static final int MAX_NOTIFIES_PER_SEC = 3;

	public static final class ServerCooldown {
		public final String id;
		public final String label;
		public final long endsAtMs;
		public final long durationMs;

		ServerCooldown(String id, String label, long durationMs, long nowMs) {
			this.id = id;
			this.label = label;
			this.durationMs = Math.max(1L, durationMs);
			this.endsAtMs = nowMs + this.durationMs;
		}

		public long remainingMs(long nowMs) {
			return Math.max(0L, endsAtMs - nowMs);
		}
	}

	private static final Set<String> DISABLED_MODS = new LinkedHashSet<>();
	private static final Map<String, Waypoint> WAYPOINTS = new LinkedHashMap<>();
	private static final Map<String, ServerCooldown> COOLDOWNS = new LinkedHashMap<>();
	private static final Map<String, Waypoint> TEAMMATES = new LinkedHashMap<>();
	private static volatile String presenceDetails;
	private static volatile String presenceState;
	private static long notifyWindowStart;
	private static int notifyWindowCount;

	private ServerApi() {}

	/** Clears all server-pushed state (called on disconnect / world change). */
	public static synchronized void reset() {
		DISABLED_MODS.clear();
		WAYPOINTS.clear();
		COOLDOWNS.clear();
		TEAMMATES.clear();
		presenceDetails = null;
		presenceState = null;
	}

	/** Handles a raw JSON payload received on {@code arctic:api}. */
	public static void handleJson(byte[] data) {
		if (data == null || data.length == 0) {
			return;
		}
		try {
			String text = new String(data, StandardCharsets.UTF_8).trim();
			if (text.isEmpty() || text.charAt(0) != '{') {
				return;
			}
			JsonElement parsed = new JsonParser().parse(text);
			if (!parsed.isJsonObject()) {
				return;
			}
			handleObject(parsed.getAsJsonObject());
		} catch (Throwable ignored) {
			// Malformed server payload must never crash the client.
		}
	}

	/** Handles a raw Protobuf payload received on {@code lunar:apollo}. */
	public static void handleApollo(byte[] data) {
		ApolloCompat.handle(data);
	}

	static void handleObject(JsonObject obj) {
		String type = str(obj, "type");
		if (type == null) {
			return;
		}
		switch (type.toLowerCase(Locale.ROOT)) {
			case "mods":
				handleMods(obj);
				break;
			case "waypoint_add":
				addWaypoint(
						str(obj, "id"),
						str(obj, "name"),
						dbl(obj, "x", 0),
						dbl(obj, "y", 64),
						dbl(obj, "z", 0),
						str(obj, "dim"),
						parseColor(obj.get("color"), 0xFF7DD3FC));
				break;
			case "waypoint_remove":
				removeWaypoint(str(obj, "id"));
				break;
			case "waypoint_clear":
				clearWaypoints();
				break;
			case "cooldown_add":
				addCooldown(str(obj, "id"), str(obj, "label"), lng(obj, "duration_ms", 0));
				break;
			case "cooldown_remove":
				removeCooldown(str(obj, "id"));
				break;
			case "cooldown_clear":
				clearCooldowns();
				break;
			case "teams_update":
				handleTeams(obj);
				break;
			case "teams_clear":
				clearTeammates();
				break;
			case "notify":
				notifyPlayer(str(obj, "title"), str(obj, "message"));
				break;
			case "presence":
				setPresence(str(obj, "details"), str(obj, "state"));
				break;
			case "reset":
				reset();
				break;
			default:
				break;
		}
	}

	private static void handleMods(JsonObject obj) {
		List<String> newlyDisabled = new ArrayList<>();
		synchronized (ServerApi.class) {
			if (bool(obj, "reset")) {
				DISABLED_MODS.clear();
			}
			JsonArray dis = arr(obj, "disable");
			if (dis != null) {
				for (JsonElement e : dis) {
					if (e.isJsonPrimitive()) {
						String id = normalizeMod(e.getAsString());
						if (!id.isEmpty() && DISABLED_MODS.add(id)) {
							newlyDisabled.add(id);
						}
					}
				}
			}
			JsonArray en = arr(obj, "enable");
			if (en != null) {
				for (JsonElement e : en) {
					if (e.isJsonPrimitive()) {
						DISABLED_MODS.remove(normalizeMod(e.getAsString()));
					}
				}
			}
		}
		if (!newlyDisabled.isEmpty()) {
			notifyPlayer("Server Mod Rules", "Disabled: " + String.join(", ", newlyDisabled));
		}
	}

	private static void handleTeams(JsonObject obj) {
		JsonArray members = arr(obj, "members");
		if (members == null) {
			return;
		}
		Map<String, Waypoint> next = new LinkedHashMap<>();
		for (JsonElement e : members) {
			if (!e.isJsonObject() || next.size() >= MAX_TEAMMATES) {
				continue;
			}
			JsonObject m = e.getAsJsonObject();
			String id = str(m, "uuid");
			if (id == null || id.isEmpty()) {
				id = str(m, "name");
			}
			if (id == null || id.isEmpty()) {
				continue;
			}
			String name = str(m, "name");
			Waypoint w = new Waypoint();
			w.name = (name != null && !name.isEmpty()) ? name : "Teammate";
			w.x = (int) Math.floor(dbl(m, "x", 0));
			w.y = (int) Math.floor(dbl(m, "y", 64));
			w.z = (int) Math.floor(dbl(m, "z", 0));
			w.dim = normalizeDim(str(m, "dim"));
			w.color = parseColor(m.get("color"), 0xFF86EFAC);
			next.put(id, w);
		}
		synchronized (ServerApi.class) {
			TEAMMATES.clear();
			TEAMMATES.putAll(next);
		}
	}

	public static synchronized void setModDisabled(String modId, boolean disabled) {
		String id = normalizeMod(modId);
		if (id.isEmpty()) {
			return;
		}
		if (disabled) {
			DISABLED_MODS.add(id);
		} else {
			DISABLED_MODS.remove(id);
		}
	}

	public static synchronized boolean isModDisabled(String modId) {
		return modId != null && DISABLED_MODS.contains(normalizeMod(modId));
	}

	public static synchronized Set<String> disabledMods() {
		return DISABLED_MODS.isEmpty() ? Collections.emptySet() : new LinkedHashSet<>(DISABLED_MODS);
	}

	public static synchronized void addWaypoint(String id, String name, double x, double y, double z, String dim, int argb) {
		if ((id == null || id.isEmpty()) && (name == null || name.isEmpty())) {
			return;
		}
		String key = (id != null && !id.isEmpty()) ? id : name;
		if (!WAYPOINTS.containsKey(key) && WAYPOINTS.size() >= MAX_WAYPOINTS) {
			return;
		}
		Waypoint w = new Waypoint();
		w.name = (name != null && !name.isEmpty()) ? name : key;
		w.x = (int) Math.floor(x);
		w.y = (int) Math.floor(y);
		w.z = (int) Math.floor(z);
		w.dim = normalizeDim(dim);
		w.color = (argb & 0xFF000000) == 0 ? (0xFF000000 | argb) : argb;
		WAYPOINTS.put(key, w);
	}

	public static synchronized void removeWaypoint(String id) {
		if (id != null) {
			WAYPOINTS.remove(id);
		}
	}

	public static synchronized void clearWaypoints() {
		WAYPOINTS.clear();
	}

	/** Active server waypoints + teammate markers in {@code dim}. */
	public static synchronized List<Waypoint> waypointsIn(String dim) {
		if (WAYPOINTS.isEmpty() && TEAMMATES.isEmpty()) {
			return Collections.emptyList();
		}
		List<Waypoint> out = new ArrayList<>();
		for (Waypoint w : WAYPOINTS.values()) {
			if (w.dim == null || w.dim.isEmpty() || w.dim.equals(dim)) {
				out.add(w);
			}
		}
		for (Waypoint w : TEAMMATES.values()) {
			if (w.dim == null || w.dim.isEmpty() || w.dim.equals(dim)) {
				out.add(w);
			}
		}
		return out;
	}

	public static synchronized void addCooldown(String id, String label, long durationMs) {
		if ((id == null || id.isEmpty()) && (label == null || label.isEmpty())) {
			return;
		}
		if (durationMs <= 0) {
			removeCooldown(id != null ? id : label);
			return;
		}
		String key = (id != null && !id.isEmpty()) ? id : label;
		if (!COOLDOWNS.containsKey(key) && COOLDOWNS.size() >= MAX_COOLDOWNS) {
			return;
		}
		String text = (label != null && !label.isEmpty()) ? label : key;
		COOLDOWNS.put(key, new ServerCooldown(key, text, durationMs, System.currentTimeMillis()));
	}

	public static synchronized void removeCooldown(String id) {
		if (id != null) {
			COOLDOWNS.remove(id);
		}
	}

	public static synchronized void clearCooldowns() {
		COOLDOWNS.clear();
	}

	public static synchronized List<ServerCooldown> activeCooldowns() {
		if (COOLDOWNS.isEmpty()) {
			return Collections.emptyList();
		}
		long now = System.currentTimeMillis();
		List<ServerCooldown> out = new ArrayList<>();
		COOLDOWNS.values().removeIf(c -> c.endsAtMs <= now);
		out.addAll(COOLDOWNS.values());
		return out;
	}

	public static synchronized void setTeammates(Map<String, Waypoint> members) {
		TEAMMATES.clear();
		if (members != null) {
			int n = 0;
			for (Map.Entry<String, Waypoint> e : members.entrySet()) {
				if (n++ >= MAX_TEAMMATES) break;
				TEAMMATES.put(e.getKey(), e.getValue());
			}
		}
	}

	public static synchronized void clearTeammates() {
		TEAMMATES.clear();
	}

	public static void notifyPlayer(String title, String message) {
		if ((title == null || title.isEmpty()) && (message == null || message.isEmpty())) {
			return;
		}
		synchronized (ServerApi.class) {
			long now = System.currentTimeMillis();
			if (now - notifyWindowStart >= NOTIFY_WINDOW_MS) {
				notifyWindowStart = now;
				notifyWindowCount = 0;
			}
			if (notifyWindowCount >= MAX_NOTIFIES_PER_SEC) {
				return;
			}
			notifyWindowCount++;
		}
		Notices.post(
				title != null && !title.isEmpty() ? title : "Server",
				message != null ? message : "");
	}

	public static void setPresence(String details, String state) {
		presenceDetails = (details != null && !details.trim().isEmpty()) ? details.trim() : null;
		presenceState = (state != null && !state.trim().isEmpty()) ? state.trim() : null;
	}

	public static String presenceDetails() {
		return presenceDetails;
	}

	public static String presenceState() {
		return presenceState;
	}

	static String normalizeMod(String raw) {
		if (raw == null) return "";
		String s = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
		switch (s) {
			case "snaplook":
			case "freelook":
			case "perspective":
				return "freelook";
			case "tnt":
			case "tnttimer":
			case "tnt_countdown":
				return "tnt_timer";
			case "hitbox":
			case "hitboxes":
				return "hitboxes";
			case "waypoint":
			case "waypoints":
				return "waypoints";
			case "teamview":
			case "team_view":
				return "team_view";
			case "armorhider":
			case "armor_hider":
				return "armor_hider";
			case "fullbright":
			case "brightness":
				return "fullbright";
			default:
				return s;
		}
	}

	static String normalizeDim(String raw) {
		if (raw == null || raw.trim().isEmpty()) {
			return "";
		}
		String s = raw.trim().toLowerCase(Locale.ROOT);
		if ("world".equals(s) || "overworld".equals(s)) return "minecraft:overworld";
		if ("world_nether".equals(s) || "nether".equals(s) || "the_nether".equals(s)) return "minecraft:the_nether";
		if ("world_the_end".equals(s) || "end".equals(s) || "the_end".equals(s)) return "minecraft:the_end";
		return s;
	}

	private static int parseColor(JsonElement e, int fallback) {
		if (e == null || e.isJsonNull()) return fallback;
		try {
			if (e.isJsonPrimitive()) {
				if (e.getAsJsonPrimitive().isNumber()) {
					int v = e.getAsInt();
					return (v & 0xFF000000) == 0 ? (0xFF000000 | v) : v;
				}
				String s = e.getAsString().trim();
				if (s.startsWith("#")) s = s.substring(1);
				if (s.startsWith("0x") || s.startsWith("0X")) s = s.substring(2);
				int v = (int) Long.parseLong(s, 16);
				return s.length() <= 6 ? (0xFF000000 | v) : v;
			}
		} catch (Exception ignored) {
		}
		return fallback;
	}

	private static String str(JsonObject o, String k) {
		JsonElement e = o.get(k);
		return (e != null && e.isJsonPrimitive()) ? e.getAsString() : null;
	}

	private static double dbl(JsonObject o, String k, double def) {
		JsonElement e = o.get(k);
		try { return (e != null && e.isJsonPrimitive()) ? e.getAsDouble() : def; } catch (Exception ex) { return def; }
	}

	private static long lng(JsonObject o, String k, long def) {
		JsonElement e = o.get(k);
		try { return (e != null && e.isJsonPrimitive()) ? e.getAsLong() : def; } catch (Exception ex) { return def; }
	}

	private static boolean bool(JsonObject o, String k) {
		JsonElement e = o.get(k);
		try { return e != null && e.isJsonPrimitive() && e.getAsBoolean(); } catch (Exception ex) { return false; }
	}

	private static JsonArray arr(JsonObject o, String k) {
		JsonElement e = o.get(k);
		return (e != null && e.isJsonArray()) ? e.getAsJsonArray() : null;
	}
}
