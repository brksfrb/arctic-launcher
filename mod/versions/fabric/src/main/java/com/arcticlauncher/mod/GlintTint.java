package com.arcticlauncher.mod;

//#if MC >= 1.13
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import com.mojang.blaze3d.platform.NativeImage;
import com.arcticlauncher.client.gfx.GlintPaint;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.TextureManager;

import com.arcticlauncher.client.Lang;
/**
 * Glint Colorizer (1.13 and newer): the shimmer on enchanted items and armor is one texture. From 1.15 it is
 * already purple, so the game's copy is replaced by one in the player's color (the same pattern, its average the
 * chosen color). In 1.13 and 1.14 it is grey and the game multiplies it by its purple (x0.5, x0.25, x0.8 on items,
 * 76% of that on armor): the copy is made so that product comes out as the chosen color.
 * A resource reload brings the game's own back; it's put in again within a second.
 */
public final class GlintTint {
	/**
	 * Every name the glint picture has had: one texture up to 1.19.3, item + entity from 1.19.4, item + armor from
	 * 1.21.5. Whichever of them the running game (or the resource pack) has gets the color.
	 */
	private static final String[] NAMES = {"enchanted_item_glint", "enchanted_glint_item", "enchanted_glint_entity", "enchanted_glint_armor"};
	private static final net.minecraft.resources.Identifier[] IDS = new net.minecraft.resources.Identifier[NAMES.length];
	static {
		for (int i = 0; i < NAMES.length; i++) {
			IDS[i] = Compat.id("minecraft", "textures/misc/" + NAMES[i] + ".png");
		}
	}
	private static final long CHECK_MS = 1000;
	/** Recoloring the same color failing this often stops the retries until the color changes. */
	private static final int MAX_FAILURES = 3;
	/** The color in the game's copy now (0: the pack's own). */
	private static int applied;
	/** What was put in for each name, to notice a reload replacing it. */
	private static final Object[] ours = new Object[NAMES.length];
	/** This game has none of the textures: nothing to color, said once. */
	private static boolean unsupported;
	private static long checkedAt;
	/** Recoloring running on the glint thread, for {@link #pendingWant} from the pack pictures {@link #pendingSource}. */
	private static CompletableFuture<byte[][]> pending;
	private static int pendingWant;
	private static byte[][] pendingSource;
	/** The last recoloring done: a reload with the same pack and color puts it back without painting again. */
	private static byte[][] cachedSource;
	private static byte[][] cachedResult;
	private static int cachedWant;
	private static int failedWant;
	private static int failures;

	private GlintTint() {}

	/**
	 * Each game tick (cheap: looks about once a second). The picture work runs on the glint thread
	 * ({@link GlintPaint}); this thread only reads the pack's bytes and uploads finished pictures.
	 */
	public static void tick() {
		ClientConfig c = ArcticClient.config();
		if (c == null || unsupported) {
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
		TextureManager textures = Minecraft.getInstance().getTextureManager();
		if (textures == null) {
			return;
		}
		int want = c.glintColor & 0xFFFFFF;
		boolean any = false;
		boolean stillOurs = true;
		for (int i = 0; i < IDS.length; i++) {
			if (ours[i] != null) {
				any = true;
				stillOurs &= textures.getTexture(IDS[i]) == ours[i];
			}
		}
		stillOurs &= any;
		if (want == 0 && !stillOurs) {
			applied = 0;
			java.util.Arrays.fill(ours, null);
			return;
		}
		if (want != 0 && want == applied && stillOurs) {
			return;
		}
		if (want != 0 && want == failedWant && failures >= MAX_FAILURES) {
			return;
		}
		byte[][] source = new byte[IDS.length][];
		boolean found = false;
		for (int i = 0; i < IDS.length; i++) {
			try {
				source[i] = original(IDS[i]);
				found |= source[i] != null;
			} catch (Exception e) {
				ArcticMod.LOG.warn("Arctic glint ({}): {}", NAMES[i], e.toString());
			}
		}
		if (!found) {
			unsupported = true;
			ArcticMod.LOG.warn("Arctic glint: this version has no glint texture to color");
			return;
		}
		if (want == 0) {
			upload(source, 0); // the pack's own pictures back: nothing to paint
			return;
		}
		if (want == cachedWant && java.util.Arrays.deepEquals(source, cachedSource)) {
			upload(cachedResult, want);
			return;
		}
		final int target = want;
		pendingWant = want;
		pendingSource = source;
		pending = GlintPaint.submit(() -> paint(source, target));
	}

	/** Takes the glint thread's finished work and uploads it if that color is still the one wanted. */
	private static void finish(int want) {
		CompletableFuture<byte[][]> done = pending;
		pending = null;
		byte[][] result;
		try {
			result = done.join();
		} catch (Exception e) {
			failures = failedWant == pendingWant ? failures + 1 : 1;
			failedWant = pendingWant;
			Throwable cause = e.getCause() != null ? e.getCause() : e;
			ArcticMod.LOG.warn("Arctic glint: {}", cause.toString());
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

	/** Recolors each pack picture (glint thread). */
	private static byte[][] paint(byte[][] source, int want) throws java.io.IOException {
		byte[][] out = new byte[source.length][];
		for (int i = 0; i < source.length; i++) {
			if (source[i] != null) {
				//#if MC < 1.15
				out[i] = GlintPaint.encode(GlintPaint.tint(GlintPaint.decode(source[i]), want, true));
				//#else
				out[i] = GlintPaint.encode(GlintPaint.tint(GlintPaint.decode(source[i]), want, false));
				//#endif
			}
		}
		return out;
	}

	/** Puts the pictures in as the game's glint textures (render thread; decoding a PNG in memory, no ImageIO). */
	private static void upload(byte[][] pngs, int want) {
		TextureManager textures = Minecraft.getInstance().getTextureManager();
		for (int i = 0; i < IDS.length; i++) {
			if (pngs[i] == null) {
				ours[i] = null;
				continue;
			}
			try {
				NativeImage image = NativeImage.read(new ByteArrayInputStream(pngs[i]));
				DynamicTexture texture = Compat.texture("Arctic glint", image); // i18n-ignore: a texture label
				Compat.registerTexture(IDS[i], texture);
				ours[i] = want == 0 ? null : textures.getTexture(IDS[i]);
			} catch (Exception e) {
				ArcticMod.LOG.warn("Arctic glint ({}): {}", NAMES[i], e.toString());
				ours[i] = null;
			}
		}
		applied = want;
	}

	/** The pack's picture with this name as PNG bytes, or null when this version has none. */
	private static byte[] original(net.minecraft.resources.Identifier id) throws java.io.IOException {
		//#if MC >= 1.19
		try (InputStream in = Minecraft.getInstance().getResourceManager().open(id)) {
		//#else
		try (InputStream in = Minecraft.getInstance().getResourceManager().getResource(id).getInputStream()) {
		//#endif
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			byte[] buffer = new byte[8192];
			for (int n; (n = in.read(buffer)) > 0;) {
				out.write(buffer, 0, n);
			}
			return out.toByteArray();
		} catch (java.io.FileNotFoundException e) {
			return null;
		}
	}
}
//#endif
