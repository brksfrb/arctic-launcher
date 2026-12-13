package com.arcticlauncher.client.servers;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.arcticlauncher.client.servers.DisconnectedPage.Tunnel;
import org.junit.jupiter.api.Test;

class DisconnectedTunnelTest {
	@Test
	void waitsForTheLauncherThenGivesUp() {
		assertEquals(Tunnel.CHECKING, DisconnectedPage.tunnelState(0, 1000, 2000, "idle", -1, 5000));
		// No answer after 3 s: treated like any other server.
		assertEquals(Tunnel.NONE, DisconnectedPage.tunnelState(0, 1000, 4500, "idle", -1, 5000));
	}

	@Test
	void aliveOnlyForTheJoinedSessionOnThatPort() {
		assertEquals(Tunnel.ALIVE, DisconnectedPage.tunnelState(1500, 1000, 2000, "joined", 5000, 5000));
	}

	@Test
	void endedWhenGoneOrOnAnotherPort() {
		assertEquals(Tunnel.ENDED, DisconnectedPage.tunnelState(1500, 1000, 2000, "idle", -1, 5000));
		assertEquals(Tunnel.ENDED, DisconnectedPage.tunnelState(1500, 1000, 2000, "joined", 5001, 5000));
		assertEquals(Tunnel.ENDED, DisconnectedPage.tunnelState(1500, 1000, 2000, "hosting", 5000, 5000));
	}

	@Test
	void triesCountUpAndResetOnlyForAnotherServer() {
		DisconnectedPage.joining("a.example.com");
		DisconnectedPage.joining("b.example.com");
		assertEquals(0, DisconnectedPage.tries());
		DisconnectedPage.countTry();
		DisconnectedPage.countTry();
		assertEquals(2, DisconnectedPage.tries());
		DisconnectedPage.joining("B.example.com");
		assertEquals(2, DisconnectedPage.tries());
		DisconnectedPage.joining("c.example.com");
		assertEquals(0, DisconnectedPage.tries());
	}
}
