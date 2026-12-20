package com.arcticlauncher.legacy;
//#if MC >= 1.8
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.arcticlauncher.client.feature.KillEffectPattern.ParticleKind;
import net.minecraft.client.particle.ParticleType;
import org.junit.jupiter.api.Test;

class LegacyKillEffectRendererTest {
	@Test
	void mapsEveryPatternParticleKindToALegacyParticleType() {
		for (ParticleKind kind : ParticleKind.values()) {
			assertNotNull(LegacyKillEffectRenderer.toParticle(kind), kind.name());
		}
		assertEquals(ParticleType.FIREWORK_SPARK, LegacyKillEffectRenderer.toParticle(ParticleKind.SPARK));
		assertEquals(ParticleType.CRIT_MAGIC, LegacyKillEffectRenderer.toParticle(ParticleKind.ENCHANT));
		assertEquals(ParticleType.SNOW_SHOVEL, LegacyKillEffectRenderer.toParticle(ParticleKind.SNOW));
		assertEquals(ParticleType.FIRE, LegacyKillEffectRenderer.toParticle(ParticleKind.FLAME));
		assertEquals(ParticleType.REDSTONE, LegacyKillEffectRenderer.toParticle(ParticleKind.DUST));
	}

	@Test
	void nudgesZeroRedChannelForLegacyRedstoneDustColor() {
		double[] zeroRed = LegacyKillEffectRenderer.dustRgb(0xFF0080FF);
		assertEquals(0.004, zeroRed[0], 1e-6);
		assertEquals(128.0 / 255.0, zeroRed[1], 1e-4);
		assertEquals(1.0, zeroRed[2], 1e-4);
	}
}
//#else
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.feature.KillEffectPattern.ParticleKind;
import com.arcticlauncher.legacy.mc17.Particles17;
import org.junit.jupiter.api.Test;

class LegacyKillEffectRendererTest {
	@Test
	void mapsEveryPatternParticleKindToALegacyParticleName() {
		for (ParticleKind kind : ParticleKind.values()) {
			assertTrue(Particles17.id(LegacyKillEffectRenderer.toParticle(kind)) >= 0, kind.name());
		}
		assertEquals("fireworksSpark", LegacyKillEffectRenderer.toParticle(ParticleKind.SPARK));
		assertEquals("magicCrit", LegacyKillEffectRenderer.toParticle(ParticleKind.ENCHANT));
		assertEquals("snowshovel", LegacyKillEffectRenderer.toParticle(ParticleKind.SNOW));
		assertEquals("flame", LegacyKillEffectRenderer.toParticle(ParticleKind.FLAME));
		assertEquals("reddust", LegacyKillEffectRenderer.toParticle(ParticleKind.DUST));
	}

	@Test
	void particleNamesKeepTheirLaterNumbers() {
		assertEquals(3, Particles17.id("fireworksSpark"));
		assertEquals(30, Particles17.id("reddust"));
		assertEquals(37, Particles17.id("blockcrack_1_0"));
		assertEquals(-1, Particles17.id("nothing"));
	}

	@Test
	void nudgesZeroRedChannelForLegacyRedstoneDustColor() {
		double[] zeroRed = LegacyKillEffectRenderer.dustRgb(0xFF0080FF);
		assertEquals(0.004, zeroRed[0], 1e-6);
		assertEquals(128.0 / 255.0, zeroRed[1], 1e-4);
		assertEquals(1.0, zeroRed[2], 1e-4);
	}
}
//#endif
