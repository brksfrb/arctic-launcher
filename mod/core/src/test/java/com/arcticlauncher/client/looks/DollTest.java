package com.arcticlauncher.client.looks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * The Cosmetics screen's stand-in player: drawn from a skin alone (no world, no entity, no game
 * renderer), the same picture from the same inputs, each part where the game's model has it.
 */
class DollTest {
	private static final int RED = 0xFFE00000;
	private static final int BLUE = 0xFF0000E0;
	private static final int GREEN = 0xFF00E000;
	private static final int YELLOW = 0xFFE0E000;
	private static final int CYAN = 0xFF00E0E0;
	private static final int MAGENTA = 0xFFE000E0;
	private static final int WHITE = 0xFFFFFFFF;
	private static final int W = 200;
	private static final int H = 320;
	/** Pixels per skin pixel: the 32-pixel-tall player fills the height. */
	private static final float PX = H / 32f;

	private static void fill(int[] skin, int x0, int y0, int w, int h, int color) {
		for (int y = y0; y < y0 + h; y++) {
			for (int x = x0; x < x0 + w; x++) {
				skin[y * 64 + x] = color;
			}
		}
	}

	/** A skin with one color per part (the outer layer empty) and a white face. */
	private static Pixels skin() {
		int[] argb = new int[64 * 64];
		fill(argb, 0, 0, 32, 16, RED);
		fill(argb, 8, 8, 8, 8, WHITE);
		fill(argb, 16, 16, 24, 16, BLUE);
		fill(argb, 40, 16, 16, 16, GREEN);
		fill(argb, 32, 48, 16, 16, YELLOW);
		fill(argb, 0, 16, 16, 16, CYAN);
		fill(argb, 16, 48, 16, 16, MAGENTA);
		return new Pixels(64, 64, argb);
	}

	private static Raster draw(Doll.Outfit outfit, float yaw) {
		Raster r = new Raster(W, H);
		r.scale = PX * 16f;
		r.centerX = W / 2f;
		r.centerY = H / 2f;
		new Doll().draw(r, outfit, yaw, 0f, -1f);
		return r;
	}

	/** The pixel at skin-pixel (x, y) of the front view: x from the player's middle, y down from the top of the head. */
	private static int at(Raster r, float x, float y) {
		return r.color[Math.round(y * PX) * W + Math.round(W / 2f + x * PX)];
	}

	/** Which color a shaded pixel was: its channels above half. */
	private static int hue(int argb) {
		if (argb >>> 24 == 0) {
			return 0;
		}
		return 0xFF000000 | ((argb >> 16 & 255) > 90 ? 0xE00000 : 0) | ((argb >> 8 & 255) > 90 ? 0xE000 : 0) | ((argb & 255) > 90 ? 0xE0 : 0);
	}

	@Test
	void everyPartIsWhereTheGamesModelHasIt() {
		Doll.Outfit outfit = new Doll.Outfit();
		outfit.skin = skin();
		Raster front = draw(outfit, 0f);
		assertEquals(0xFFE0E0E0, hue(at(front, 0, 4)), "the face");
		assertEquals(BLUE, hue(at(front, 0, 14)), "the body");
		// Facing you, the player's right arm and leg are on your left.
		assertEquals(GREEN, hue(at(front, -6, 14)), "right arm");
		assertEquals(YELLOW, hue(at(front, 6, 14)), "left arm");
		assertEquals(CYAN, hue(at(front, -2, 26)), "right leg");
		assertEquals(MAGENTA, hue(at(front, 2, 26)), "left leg");
		assertEquals(0, at(front, 7, 4), "nothing beside the head");
		assertEquals(0, at(front, 9, 14), "nothing past the arm");
		// From behind: the back of the head, and the arms have changed sides.
		Raster back = draw(outfit, (float) Math.PI);
		assertEquals(RED, hue(at(back, 0, 4)));
		assertEquals(YELLOW, hue(at(back, -6, 14)));
		assertEquals(GREEN, hue(at(back, 6, 14)));
	}

