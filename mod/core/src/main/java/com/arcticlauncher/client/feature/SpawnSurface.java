package com.arcticlauncher.client.feature;

/**
 * Where a ground mob can stand, for the Light Overlay: the block below has a solid top face that allows spawning, and
 * the mob's box (0.6 x 1.95, so the block and the one above) touches no collision and no liquid. Collision, not light
 * opacity: glass, ice, leaves, slabs, fences and the like are not "opaque" yet fill the space a mob would stand in.
 */
public final class SpawnSurface {
	/** What the check asks the world (per Minecraft version). */
	public interface Grid {
		/** The game's own placement rule for standing at this block: solid top face below, allowed block, world border. */
		boolean supports(int x, int y, int z);

		/** Nothing in this block's cell collides with a mob's box and there is no liquid in it. */
		boolean clear(int x, int y, int z);
	}

	private SpawnSurface() {}

	/** Whether a hostile ground mob can stand at the block {@code x,y,z} (its feet at the bottom of it). */
	public static boolean canStandAt(Grid g, int x, int y, int z) {
		return g.supports(x, y, z) && g.clear(x, y, z) && g.clear(x, y + 1, z);
	}
}
