package com.arcticlauncher.client.servers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.together.PlayTogether;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LanScanTest {
	private static String announce(String motd, int port) {
		return "[MOTD]" + motd + "[/MOTD][AD]" + port + "[/AD]";
	}

	@BeforeEach
	void setUp() {
		Lang.init(null, "en");
		PlayTogether.reset();
	}

	@Test
	void thisPcsTunnelAnnouncementIsLabelled() {
		LanScan scan = new LanScan();
		scan.heard(announce("Cave" + PlayTogether.SUFFIX, 51320), "127.0.0.1");
		LanScan.World w = scan.worlds().get(0);
		assertTrue(w.tunnel);
		assertEquals("Play Together: Cave", w.title());
		assertTrue(PlayTogether.isTunnelAddress("127.0.0.1:51320"));
	}

	@Test
	void anotherMachinesTunnelAnnouncementIsJustAWorld() {
		LanScan scan = new LanScan();
		String motd = "Cave" + PlayTogether.SUFFIX;
		scan.heard(announce(motd, 51320), "203.0.113.9");
		LanScan.World w = scan.worlds().get(0);
		assertFalse(w.tunnel);
		assertEquals(motd, w.title());
		// Its port is not remembered, so a local server on that port is not the tunnel.
		assertFalse(PlayTogether.isTunnelAddress("127.0.0.1:51320"));
		scan.heard(announce("My world", 51320), "127.0.0.1");
		assertFalse(PlayTogether.isTunnelAddress("127.0.0.1:51320"));
	}

	@Test
	void aLocalRealWorldOnATunnelPortIsNoLongerTheTunnel() {
		LanScan scan = new LanScan();
		scan.heard(announce("Cave" + PlayTogether.SUFFIX, 51320), "127.0.0.1");
		scan.heard(announce("My world", 51320), "127.0.0.1");
		assertFalse(PlayTogether.isTunnelAddress("127.0.0.1:51320"));
	}
}
