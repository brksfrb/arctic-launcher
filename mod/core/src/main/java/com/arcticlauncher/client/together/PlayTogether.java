package com.arcticlauncher.client.together;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;

import com.arcticlauncher.client.Lang;

/**
 * Telling Play Together's local tunnel apart from a real server, and naming it. The launcher
 * announces a friend's world on this PC like an "Open to LAN" world (the game sees this PC's own
 * LAN address and a port), so the raw address says nothing a player understands: it is shown as
 * "Play Together: friend" instead. The address itself is never changed, only the text.
 */
public final class PlayTogether {
	/** The launcher marks its announcements with this ending (arctic-share's GUEST_SUFFIX). */
	public static final String SUFFIX = " · via Arctic"; // i18n-ignore: protocol marker, matched against the launcher's announcement

	/** The launcher's stand-in name when the host gave none (arctic-share's), matched not shown. */
	private static final String GENERIC_WORLD = "Friend's world"; // i18n-ignore: protocol marker

	/** The port the tunnel is announced on now (0: none), and the one the launcher last joined on. */
	private static volatile int announcedPort;
	private static volatile int joinedPort;
	private static volatile String lastFriend;
	private static volatile String lastWorld;

	private PlayTogether() {}

	/** Whether an announced name is the launcher's tunnel. */
	public static boolean isTunnelMotd(String motd) {
		return motd != null && motd.endsWith(SUFFIX);
	}

	/** The world's name, without the tunnel marker. */
	public static String worldOf(String motd) {
		if (motd == null) {
			return "";
		}
		String m = isTunnelMotd(motd) ? motd.substring(0, motd.length() - SUFFIX.length()) : motd;
		return m.trim();
	}

	/** The tunnel is announced on this port (by this PC). */
	public static void notePort(int port) {
		if (port > 0 && port < 65536) {
			announcedPort = port;
		}
	}

	/** The launcher's joined session is on this port; kept after it ends, to recognise the dead tunnel. */
	public static void noteJoinedPort(int port) {
		if (port > 0 && port < 65536) {
			joinedPort = port;
		}
	}

	/** A real world was announced on this port: it isn't the tunnel (any more). */
	public static void forgetPort(int port) {
		if (announcedPort == port) {
			announcedPort = 0;
		}
		if (joinedPort == port) {
			joinedPort = 0;
		}
	}

	/** The launcher says nothing is shared or joined: no tunnel is announced now. */
	public static void noteIdle() {
		announcedPort = 0;
	}

	/** Forget every port and name. */
	public static void reset() {
		announcedPort = 0;
		joinedPort = 0;
		clearNames();
	}

	/** Who and what the launcher says the joined session is (null: not known). */
	public static void noteSession(String friend, String world) {
		lastFriend = friend == null || friend.trim().isEmpty() ? null : friend.trim();
		lastWorld = world == null || world.trim().isEmpty() ? null : worldOf(world);
	}

	/** Forget the last session's names. */
	public static void clearNames() {
		noteSession(null, null);
	}

	/** "Play Together: Friend", else "Play Together: World", else "Play Together". */
	public static String label(String friend, String world) {
		String name = friend != null && !friend.trim().isEmpty() ? friend.trim()
				: world != null && !world.trim().isEmpty() && !isGeneric(world) ? world.trim() : null;
		return name == null ? Lang.t("servers.play_together") : Lang.t("servers.play_together_named", name);
	}

	/** The launcher's stand-in when the host had no name to give. */
	private static boolean isGeneric(String world) {
		return GENERIC_WORLD.equals(world.trim());
	}

	/** The label for the session last reported by the launcher. */
	public static String lastLabel() {
		return label(lastFriend, lastWorld);
	}

	/** The label for a LAN world announced as {@code motd}: the friend only when it is the joined session. */
	public static String labelFor(String motd, boolean currentSession) {
		return label(currentSession ? lastFriend : null, worldOf(motd));
	}

	/**
	 * Whether {@code address} ("host:port") is this PC's Play Together tunnel: this machine
	 * (loopback or one of its own addresses) on a port the tunnel has used. A server on
	 * another machine, or this PC on another port, is never it.
	 */
	public static boolean isTunnelAddress(String address) {
		int colon = address == null ? -1 : address.lastIndexOf(':');
		if (colon <= 0) {
			return false;
		}
		int port;
		try {
			port = Integer.parseInt(address.substring(colon + 1).trim());
		} catch (NumberFormatException e) {
			return false;
		}
		return port > 0 && (port == announcedPort || port == joinedPort) && isThisMachine(address.substring(0, colon));
	}

	/** The port part of "host:port", or -1. */
	public static int portOf(String address) {
		int colon = address == null ? -1 : address.lastIndexOf(':');
		try {
			return colon <= 0 ? -1 : Integer.parseInt(address.substring(colon + 1).trim());
		} catch (NumberFormatException e) {
			return -1;
		}
	}

	public static boolean isThisMachineHost(String host) {
		return isThisMachine(host);
	}

	static boolean isThisMachine(String rawHost) {
		String host = rawHost.trim();
		if (host.startsWith("[") && host.endsWith("]")) {
			host = host.substring(1, host.length() - 1);
		}
		if (host.equalsIgnoreCase("localhost")) {
			return true;
		}
		// Only literal addresses: never resolve a name (that may be a slow lookup, or another machine).
		if (!host.matches("[0-9.]+") && !host.contains(":")) {
			return false;
		}
		try {
			InetAddress ip = InetAddress.getByName(host);
			if (ip.isLoopbackAddress() || ip.isAnyLocalAddress()) {
				return true;
			}
			Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
			while (all != null && all.hasMoreElements()) {
				Enumeration<InetAddress> own = all.nextElement().getInetAddresses();
				while (own.hasMoreElements()) {
					InetAddress mine = own.nextElement();
					if (mine.equals(ip) || (mine instanceof Inet6Address && ip instanceof Inet6Address
							&& java.util.Arrays.equals(mine.getAddress(), ip.getAddress()))) {
						return true;
					}
				}
			}
		} catch (Exception e) {
			// Not an address, or no interfaces to ask: not this machine.
		}
		return false;
	}
}
