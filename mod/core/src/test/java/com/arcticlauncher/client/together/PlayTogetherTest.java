package com.arcticlauncher.client.together;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.Lang;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PlayTogetherTest {
	@BeforeEach
	void setUp() {
		Lang.init(null, "en");
		PlayTogether.reset();
	}

	@Test
	void labelPrefersFriendThenWorldThenPlain() {
		assertEquals("Play Together: Alex", PlayTogether.label("Alex", "Cave"));
		assertEquals("Play Together: Cave", PlayTogether.label(null, "Cave"));
		assertEquals("Play Together", PlayTogether.label(null, "Friend's world"));
		assertEquals("Play Together", PlayTogether.label(" ", ""));
	}

	@Test
	void motdMarkerIsStripped() {
		assertTrue(PlayTogether.isTunnelMotd("Cave" + PlayTogether.SUFFIX));
		assertFalse(PlayTogether.isTunnelMotd("Cave"));
		assertEquals("Cave", PlayTogether.worldOf("Cave" + PlayTogether.SUFFIX));
		assertEquals("Play Together: Cave", PlayTogether.labelFor("Cave" + PlayTogether.SUFFIX, false));
	}

	@Test
	void tunnelAddressIsOnlyThisMachineOnAKnownPort() throws Exception {
		PlayTogether.notePort(51320);
		assertTrue(PlayTogether.isTunnelAddress("127.0.0.1:51320"));
		assertTrue(PlayTogether.isTunnelAddress("localhost:51320"));
		assertFalse(PlayTogether.isTunnelAddress("127.0.0.1:51321"));
		// Another machine on the LAN with the same port, or a name, is a real server.
		assertFalse(PlayTogether.isTunnelAddress("203.0.113.9:51320"));
		assertFalse(PlayTogether.isTunnelAddress("mc.example.com:51320"));
		assertFalse(PlayTogether.isTunnelAddress("127.0.0.1"));
		Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
		while (all != null && all.hasMoreElements()) {
			Enumeration<InetAddress> own = all.nextElement().getInetAddresses();
			while (own.hasMoreElements()) {
				InetAddress ip = own.nextElement();
				if (ip instanceof java.net.Inet4Address) {
					assertTrue(PlayTogether.isTunnelAddress(ip.getHostAddress() + ":51320"));
				}
			}
		}
		PlayTogether.forgetPort(51320);
		assertFalse(PlayTogether.isTunnelAddress("127.0.0.1:51320"));
	}

	@Test
	void onlyTheCurrentAndLastJoinedPortsAreKept() {
		PlayTogether.notePort(51320);
		PlayTogether.notePort(51330);
		assertFalse(PlayTogether.isTunnelAddress("127.0.0.1:51320"));
		assertTrue(PlayTogether.isTunnelAddress("127.0.0.1:51330"));
		PlayTogether.noteJoinedPort(40000);
		PlayTogether.noteJoinedPort(40001);
		assertFalse(PlayTogether.isTunnelAddress("127.0.0.1:40000"));
		assertTrue(PlayTogether.isTunnelAddress("127.0.0.1:40001"));
		// The launcher reports idle: the announcement is gone, the last joined port still names the dead tunnel.
		PlayTogether.noteIdle();
		assertFalse(PlayTogether.isTunnelAddress("127.0.0.1:51330"));
		assertTrue(PlayTogether.isTunnelAddress("127.0.0.1:40001"));
		PlayTogether.forgetPort(40001);
		assertFalse(PlayTogether.isTunnelAddress("127.0.0.1:40001"));
	}

	@Test
	void normalServersAreNeverTheTunnel() {
		assertFalse(PlayTogether.isTunnelAddress("127.0.0.1:25565"));
		PlayTogether.notePort(51320);
		assertFalse(PlayTogether.isTunnelAddress("127.0.0.1:25565"));
		assertFalse(PlayTogether.isTunnelAddress("play.example.com:25565"));
	}
}
