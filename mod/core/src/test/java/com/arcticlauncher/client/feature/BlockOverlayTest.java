package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.config.ClientConfig;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class BlockOverlayTest {
	@Test
	void computesColorOpacityAndChromaWraparound() {
		ClientConfig c = new ClientConfig();
		assertEquals(0, BlockOverlay.effectiveArgb(c, 0L));

		c.blockOverlay = true;
		c.blockOverlayColor = 0xFF112233;
		c.blockOverlayOpacity = 50;
		int solid = BlockOverlay.effectiveArgb(c, 0L);
		assertEquals(Math.round(50 * 255f / 100f), solid >>> 24);
		assertEquals(0x112233, solid & 0xFFFFFF);

		// Invalid/out-of-range opacity clamps cleanly.
		c.blockOverlayOpacity = 0;
		assertEquals(Math.round(BlockOverlay.DEFAULT_OPACITY * 255f / 100f), BlockOverlay.effectiveArgb(c, 0L) >>> 24);
		c.blockOverlayOpacity = 250;
		assertEquals(255, BlockOverlay.effectiveArgb(c, 0L) >>> 24);

		// Chroma cycles hue across 4000ms and wraps smoothly.
		c.blockOverlayChroma = true;
		int t0 = BlockOverlay.effectiveArgb(c, 0L);
		int t1 = BlockOverlay.effectiveArgb(c, 1300L);
		int tWrap = BlockOverlay.effectiveArgb(c, 4000L);
		assertNotEquals(t0, t1);
		assertEquals(t0, tWrap);
	}

	@Test
	void emitsExpandedSixFacesWithTwentyFourVertices() {
		List<double[]> verts = new ArrayList<>();
		BlockOverlay.emitBoxQuads(1.0, 2.0, 3.0, 0.0, 1.0, 2.0, (x, y, z) -> verts.add(new double[] {x, y, z}));
		assertEquals(24, verts.size());

		double minX = Double.POSITIVE_INFINITY;
		double maxX = Double.NEGATIVE_INFINITY;
		double minY = Double.POSITIVE_INFINITY;
		double maxY = Double.NEGATIVE_INFINITY;
		double minZ = Double.POSITIVE_INFINITY;
		double maxZ = Double.NEGATIVE_INFINITY;
		for (double[] v : verts) {
			minX = Math.min(minX, v[0]);
			maxX = Math.max(maxX, v[0]);
			minY = Math.min(minY, v[1]);
			maxY = Math.max(maxY, v[1]);
			minZ = Math.min(minZ, v[2]);
			maxZ = Math.max(maxZ, v[2]);
		}
		assertEquals(0.0 - BlockOverlay.EPSILON, minX, 1e-9);
		assertEquals(1.0 + BlockOverlay.EPSILON, maxX, 1e-9);
		assertEquals(1.0 - BlockOverlay.EPSILON, minY, 1e-9);
		assertEquals(2.0 + BlockOverlay.EPSILON, maxY, 1e-9);
		assertEquals(2.0 - BlockOverlay.EPSILON, minZ, 1e-9);
		assertEquals(3.0 + BlockOverlay.EPSILON, maxZ, 1e-9);
		assertTrue(BlockOverlay.COLORS.length >= 4);
	}
}
