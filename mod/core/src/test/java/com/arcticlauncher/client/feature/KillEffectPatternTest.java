package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.feature.KillEffectPattern.ParticleKind;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class KillEffectPatternTest {
	private static final class RecordingSink implements KillEffectPattern.Sink {
		final List<String> bolts = new ArrayList<>();
		final List<ParticleKind> kinds = new ArrayList<>();
		final List<Integer> colors = new ArrayList<>();
		final List<Double> ys = new ArrayList<>();

		@Override
		public void bolt(double x, double y, double z) {
			bolts.add(x + "," + y + "," + z);
		}

		@Override
		public void particle(
				ParticleKind kind, int argb, float size,
				double x, double y, double z,
				double vx, double vy, double vz) {
			kinds.add(kind);
			colors.add(argb);
			ys.add(y);
		}
	}

	@Test
	void offAndUnknownEffectsEmitNothing() {
		RecordingSink sink = new RecordingSink();
		KillEffectPattern.emit(0, 0xFF5CE1E6, 100, 1, 2, 3, 1.8, new Random(0), sink);
		KillEffectPattern.emit(99, 0xFF5CE1E6, 100, 1, 2, 3, 1.8, new Random(0), sink);
		assertTrue(sink.bolts.isEmpty());
		assertTrue(sink.kinds.isEmpty());
	}

	@Test
	void lightningSpawnsBoltAndParticlesAndClampsIntensity() {
		RecordingSink low = new RecordingSink();
		KillEffectPattern.emit(1, 0xFF5CE1E6, 10, 10, 64, -5, 1.8, new Random(1), low);
		RecordingSink high = new RecordingSink();
		KillEffectPattern.emit(1, 0xFF5CE1E6, 500, 10, 64, -5, 1.8, new Random(1), high);

		assertEquals(1, low.bolts.size());
		assertEquals("10.0,64.0,-5.0", low.bolts.get(0));
		assertEquals(1, high.bolts.size());
		// Clamped at 0.5x vs 2.0x -> 4x ratio in base count.
		assertTrue(high.kinds.size() > low.kinds.size() * 2);
		assertTrue(low.kinds.contains(ParticleKind.SPARK));
		assertTrue(low.kinds.contains(ParticleKind.CRIT));
		assertTrue(low.kinds.contains(ParticleKind.DUST));
	}

	@Test
	void bloodReplacesDefaultCyanWithCrimsonAndCoversAllOtherPatterns() {
		RecordingSink blood = new RecordingSink();
		KillEffectPattern.emit(3, 0xFF5CE1E6, 100, 0, 70, 0, 1.8, new Random(2), blood);
		assertTrue(blood.colors.contains(0xFFC81D25));
		assertTrue(blood.colors.contains(0xFF7A0C12));

		for (int kind : new int[] {2, 4, 5, 6}) {
			RecordingSink sink = new RecordingSink();
			KillEffectPattern.emit(kind, 0xFFFFD84D, 100, 0, 70, 0, 1.8, new Random(3), sink);
			assertTrue(sink.bolts.isEmpty());
			assertTrue(sink.kinds.size() >= 20, "kind " + kind + " particles");
			assertTrue(sink.ys.stream().allMatch(y -> y >= 70.0), "kind " + kind + " above ground");
		}
	}
}
