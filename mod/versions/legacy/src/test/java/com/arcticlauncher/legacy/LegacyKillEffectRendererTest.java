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
//#endif