	@Test
	void slimArmsAreAPixelNarrower() {
		Doll.Outfit classic = new Doll.Outfit();
		classic.skin = skin();
		Doll.Outfit slim = new Doll.Outfit();
		slim.skin = skin();
		slim.slim = true;
		assertEquals(GREEN, hue(at(draw(classic, 0f), -7.5f, 14)));
		assertEquals(0, at(draw(slim, 0f), -7.5f, 14));
		assertEquals(GREEN, hue(at(draw(slim, 0f), -6.5f, 14)));
	}

	@Test
	void theOuterLayerShowsOverTheSkin() {
		Pixels skin = skin();
		// A hat: the outer head's front.
		fill(skin.argb, 40, 8, 8, 8, MAGENTA);
		Doll.Outfit outfit = new Doll.Outfit();
		outfit.skin = skin;
		assertEquals(MAGENTA, hue(at(draw(outfit, 0f), 0, 4)));
	}

	@Test
	void aCapeHangsBehindAndOnlyShowsFromBehind() {
		int[] cape = new int[64 * 32];
		Arrays.fill(cape, 0xFFE07000);
		Doll.Outfit outfit = new Doll.Outfit();
		outfit.skin = skin();
		outfit.cape = new Pixels(64, 32, cape);
		assertEquals(BLUE, hue(at(draw(outfit, 0f), 0, 14)), "the body hides it from the front");
		int behind = at(draw(outfit, (float) Math.PI), 0, 14);
		assertTrue((behind >> 16 & 255) > 90 && (behind & 255) < 60, "the cape covers the back: " + Integer.toHexString(behind));
	}

	@Test
	void anAnimatedCapeShowsTheFrameAsked() {
		// Two frames stacked: orange, then green.
		int[] strip = new int[64 * 64];
		Arrays.fill(strip, 0, 64 * 32, 0xFFE07000);
		Arrays.fill(strip, 64 * 32, 64 * 64, 0xFF00E000);
		Doll.Outfit outfit = new Doll.Outfit();
		outfit.skin = skin();
		outfit.cape = new Pixels(64, 64, strip);
		outfit.capeFrames = 2;
		outfit.capeFrame = 1;
		assertEquals(GREEN, hue(at(draw(outfit, (float) Math.PI), 0, 14)));
	}

	@Test
	void theSameInputsGiveTheSamePicture() {
		Doll.Outfit outfit = new Doll.Outfit();
		outfit.skin = skin();
		assertTrue(Arrays.equals(draw(outfit, 0.7f).color, draw(outfit, 0.7f).color));
		assertFalse(Arrays.equals(draw(outfit, 0.7f).color, draw(outfit, 0.9f).color));
	}

	@Test
	void aCosmeticIsDrawnOnThePartItHangsOff() {
		// A 2×2×2 block above the head, in the game's cosmetic format.
		String json = "{\"minecraft:geometry\":[{\"description\":{\"texture_width\":16,\"texture_height\":16},\"bones\":["
				+ "{\"name\":\"head\",\"pivot\":[0,24,0],\"cubes\":[{\"origin\":[-1,33,-1],\"size\":[2,2,2],\"uv\":[0,0]}]}]}]}";
		Cosmetics.Item item = new Cosmetics.Item("block", "Block", "head", false, "m", "t", null, null, null);
		item.geometry = Geometry.parse(new com.google.gson.JsonParser().parse(json));
		Doll.Worn worn = new Doll.Worn(item, Fit.NONE);
		worn.texture = Pixels.solid(0xFFE07000);
		Doll.Outfit outfit = new Doll.Outfit();
		outfit.skin = skin();
		outfit.worn = Arrays.asList(worn);
		// Skin pixel y = -2: two above the head's top, off the top of this picture, so look lower: move the view down.
		Raster r = new Raster(W, H);
		r.scale = PX * 16f;
		r.centerX = W / 2f;
		r.centerY = H / 2f + 4 * PX;
		new Doll().draw(r, outfit, 0f, 0f, -1f);
		int above = r.color[Math.round(2f * PX) * W + W / 2];
		assertTrue((above >> 16 & 255) > 90 && (above & 255) < 60, Integer.toHexString(above));
		// Alone (a card's picture): only the block is drawn, and measuring finds it.
		Doll.Outfit alone = new Doll.Outfit();
		alone.worn = Arrays.asList(worn);
		Raster measure = new Raster(8, 8);
		measure.measuring = true;
		new Doll().draw(measure, alone, 0f, 0f, -1f);
		assertEquals(2f / 16f, measure.bounds[2] - measure.bounds[0], 1e-4f);
		assertEquals(2f / 16f, measure.bounds[3] - measure.bounds[1], 1e-4f);
		assertEquals(0, measure.drawn());
	}

