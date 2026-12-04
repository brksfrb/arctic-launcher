package com.arcticlauncher.legacy;

import com.arcticlauncher.client.ArcticClient;
import net.minecraft.client.MinecraftClient;

/** Fast Leaves: leaves take the Fast graphics look (solid, inner faces culled) while the rest of Fancy stays on. */
public final class LegacyFastLeaves {
	private static boolean last;

	private LegacyFastLeaves() {}

	public static boolean on() {
		return ArcticClient.config() != null && ArcticClient.config().fastLeaves;
	}

	/** The leaves pick up their look when the chunks are rebuilt (WorldRenderer.reload): rebuild them when the toggle flips in a world. */
	public static void tick() {
		boolean on = on();
		if (last == on) return;
		last = on;
		if (MinecraftClient.getInstance().world == null) return;
		MinecraftClient.getInstance().worldRenderer.reload();
	}
}
