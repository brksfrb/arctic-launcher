package com.arcticlauncher.legacy;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.gfx.GlintPaint;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.Identifier;

/**
 * Glint Colorizer (1.8.9 - 1.12.2): the glint is one grey texture the game multiplies by its purple (x0.5, x0.25,
 * x0.8 on items; armor the same or 76% of it). The game's copy is replaced by one made so that product comes out
 * as the chosen color (brightness about 60% of the pick, as the game's purple is), items and armor alike. A resource
 * reload brings the game's own back; it's put in again within a second.
 */
public final class LegacyGlintTint {
	private static final Identifier GLINT = new Identifier("textures/misc/enchanted_item_glint.png");
	private static final long CHECK_MS = 1000;
	/** Recoloring the same color failing this often stops the retries until the color changes. */
	private static final int MAX_FAILURES = 3;
	private static int applied;
	private static Object ours;
	private static long checkedAt;
	/** Decoding/recoloring running on the glint thread ({@link GlintPaint}), for {@link #pendingWant}. */
	private static CompletableFuture<LegacyTextures.Pixels> pending;
	private static int pendingWant;
	private static byte[] pendingSource;
	/** The last result: a reload with the same pack and color puts it back without painting again. */
	private static byte[] cachedSource;
	private static LegacyTextures.Pixels cachedResult;
	private static int cachedWant = -1;
	private static int failedWant;
	private static int failures;

	private LegacyGlintTint() {}

	/**
	 * Each frame (cheap: looks about once a second). Decoding and recoloring run on the glint thread; this thread
	 * only reads the pack's bytes and uploads finished pixels.
	 */
	public static void tick() {
		ClientConfig c = ArcticClient.config();
		MinecraftClient mc = MinecraftClient.getInstance();
		if (c == null || mc == null || mc.getTextureManager() == null) {
			return;
		}
		if (pending != null) {
			if (!pending.isDone()) {
				return;
			}
			finish(c.glintColor & 0xFFFFFF);
		}
		long now = System.currentTimeMillis();
		if (now - checkedAt < CHECK_MS) {
			return;
		}
		checkedAt = now;
		int want = c.glintColor & 0xFFFFFF;
		boolean stillOurs = ours != null && mc.getTextureManager().getTexture(GLINT) == ours;
		if (want == 0 && !stillOurs) {
			applied = 0;
			ours = null;
			return;
		}
		if (want != 0 && want == applied && stillOurs) {
			return;
		}
		if (want == failedWant && failures >= MAX_FAILURES) {
			return;
		}
		byte[] source;
		try (InputStream in = mc.getResourceManager().getResource(GLINT).getInputStream()) {
			source = readAll(in);
		} catch (Exception e) {
			ArcticLegacy.LOG.warn("Arctic glint: {}", e.toString());
			failures = failedWant == want ? failures + 1 : 1;
			failedWant = want;
			return;
		}
		if (want == cachedWant && Arrays.equals(source, cachedSource)) {
			upload(cachedResult, want);
			return;
		}
		final int target = want;
		pendingWant = want;
		pendingSource = source;
		pending = GlintPaint.submit(() -> {
			BufferedImage original = GlintPaint.decode(source);
			return LegacyTextures.pixels(target == 0 ? original : GlintPaint.tint(original, target, true));
		});
	}

	/** Takes the glint thread's finished work and uploads it if that color is still the one wanted. */
	private static void finish(int want) {
		CompletableFuture<LegacyTextures.Pixels> done = pending;
		pending = null;
		LegacyTextures.Pixels result;
		try {
			result = done.join();
		} catch (Exception e) {
			failures = failedWant == pendingWant ? failures + 1 : 1;
			failedWant = pendingWant;
			Throwable cause = e.getCause() != null ? e.getCause() : e;
			ArcticLegacy.LOG.warn("Arctic glint: {}", cause.toString());
			return;
		}
		failures = 0;
		cachedWant = pendingWant;
		cachedSource = pendingSource;
		cachedResult = result;
		if (want == pendingWant) {
			upload(result, want);
		} else {
			checkedAt = 0; // the color changed meanwhile: start on the new one at once
		}
	}

	/** Uploads the pixels as the game's glint (render thread: a copy and a GL upload, no decoding). */
	private static void upload(LegacyTextures.Pixels pixels, int want) {
		if (LegacyTextures.register(GLINT, pixels)) {
			ours = want == 0 ? null : MinecraftClient.getInstance().getTextureManager().getTexture(GLINT);
		}
		applied = want;
	}

	private static byte[] readAll(InputStream in) throws java.io.IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		byte[] buffer = new byte[8192];
		for (int n; (n = in.read(buffer)) > 0;) {
			out.write(buffer, 0, n);
		}
		return out.toByteArray();
	}
}