	@Test
	void nearerSurfacesCoverFartherOnesWhateverTheOrder() {
		Raster r = new Raster(4, 4);
		r.scale = 1f;
		r.texture = Pixels.WHITE;
		// Near (z = 0) first, then far (z = -1) over the same pixels.
		r.triangle(0, 0, 0, 0, 0, RED, 4, 0, 0, 0, 0, RED, 0, -4, 0, 0, 0, RED, false);
		r.triangle(0, 0, -1, 0, 0, BLUE, 4, 0, -1, 0, 0, BLUE, 0, -4, -1, 0, 0, BLUE, false);
		assertEquals(RED, r.color[0]);
		// See-through texels don't cover; half see-through ones blend and leave the depth alone.
		Raster glass = new Raster(4, 4);
		glass.scale = 1f;
		glass.texture = Pixels.solid(0x80FFFFFF);
		glass.triangle(0, 0, 0, 0, 0, WHITE, 4, 0, 0, 0, 0, WHITE, 0, -4, 0, 0, 0, WHITE, false);
		assertEquals(0x80, glass.color[0] >>> 24);
		glass.texture = Pixels.WHITE;
		glass.triangle(0, 0, -1, 0, 0, BLUE, 4, 0, -1, 0, 0, BLUE, 0, -4, -1, 0, 0, BLUE, false);
		assertEquals(BLUE, glass.color[0], "what is behind glass is still drawn");
		glass.texture = Pixels.solid(0x00FFFFFF);
		glass.triangle(0, 0, 1, 0, 0, WHITE, 4, 0, 1, 0, 0, WHITE, 0, -4, 1, 0, 0, WHITE, false);
		assertEquals(BLUE, glass.color[0]);
	}

	@Test
	void clearingAndShrinkingOnlyWhatWasDrawnGiveTheSamePicture() {
		Doll.Outfit outfit = new Doll.Outfit();
		outfit.skin = skin();
		Raster r = new Raster(W, H);
		r.scale = PX * 16f * 0.5f;
		r.centerX = W / 2f;
		r.centerY = H / 2f;
		Doll doll = new Doll();
		// Two pictures in a row into the same raster: nothing of the first is left in the second.
		doll.draw(r, outfit, 1.2f, 0.3f, -1f);
		r.clear();
		doll.draw(r, outfit, 0f, 0f, -1f);
		Raster fresh = new Raster(W, H);
		fresh.scale = r.scale;
		fresh.centerX = r.centerX;
		fresh.centerY = r.centerY;
		new Doll().draw(fresh, outfit, 0f, 0f, -1f);
		assertTrue(Arrays.equals(fresh.color, r.color));
		int[] whole = new int[(W / 2) * (H / 2)];
		int[] drawnOnly = new int[(W / 2) * (H / 2)];
		Arrays.fill(drawnOnly, 0xFF123456);
		r.shrinkInto(whole, 2);
		r.shrinkDrawnInto(drawnOnly, 2);
		assertTrue(Arrays.equals(whole, drawnOnly));
		r.clear();
		r.shrinkDrawnInto(drawnOnly, 2);
		for (int c : drawnOnly) {
			assertEquals(0, c);
		}
		for (int c : r.color) {
			assertEquals(0, c);
		}
	}

	@Test
	void shrinkingAveragesEachBlock() {
		Raster r = new Raster(4, 2);
		Arrays.fill(r.color, 0);
		r.color[0] = 0xFFFF0000;
		r.color[1] = 0xFFFF0000;
		r.color[4] = 0xFFFF0000;
		r.color[5] = 0xFFFF0000;
		r.color[2] = 0xFF0000FF;
		int[] out = new int[2];
		r.shrinkInto(out, 2);
		assertEquals(0xFFFF0000, out[0]);
		assertEquals(0x3F0000FF, out[1], "a quarter covered: a quarter as solid, the color unchanged");
	}
}
