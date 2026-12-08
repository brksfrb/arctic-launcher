package com.arcticlauncher.mod.startup;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ArcticAgentTest {
	@Test
	void mixinWrapsOnlyWhereTheAgentIsVisible() {
		assertTrue(ArcticAgent.canSeeReplay(getClass().getClassLoader()));
		assertFalse(ArcticAgent.canSeeReplay(null));
		// A loader that cannot see the agent's classes (NeoForge's bootstrap module layer).
		assertFalse(ArcticAgent.canSeeReplay(new ClassLoader(null) {}));
	}
}
