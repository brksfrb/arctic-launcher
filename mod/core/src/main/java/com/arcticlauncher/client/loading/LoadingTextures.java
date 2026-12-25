package com.arcticlauncher.client.loading;

/**
 * How the loading screen's own pictures reach the renderer. They are made from numbers, never read from
 * resources, so they keep working while the game's resource packs are being reloaded.
 */
public interface LoadingTextures {
	/** Copy a picture (ARGB, row by row) to where the renderer can take it from. Any thread. */
	Object stage(String name, int[] argb, int w, int h);

	/** Turn a staged picture into a linearly filtered texture; its key for {@code Gfx.texture}. Render thread. */
	String publish(Object staged);

	/** Drop a staged picture that is never going to be published. Any thread. */
	void discard(Object staged);

	/** Show these pixels under this name, replacing the ones before (same size); its key. Render thread. */
	String stream(String name, int[] argb, int w, int h);

	/** Free a texture made by {@link #publish} or {@link #stream}. Render thread. */
	void release(String key);
}
