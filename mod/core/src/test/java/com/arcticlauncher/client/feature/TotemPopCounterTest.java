package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.*;

import com.arcticlauncher.client.config.ClientConfig;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TotemPopCounterTest {
	private ClientConfig cfg;

	@BeforeEach
	void setUp() {
		TotemPopCounter.reset();
		TotemPopCounter.syncWorld("test-world");
		cfg = new ClientConfig();
		cfg.totemCounter = true;
		cfg.totemCounterChat = true;
		cfg.totemCounterNametag = true;
		cfg.totemCounterSelf = false;
	}

	@Test
	void countsEveryPopImmediatelyAndResetsOnDeath() {
		UUID opp = UUID.randomUUID();
		assertEquals(0, TotemPopCounter.count(opp));
		assertNull(TotemPopCounter.nametagSuffix(opp, false, cfg));

		String first = TotemPopCounter.onPop(opp, "Steve", false, cfg);
		assertNotNull(first);
		assertTrue(first.contains("Steve"));
		assertTrue(first.contains("1"));
		assertEquals(1, TotemPopCounter.count(opp));
		assertEquals(" \u00a7a-1\u00a7r", TotemPopCounter.nametagSuffix(opp, false, cfg));

		TotemPopCounter.onPop(opp, "Steve", false, cfg);
		TotemPopCounter.onPop(opp, "Steve", false, cfg);
		assertEquals(3, TotemPopCounter.count(opp));
		assertEquals(" \u00a7e-3\u00a7r", TotemPopCounter.nametagSuffix(opp, false, cfg));

		String died = TotemPopCounter.onDeath(opp, "Steve", false, cfg);
		assertNotNull(died);
		assertTrue(died.contains("3"));
		assertEquals(0, TotemPopCounter.count(opp));
		assertNull(TotemPopCounter.nametagSuffix(opp, false, cfg));
		assertNull(TotemPopCounter.onDeath(opp, "Steve", false, cfg));
	}

	@Test
	void respectsSelfToggleAndWorldReset() {
		UUID me = UUID.randomUUID();
		assertNull(TotemPopCounter.onPop(me, "Me", true, cfg));
		assertEquals(0, TotemPopCounter.count(me));

		cfg.totemCounterSelf = true;
		assertNotNull(TotemPopCounter.onPop(me, "Me", true, cfg));
		assertEquals(1, TotemPopCounter.count(me));

		TotemPopCounter.syncWorld("other-world");
		assertEquals(0, TotemPopCounter.count(me));
	}

	@Test
	void interceptsResetTotemCounterCommand() {
		UUID opp = UUID.randomUUID();
		TotemPopCounter.onPop(opp, "Steve", false, cfg);
		assertEquals(1, TotemPopCounter.count(opp));

		assertFalse(TotemPopCounter.intercept("/help"));
		assertFalse(TotemPopCounter.intercept("/resettotemcounter extra"));
		assertEquals(1, TotemPopCounter.count(opp));

		assertTrue(TotemPopCounter.intercept("  /ResetTotemCounter  "));
		assertEquals(0, TotemPopCounter.count(opp));
	}
}
