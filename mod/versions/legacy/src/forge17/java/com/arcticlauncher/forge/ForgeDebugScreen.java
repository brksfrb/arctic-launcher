// i18n-ignore-file: the F3 screen's own text, as the game writes it.
package com.arcticlauncher.forge;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.DebugStyle;
import com.arcticlauncher.legacy.LegacyCompat;
import com.mojang.blaze3d.platform.GlStateManager;
import java.util.List;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;

/**
 * The Debug Screen mod on Forge 1.7.10. Forge collects the F3 text in two lists other mods add to, so the lists
 * themselves are drawn styled (DebugScreen17, for the game's own HUD, writes the lines anew and would lose the rest).
 */
final class ForgeDebugScreen {
	private static final int WHITE = 0xFFFFFF;
	private static final int LINE = 10;

	private ForgeDebugScreen() {
	}

	/** Draws the F3 text if F3 is open and the mod is on (true), else leaves it to Forge (false). */
	static boolean draw(List<String> left, List<String> right) {
		ClientConfig c = ArcticClient.config();
		MinecraftClient mc = MinecraftClient.getInstance();
		// A mod with an F3 screen of its own (Angelica) passes no lines here, or made-up ones without the real FPS: its screen stays.
		if (c == null || !c.debugStyle || !mc.options.debugEnabled || left.isEmpty() || left.get(0) == null
				|| !left.get(0).contains(mc.fpsDebugString)) {
			return false;
		}
		TextRenderer font = mc.textRenderer;
		float factor = DebugStyle.scale(c);
		int width = LegacyCompat.window(mc).getWidth();
		GlStateManager.pushMatrix();
		GlStateManager.scale(factor, factor, 1f);
		column(left, c, font, -1);
		GlStateManager.popMatrix();
		GlStateManager.pushMatrix();
		GlStateManager.translate(width * (1f - factor), 0f, 0f);
		GlStateManager.scale(factor, factor, 1f);
		column(right, c, font, width);
		GlStateManager.popMatrix();
		return true;
	}

	/** One column from the top: at the left, or ending at {@code rightEdge} when that is not negative. */
	private static void column(List<String> lines, ClientConfig c, TextRenderer font, int rightEdge) {
		int y = 2;
		boolean gap = true;
		for (String line : lines) {
			String shown = line == null ? null : shown(line, c);
			if (shown == null) {
				// An empty line is a gap, never two in a row (a hidden group leaves its gap to the next).
				if (line == null && !gap) {
					y += LINE;
					gap = true;
				}
				continue;
			}
			String text = DebugStyle.color(shown, c);
			font.draw(text, rightEdge < 0 ? 2 : rightEdge - font.getStringWidth(text) - 2, y, WHITE, true);
			y += LINE;
			gap = false;
		}
	}

	/** The line as shown: null when its group is hidden, without its half when only the version or FPS is. */
	static String shown(String line, ClientConfig c) {
		if (line.startsWith("Minecraft 1.7.10 (")) {
			boolean version = !DebugStyle.Group.VERSION.hidden(c);
			boolean fps = !DebugStyle.Group.FPS.hidden(c);
			if (version && fps) {
				return line;
			}
			return version ? "Minecraft 1.7.10" : fps ? line.substring("Minecraft 1.7.10 (".length(), line.length() - 1) : null;
		}
		DebugStyle.Group group = group(line);
		return group != null && group.hidden(c) ? null : line;
	}

	/** The group of one of the game's lines; null for Forge's brand lines and other mods' (always shown). */
	static DebugStyle.Group group(String line) {
		if (line.startsWith("C: ") || line.startsWith("MultiplayerChunkCache")) {
			return DebugStyle.Group.CHUNKS;
		}
		if (line.startsWith("E: ") || line.startsWith("P: ")) {
			return DebugStyle.Group.ENTITIES_AND_PARTICLES;
		}
		if (line.startsWith("x: ") || line.startsWith("y: ") || line.startsWith("z: ") || line.startsWith("ws: ")) {
			return DebugStyle.Group.COORDINATES;
		}
		if (line.startsWith("f: ")) {
			return DebugStyle.Group.FACING;
		}
		if (line.startsWith("lc: ")) {
			return DebugStyle.Group.LIGHT;
		}
		if (line.startsWith("shader: ") || line.startsWith("Used memory: ") || line.startsWith("Allocated memory: ")) {
			return DebugStyle.Group.SYSTEM;
		}
		return null;
	}
}
