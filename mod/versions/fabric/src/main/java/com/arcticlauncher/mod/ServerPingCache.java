//#if MC >= 1.20
package com.arcticlauncher.mod;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.network.chat.Component;

/**
 * Stale-While-Revalidate (SWR) cache for the Multiplayer server list.
 */
public final class ServerPingCache {
	private static final long STALE_TTL_MS = 5 * 60_000L;
	private static final Map<String, Snapshot> CACHE = new ConcurrentHashMap<>();

	private ServerPingCache() {}

	private static final class Snapshot {
		final Component motd;
		final Component status;
		final Component version;
		final long ping;
		final int protocol;
		final byte[] iconBytes;
		final long savedAt;

		Snapshot(ServerData d, long now) {
			this.motd = d.motd;
			this.status = d.status;
			this.version = d.version;
			this.ping = d.ping;
			this.protocol = d.protocol;
			this.iconBytes = d.getIconBytes();
			this.savedAt = now;
		}
	}

	private static String key(ServerData d) {
		return (d == null || d.ip == null) ? null : d.ip.trim().toLowerCase(Locale.ROOT);
	}

	public static void record(ServerData d) {
		String k = key(d);
		if (k == null || k.isEmpty()) {
			return;
		}
		//#if MC >= 1.20.5
		if (d.state() != ServerData.State.SUCCESSFUL) {
			return;
		}
		//#else
		if (!d.pinged || d.ping < 0) {
			return;
		}
		//#endif
		CACHE.put(k, new Snapshot(d, System.currentTimeMillis()));
	}

	public static void hydrate(ServerData d) {
		String k = key(d);
		if (k == null) {
			return;
		}
		Snapshot s = CACHE.get(k);
		if (s == null || System.currentTimeMillis() - s.savedAt > STALE_TTL_MS) {
			return;
		}
		if (s.motd != null) d.motd = s.motd;
		if (s.status != null) d.status = s.status;
		if (s.version != null) d.version = s.version;
		d.ping = s.ping;
		d.protocol = s.protocol;
		if (s.iconBytes != null && d.getIconBytes() == null) {
			d.setIconBytes(s.iconBytes);
		}
	}
}
//#endif
