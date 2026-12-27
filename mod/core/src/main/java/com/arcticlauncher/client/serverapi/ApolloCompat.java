package com.arcticlauncher.client.serverapi;

import com.arcticlauncher.client.waypoints.Waypoint;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Zero-dependency read-only Protobuf wire decoder for Lunar Client Apollo ({@code lunar:apollo}).
 * Decodes {@code google.protobuf.Any} envelopes for Waypoints, Cooldowns, Notifications, Teams,
 * and Mod Settings so Arctic Client integrates out of the box with servers already running Apollo.
 */
final class ApolloCompat {
	private static final String PREFIX = "type.googleapis.com/lunarclient.apollo.";

	private ApolloCompat() {}

	static void handle(byte[] data) {
		if (data == null || data.length < 4) {
			return;
		}
		try {
			Wire any = new Wire(data);
			String typeUrl = null;
			byte[] value = null;
			while (any.hasMore()) {
				int tag = any.varint32();
				int field = tag >>> 3;
				int wireType = tag & 7;
				if (field == 1 && wireType == 2) {
					typeUrl = any.string();
				} else if (field == 2 && wireType == 2) {
					value = any.bytes();
				} else {
					any.skip(wireType);
				}
			}
			if (typeUrl == null || !typeUrl.startsWith(PREFIX)) {
				return;
			}
			String msg = typeUrl.substring(PREFIX.length());
			Wire body = new Wire(value != null ? value : new byte[0]);
			switch (msg) {
				case "waypoint.v1.DisplayWaypointMessage":
					decodeDisplayWaypoint(body);
					break;
				case "waypoint.v1.RemoveWaypointMessage":
					decodeRemoveWaypoint(body);
					break;
				case "waypoint.v1.ResetWaypointsMessage":
					ServerApi.clearWaypoints();
					break;
				case "cooldown.v1.DisplayCooldownMessage":
					decodeDisplayCooldown(body);
					break;
				case "cooldown.v1.RemoveCooldownMessage":
					decodeRemoveCooldown(body);
					break;
				case "cooldown.v1.ResetCooldownsMessage":
					ServerApi.clearCooldowns();
					break;
				case "notification.v1.DisplayNotificationMessage":
					decodeNotification(body);
					break;
				case "team.v1.UpdateTeamMembersMessage":
					decodeTeamMembers(body);
					break;
				case "team.v1.ResetTeamMembersMessage":
					ServerApi.clearTeammates();
					break;
				case "modsetting.v1.OverrideModSettingMessage":
					decodeModSetting(body);
					break;
				default:
					break;
			}
		} catch (Throwable ignored) {
			// Never crash on unknown or newer Apollo protobuf messages.
		}
	}

	private static void decodeDisplayWaypoint(Wire w) {
		String name = null;
		String dim = "";
		double x = 0, y = 64, z = 0;
		int color = 0xFF7DD3FC;
		while (w.hasMore()) {
			int tag = w.varint32();
			int field = tag >>> 3;
			int wt = tag & 7;
			if (field == 1 && wt == 2) {
				name = w.string();
			} else if (field == 2 && wt == 2) {
				// BlockLocation { 1: string world, 2: int32 x, 3: int32 y, 4: int32 z }
				Wire loc = new Wire(w.bytes());
				while (loc.hasMore()) {
					int lt = loc.varint32();
					int lf = lt >>> 3;
					int lwt = lt & 7;
					if (lf == 1 && lwt == 2) dim = loc.string();
					else if (lf == 2 && lwt == 0) x = loc.varint32();
					else if (lf == 3 && lwt == 0) y = loc.varint32();
					else if (lf == 4 && lwt == 0) z = loc.varint32();
					else loc.skip(lwt);
				}
			} else if (field == 3 && wt == 2) {
				// Color { 1: uint32 color }
				Wire col = new Wire(w.bytes());
				while (col.hasMore()) {
					int ct = col.varint32();
					if ((ct >>> 3) == 1 && (ct & 7) == 0) color = col.varint32();
					else col.skip(ct & 7);
				}
			} else {
				w.skip(wt);
			}
		}
		if (name != null && !name.isEmpty()) {
			ServerApi.addWaypoint(name, name, x, y, z, dim, color);
		}
	}

	private static void decodeRemoveWaypoint(Wire w) {
		while (w.hasMore()) {
			int tag = w.varint32();
			if ((tag >>> 3) == 1 && (tag & 7) == 2) {
				ServerApi.removeWaypoint(w.string());
			} else {
				w.skip(tag & 7);
			}
		}
	}

	private static void decodeDisplayCooldown(Wire w) {
		String name = null;
		long durationMs = 0;
		while (w.hasMore()) {
			int tag = w.varint32();
			int field = tag >>> 3;
			int wt = tag & 7;
			if (field == 1 && wt == 2) {
				name = w.string();
			} else if (field == 2 && wt == 2) {
				// google.protobuf.Duration { 1: int64 seconds, 2: int32 nanos }
				Wire dur = new Wire(w.bytes());
				long secs = 0;
				int nanos = 0;
				while (dur.hasMore()) {
					int dt = dur.varint32();
					int df = dt >>> 3;
					int dwt = dt & 7;
					if (df == 1 && dwt == 0) secs = dur.varint64();
					else if (df == 2 && dwt == 0) nanos = dur.varint32();
					else dur.skip(dwt);
				}
				durationMs = secs * 1000L + nanos / 1_000_000L;
			} else {
				w.skip(wt);
			}
		}
		if (name != null && !name.isEmpty() && durationMs > 0) {
			ServerApi.addCooldown(name, name, durationMs);
		}
	}

