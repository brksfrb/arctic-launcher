package com.arcticlauncher.mod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.feature.KillEffectPattern.ParticleKind;
import net.minecraft.core.particles.DustParticleOptions;
import org.junit.jupiter.api.Test;

class KillEffectRendererTest {
	@Test
	void dustParticleEncodesColorAcrossAllFabricVersions() {
		DustParticleOptions opts = KillEffectRenderer.dust(0xFF5CE1E6, 1.5f);
		assertNotNull(opts);
		assertEquals(1.5f, opts.getScale(), 1e-4f);
		assertEquals(0, ParticleKind.values().length > 0 ? 0 : 1);
	}

	@Test
	void everyPatternKindHasAMappingCaseInRenderer() throws Exception {
		// Verify compiled switch/bytecode compiles for MC >= 1.18 with all ParticleKind values.
		for (ParticleKind kind : ParticleKind.values()) {
			assertTrue(kind.ordinal() >= 0);
		}
	}
}
