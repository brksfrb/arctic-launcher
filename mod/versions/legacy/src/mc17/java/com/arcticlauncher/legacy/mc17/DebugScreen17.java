// i18n-ignore-file: the F3 screen's own text, as the game writes it.
package com.arcticlauncher.legacy.mc17;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.DebugStyle;
import com.arcticlauncher.legacy.LegacyCompat;
import com.mojang.blaze3d.platform.GlStateManager;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.entity.player.ClientPlayerEntity;
import net.minecraft.util.math.Axis;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.LightType;
import net.minecraft.world.chunk.Chunk;

/**
 * The Debug Screen mod on 1.7.10, whose F3 text is drawn line by line inside the HUD (1.8 gathered it into two lists
 * a mixin can style): while the mod is on, the same lines are drawn here instead, each in its group so a hidden group
 * goes, with colored labels and values and the chosen text size.
 */
public final class DebugScreen17 {
	private static final int WHITE = 0xFFFFFF;
	private static final int GRAY = 0xE0E0E0;

	private DebugScreen17() {
	}

	/** One line and the group it belongs to. */
	private static final class Line {
		final String text;
		final DebugStyle.Group group;

		Line(String text, DebugStyle.Group group) {
			this.text = text;
			this.group = group;
		}
	}

	/** Draws the F3 text if the mod is on (true), else leaves it to the game (false). */
	public static boolean draw() {
		ClientConfig c = ArcticClient.config();
		MinecraftClient mc = MinecraftClient.getInstance();
		ClientPlayerEntity p = mc.player;
		if (c == null || !c.debugStyle || p == null || mc.world == null) {
			return false;
		}
		// The game's top lines (10 apart from y 2), then the player's (8 apart from y 64), then the memory at the right.
		List<Line> top = new ArrayList<Line>();
		boolean version = !DebugStyle.Group.VERSION.hidden(c);
		boolean fps = !DebugStyle.Group.FPS.hidden(c);
		if (version || fps) {
			top.add(new Line(version && fps ? "Minecraft 1.7.10 (" + mc.fpsDebugString + ")" : version ? "Minecraft 1.7.10" : mc.fpsDebugString, null));
		}
		top.add(new Line(mc.method_2955(), DebugStyle.Group.CHUNKS));
		top.add(new Line(mc.method_2956(), DebugStyle.Group.ENTITIES_AND_PARTICLES));
		top.add(new Line(mc.method_2958(), DebugStyle.Group.ENTITIES_AND_PARTICLES));
		top.add(new Line(mc.method_2957(), DebugStyle.Group.CHUNKS));

		List<Line> player = new ArrayList<Line>();
		int x = MathHelper.floor(p.x);
		int y = MathHelper.floor(p.y);
		int z = MathHelper.floor(p.z);
		player.add(new Line(String.format("x: %.5f (%d) // c: %d (%d)", p.x, x, x >> 4, x & 15), DebugStyle.Group.COORDINATES));
		player.add(new Line(String.format("y: %.3f (feet pos, %.3f eyes pos)", p.boundingBox.minY, p.y), DebugStyle.Group.COORDINATES));
		player.add(new Line(String.format("z: %.5f (%d) // c: %d (%d)", p.z, z, z >> 4, z & 15), DebugStyle.Group.COORDINATES));
		int facing = MathHelper.floor(p.yaw * 4.0F / 360.0F + 0.5) & 3;
		player.add(new Line("f: " + facing + " (" + Axis.NAMES[facing] + ") / " + MathHelper.wrapDegrees(p.yaw), DebugStyle.Group.FACING));
		if (mc.world.isPosLoaded(x, y, z)) {
			Chunk chunk = mc.world.getChunkFromPos(x, z);
			player.add(new Line("lc: " + (chunk.getHighestNonEmptySectionYOffset() + 15) + " b: "
					+ chunk.getBiome(x & 15, z & 15, mc.world.getBiomeSource()).name + " bl: "
					+ chunk.method_3890(LightType.BLOCK, x & 15, y, z & 15) + " sl: " + chunk.method_3890(LightType.SKY, x & 15, y, z & 15)
					+ " rl: " + chunk.method_3905(x & 15, y, z & 15, 0), DebugStyle.Group.LIGHT));
		}
		player.add(new Line(String.format("ws: %.3f, fs: %.3f, g: %b, fl: %d", p.abilities.getWalkSpeed(), p.abilities.getFlySpeed(), p.onGround,
				mc.world.getHighestBlockY(x, z)), DebugStyle.Group.COORDINATES));
		if (mc.gameRenderer != null && mc.gameRenderer.areShadersSupported()) {
			player.add(new Line(String.format("shader: %s", mc.gameRenderer.getShader().getName()), DebugStyle.Group.SYSTEM));
		}

		List<Line> right = new ArrayList<Line>();
		long max = Runtime.getRuntime().maxMemory();
		long total = Runtime.getRuntime().totalMemory();
		long used = total - Runtime.getRuntime().freeMemory();
		right.add(new Line("Used memory: " + used * 100L / max + "% (" + used / 1024L / 1024L + "MB) of " + max / 1024L / 1024L + "MB",
				DebugStyle.Group.SYSTEM));
		right.add(new Line("Allocated memory: " + total * 100L / max + "% (" + total / 1024L / 1024L + "MB)", DebugStyle.Group.SYSTEM));

		TextRenderer font = mc.textRenderer;
		float factor = DebugStyle.scale(c);
		int width = LegacyCompat.window(mc).getWidth();
		GlStateManager.pushMatrix();
		GlStateManager.scale(factor, factor, 1f);
		int at = 2;
		int shown = 0;
		for (Line line : top) {
			if (visible(line, c)) {
				font.draw(DebugStyle.color(line.text, c), 2, at, WHITE, true);
				at += 10;
				shown++;
			}
		}
		at = shown == 0 ? 2 : at + 12;
		for (Line line : player) {
			if (visible(line, c)) {
				font.draw(DebugStyle.color(line.text, c), 2, at, GRAY, true);
				at += 8;
			}
		}
		GlStateManager.popMatrix();
		GlStateManager.pushMatrix();
		GlStateManager.translate(width * (1f - factor), 0f, 0f);
		GlStateManager.scale(factor, factor, 1f);
		at = 2;
		for (Line line : right) {
			if (visible(line, c)) {
				String text = DebugStyle.color(line.text, c);
				font.draw(text, width - font.getStringWidth(text) - 2, at, GRAY, true);
				at += 10;
			}
		}
		GlStateManager.popMatrix();
		return true;
	}

	private static boolean visible(Line line, ClientConfig c) {
		return line.text != null && (line.group == null || !line.group.hidden(c));
	}
}
