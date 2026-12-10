package com.arcticlauncher.client.feature;

/**
 * Where a ground mob can stand, for the Light Overlay: the game's placement rule for the block (a solid top face below
 * that allows spawning, room at the feet and head), and then, as the game's last check before a spawn, the mob's box
 * (0.6 x 1.95) touching no block's collision. Collision, not light opacity: glass, ice, leaves, slabs, fences and the
 * like are not "opaque" yet fill the space a mob would stand in. Only blocks count: a boat or a minecart parked on a
 * spot does not hide it (it would flicker as they move).
 */
public final class SpawnSurface {
	/** Half the width of a zombie's box. */
	public static final double HALF_WIDTH = 0.3;
	/** A zombie's height. */
	public static final double HEIGHT = 1.95;

	/** What the check asks the world (per Minecraft version). */
	public interface Grid {
		/** The game's own placement rule for standing at this block: solid top face below, allowed block, world border. */
		boolean supports(int x, int y, int z);

		/**
		 * No block's collision touches the mob's box standing at this block ({@link #HALF_WIDTH} around the block's
		 * center, {@link #HEIGHT} up from its bottom), and no liquid is in it where the placement rule doesn't check.
		 */
		boolean roomFor(int x, int y, int z);
	}

	private SpawnSurface() {}

	/** Whether a hostile ground mob can stand at the block {@code x,y,z} (its feet at the bottom of it). */
	public static boolean canStandAt(Grid g, int x, int y, int z) {
		// The placement rule is the cheap test that rules out nearly every block; the box query runs on the rest.
		return g.supports(x, y, z) && g.roomFor(x, y, z);
	}
}
