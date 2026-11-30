package com.arcticlauncher.legacy;

import com.mojang.blaze3d.platform.GlStateManager;
import java.util.Random;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawableHelper;
import net.minecraft.client.util.Window;
import net.minecraft.entity.player.ClientPlayerEntity;
import org.lwjgl.opengl.GL11;

/**
 * Rideable HUD on 1.8.9 to 1.12.2: the game's own hunger and XP bars, drawn higher up while riding. The XP bar
 * (and its level) is the game's public renderExperienceBar, moved up with the GL matrix. The hunger bar is
 * inline in renderStatusBars, so the same loop runs here: icons.png's food icons, the hunger effect's green
 * ones, and the shake when saturation is gone.
 */
final class LegacyVanillaBars {
	/** The game shakes the hunger icons with a random it seeds from the tick each frame; this does the same. */
	private static final Random SHAKE = new Random();

	private LegacyVanillaBars() {}

	static boolean food(int top, int right) {
		MinecraftClient mc = MinecraftClient.getInstance();
		ClientPlayerEntity p = mc.player;
		if (p == null || mc.inGameHud == null) {
			return false;
		}
		int food = p.getHungerManager().getFoodLevel();
		//#if MC >= 1.9
		boolean hunger = p.hasStatusEffect(net.minecraft.entity.effect.StatusEffects.HUNGER);
		//#else
		boolean hunger = p.hasStatusEffect(net.minecraft.entity.effect.StatusEffect.HUNGER);
		//#endif
		int ticks = mc.inGameHud.getTicks();
		SHAKE.setSeed(ticks * 312871L);
		boolean shake = p.getHungerManager().getSaturationLevel() <= 0f && ticks % (food * 3 + 1) == 0;
		mc.getTextureManager().bindTexture(DrawableHelper.GUI_ICONS_TEXTURE);
		GlStateManager.enableBlend();
		GlStateManager.blendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ONE, GL11.GL_ZERO);
		GlStateManager.color(1f, 1f, 1f, 1f);
		// icons.png row 27: the empty icon at 16 (hunger: 133), full at 52 (88), half at 61 (97).
		int u = hunger ? 52 : 16;
		for (int i = 0; i < 10; i++) {
			int y = shake ? top + SHAKE.nextInt(3) - 1 : top;
			int x = right - i * 8 - 9;
			icon(x, y, 16 + (hunger ? 13 : 0) * 9);
			if (i * 2 + 1 < food) {
				icon(x, y, u + 36);
			}
			if (i * 2 + 1 == food) {
				icon(x, y, u + 45);
			}
		}
		return true;
	}

	private static void icon(int x, int y, int u) {
		DrawableHelper.drawTexture(x, y, u, 27, 9, 9, 9, 9, 256, 256);
	}

	/** The game's XP bar and level, {@code shift} pixels higher than the game draws them. */
	static void xp(int shift) {
		MinecraftClient mc = MinecraftClient.getInstance();
		if (mc.player == null || mc.inGameHud == null) {
			return;
		}
		Window window = new Window(mc);
		GlStateManager.pushMatrix();
		GlStateManager.translate(0f, -shift, 0f);
		GlStateManager.enableBlend();
		GlStateManager.blendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ONE, GL11.GL_ZERO);
		GlStateManager.color(1f, 1f, 1f, 1f);
		mc.inGameHud.renderExperienceBar(window, window.getWidth() / 2 - 91);
		GlStateManager.color(1f, 1f, 1f, 1f);
		GlStateManager.popMatrix();
	}
}