	private static void decodeRemoveCooldown(Wire w) {
		while (w.hasMore()) {
			int tag = w.varint32();
			if ((tag >>> 3) == 1 && (tag & 7) == 2) {
				ServerApi.removeCooldown(w.string());
			} else {
				w.skip(tag & 7);
			}
		}
	}

	private static void decodeNotification(Wire w) {
		String title = null;
		String desc = null;
		while (w.hasMore()) {
			int tag = w.varint32();
			int field = tag >>> 3;
			int wt = tag & 7;
			if (field == 1 && wt == 2) title = stripAdventureJson(w.string());
			else if (field == 2 && wt == 2) desc = stripAdventureJson(w.string());
			else w.skip(wt);
		}
		if (title != null || desc != null) {
			ServerApi.notifyPlayer(title, desc);
		}
	}

	private static void decodeTeamMembers(Wire w) {
		Map<String, Waypoint> members = new LinkedHashMap<>();
		int idx = 0;
		while (w.hasMore()) {
			int tag = w.varint32();
			if ((tag >>> 3) == 1 && (tag & 7) == 2) {
				// TeamMember { 1: Uuid, 2: Adventure display_name, 3: Color, 4: Location }
				Wire tm = new Wire(w.bytes());
				String name = null;
				String dim = "";
				double x = 0, y = 64, z = 0;
				int color = 0xFF86EFAC;
				while (tm.hasMore()) {
					int mt = tm.varint32();
					int mf = mt >>> 3;
					int mwt = mt & 7;
					if (mf == 2 && mwt == 2) {
						name = stripAdventureJson(tm.string());
					} else if (mf == 3 && mwt == 2) {
						Wire col = new Wire(tm.bytes());
						while (col.hasMore()) {
							int ct = col.varint32();
							if ((ct >>> 3) == 1 && (ct & 7) == 0) color = col.varint32();
							else col.skip(ct & 7);
						}
					} else if (mf == 4 && mwt == 2) {
						Wire loc = new Wire(tm.bytes());
						while (loc.hasMore()) {
							int lt = loc.varint32();
							int lf = lt >>> 3;
							int lwt = lt & 7;
							if (lf == 1 && lwt == 2) dim = loc.string();
							else if (lf == 2 && lwt == 1) x = loc.double64();
							else if (lf == 3 && lwt == 1) y = loc.double64();
							else if (lf == 4 && lwt == 1) z = loc.double64();
							else loc.skip(lwt);
						}
					} else {
						tm.skip(mwt);
					}
				}
				Waypoint wp = new Waypoint();
				wp.name = (name != null && !name.isEmpty()) ? name : ("Teammate " + (++idx));
				wp.x = (int) Math.floor(x);
				wp.y = (int) Math.floor(y);
				wp.z = (int) Math.floor(z);
				wp.dim = ServerApi.normalizeDim(dim);
				wp.color = (color & 0xFF000000) == 0 ? (0xFF000000 | color) : color;
				members.put(wp.name + "#" + idx, wp);
			} else {
				w.skip(tag & 7);
			}
		}
		ServerApi.setTeammates(members);
	}

	private static void decodeModSetting(Wire w) {
		// OverrideModSettingMessage { 1: repeated ModSetting { 1: string mod_id, 2: bool enabled } }
		// Or flat { 1: string mod_id, 2: bool enabled }
		String modId = null;
		Boolean enabled = null;
		while (w.hasMore()) {
			int tag = w.varint32();
			int field = tag >>> 3;
			int wt = tag & 7;
			if (field == 1 && wt == 2) {
				modId = w.string();
			} else if (field == 2 && wt == 0) {
				enabled = w.varint32() != 0;
			} else {
				w.skip(wt);
			}
		}
		if (modId != null && enabled != null) {
			ServerApi.setModDisabled(modId, !enabled);
		}
	}

	private static String stripAdventureJson(String raw) {
		if (raw == null) return null;
		String t = raw.trim();
		if (t.startsWith("{") && t.contains("\"text\"")) {
			try {
				com.google.gson.JsonElement el = new com.google.gson.JsonParser().parse(t);
				if (el.isJsonObject() && el.getAsJsonObject().has("text")) {
					return el.getAsJsonObject().get("text").getAsString();
				}
			} catch (Throwable ignored) {
			}
		}
		return t;
	}

	/** Minimal Protobuf wire-format reader. */
	static final class Wire {
		private final byte[] buf;
		private int pos;

		Wire(byte[] buf) {
			this.buf = buf;
		}

		boolean hasMore() {
			return pos < buf.length;
		}

		int varint32() {
			return (int) varint64();
		}

		long varint64() {
			long result = 0;
			int shift = 0;
			while (pos < buf.length && shift < 64) {
				byte b = buf[pos++];
				result |= (long) (b & 0x7F) << shift;
				if ((b & 0x80) == 0) {
					return result;
				}
				shift += 7;
			}
			return result;
		}

		double double64() {
			if (pos + 8 > buf.length) {
				pos = buf.length;
				return 0;
			}
			long bits = 0;
			for (int i = 0; i < 8; i++) {
				bits |= ((long) (buf[pos++] & 0xFF)) << (i * 8);
			}
			return Double.longBitsToDouble(bits);
		}

		byte[] bytes() {
			int len = varint32();
			if (len <= 0 || pos + len > buf.length) {
				pos = buf.length;
				return new byte[0];
			}
			byte[] out = new byte[len];
			System.arraycopy(buf, pos, out, 0, len);
			pos += len;
			return out;
		}

		String string() {
			return new String(bytes(), StandardCharsets.UTF_8);
		}

		void skip(int wireType) {
			switch (wireType) {
				case 0: varint64(); break;
				case 1: pos = Math.min(buf.length, pos + 8); break;
				case 2: bytes(); break;
				case 5: pos = Math.min(buf.length, pos + 4); break;
				default: pos = buf.length; break;
			}
		}
	}
}
