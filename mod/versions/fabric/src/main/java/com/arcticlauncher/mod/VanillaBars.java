package com.arcticlauncher.mod;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.player.LocalPlayer;
//#if MC < 1.20.5
import java.util.Random;
import net.minecraft.resources.Identifier;
//#endif

/**
 * Rideable HUD: the game's own hunger and XP bars, drawn higher up while riding. Where the game has a method
 * for a bar this calls it (moved with the GUI pose, or given the new row); where a version draws the bar
 * inline, this draws the same sprites the same way:
 * <ul>
 * <li>Hunger: 1.20.5 and newer call the game's renderFood/extractFood with the new row. Before, it is inline
 * in renderPlayerHealth, so the same loop runs here (hud/food_* sprites from 1.20.2, icons.png before).
 * <li>XP: up to 1.20.4 the game's public renderExperienceBar (bar and level), moved up. 1.20.5 to 1.21.5 split
 * it into renderExperienceBar (called) and renderExperienceLevel, which skips itself on a jumping mount, so its
 * five lines run here. 1.21.6 and newer draw a fresh ExperienceBar(Renderer) and the shared level drawing
 * (RideXpLevelMixin keeps the game from also drawing the level over the jump bar).
 * </ul>
 */
final class VanillaBars {
	//#if MC < 1.20.5
	/** The game shakes the hunger icons with a random it seeds from the tick each frame; this does the same. */
	private static final Random SHAKE = new Random();
	//#if MC >= 1.20.2
	private static final Identifier FOOD_EMPTY = Compat.id("minecraft", "hud/food_empty");
	private static final Identifier FOOD_HALF = Compat.id("minecraft", "hud/food_half");
	private static final Identifier FOOD_FULL = Compat.id("minecraft", "hud/food_full");
	private static final Identifier FOOD_EMPTY_HUNGER = Compat.id("minecraft", "hud/food_empty_hunger");
	private static final Identifier FOOD_HALF_HUNGER = Compat.id("minecraft", "hud/food_half_hunger");
	private static final Identifier FOOD_FULL_HUNGER = Compat.id("minecraft", "hud/food_full_hunger");
	//#else
	private static final Identifier ICONS = Compat.id("minecraft", "textures/gui/icons.png");
	//#endif
	//#endif

	//#if MC >= 1.21.6
	//#if MC >= 26.2
	private static net.minecraft.client.gui.contextualbar.ExperienceBar xpBar;
	//#else
	private static net.minecraft.client.gui.contextualbar.ExperienceBarRenderer xpBar;
	//#endif
	//#endif

	private VanillaBars() {}

	//#if MC >= 1.20.5
	private static com.arcticlauncher.mod.mixin.RideBarsAccess hud(Minecraft mc) {
		//#if MC >= 26.2
		return (com.arcticlauncher.mod.mixin.RideBarsAccess) mc.gui.hud;
		//#else
		return (com.arcticlauncher.mod.mixin.RideBarsAccess) mc.gui;
		//#endif
	}
	//#endif

	/** The game's hunger bar with its icons' top at {@code top}, right edge at {@code right}. */
	static boolean food(GuiGraphicsExtractor g, int top, int right) {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer p = mc.player;
		if (p == null) {
			return false;
		}
		//#if MC >= 1.20.5
		hud(mc).arctic$food(g, p, top, right);
		//#else
		int food = p.getFoodData().getFoodLevel();
		//#if MC >= 1.14
		boolean hunger = p.hasEffect(net.minecraft.world.effect.MobEffects.HUNGER);
		//#else
		boolean hunger = p.hasEffect(net.minecraft.entity.effect.StatusEffects.HUNGER);
		//#endif
		int ticks = mc.gui.getGuiTicks();
		SHAKE.setSeed(ticks * 312871L);
		boolean shake = p.getFoodData().getSaturationLevel() <= 0f && ticks % (food * 3 + 1) == 0;
		//#if MC >= 1.20
		com.mojang.blaze3d.systems.RenderSystem.enableBlend();
		//#endif
		for (int i = 0; i < 10; i++) {
			int y = shake ? top + SHAKE.nextInt(3) - 1 : top;
			int x = right - i * 8 - 9;
			//#if MC >= 1.20.2
			g.blitSprite(hunger ? FOOD_EMPTY_HUNGER : FOOD_EMPTY, x, y, 9, 9);
			if (i * 2 + 1 < food) {
				g.blitSprite(hunger ? FOOD_FULL_HUNGER : FOOD_FULL, x, y, 9, 9);
			}
			if (i * 2 + 1 == food) {
				g.blitSprite(hunger ? FOOD_HALF_HUNGER : FOOD_HALF, x, y, 9, 9);
			}
			//#else
			// icons.png row 27: the empty icon at 16 (hunger: 133), full at 52 (88), half at 61 (97).
			int u = hunger ? 52 : 16;
			icon(g, x, y, 16 + (hunger ? 13 : 0) * 9);
			if (i * 2 + 1 < food) {
				icon(g, x, y, u + 36);
			}
			if (i * 2 + 1 == food) {
				icon(g, x, y, u + 45);
			}
			//#endif
		}
		//#if MC >= 1.20
		com.mojang.blaze3d.systems.RenderSystem.disableBlend();
		//#endif
		//#endif
		return true;
	}

	//#if MC < 1.20.2
	private static void icon(GuiGraphicsExtractor g, int x, int y, int u) {
		g.blit(ICONS, x, y, 9, 9, u, 27, 9, 9, 256, 256);
	}
	//#endif

	/** The game's XP bar and level, {@code shift} pixels higher than the game draws them. */
	static void xp(GfxImpl gfx, int shift) {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer p = mc.player;
		if (p == null || mc.gameMode == null) {
			return;
		}
		GuiGraphicsExtractor g = gfx.graphics();
		int left = g.guiWidth() / 2 - 91;
		//#if MC >= 1.16
		gfx.push();
		gfx.translate(0, -shift);
		//#elif MC >= 1.15
		// Before 1.16 the game draws through the global matrix, not the PoseStack.
		com.mojang.blaze3d.systems.RenderSystem.pushMatrix();
		com.mojang.blaze3d.systems.RenderSystem.translatef(0, -shift, 0);
		//#else
		com.mojang.blaze3d.platform.GlStateManager.pushMatrix();
		com.mojang.blaze3d.platform.GlStateManager.translatef(0, -shift, 0);
		//#endif
		//#if MC >= 1.21.6
		if (xpBar == null) {
			//#if MC >= 26.2
			xpBar = new net.minecraft.client.gui.contextualbar.ExperienceBar(mc);
			//#else
			xpBar = new net.minecraft.client.gui.contextualbar.ExperienceBarRenderer(mc);
			//#endif
		}
		xpBar.extractBackground(g, mc.getDeltaTracker());
		if (mc.gameMode.hasExperience() && p.experienceLevel > 0) {
			//#if MC >= 26.2
			net.minecraft.client.gui.contextualbar.ContextualBar.extractExperienceLevel(g, mc.font, p.experienceLevel);
			//#elif MC >= 26.1
			net.minecraft.client.gui.contextualbar.ContextualBarRenderer.extractExperienceLevel(g, mc.font, p.experienceLevel);
			//#else
			net.minecraft.client.gui.contextualbar.ContextualBarRenderer.renderExperienceLevel(g, mc.font, p.experienceLevel);
			//#endif
		}
		//#elif MC >= 1.20.5
		hud(mc).arctic$xpBar(g, left);
		int level = p.experienceLevel;
		if (mc.gameMode.hasExperience() && level > 0) {
			// The game's renderExperienceLevel, which skips itself while a jump bar shows.
			String text = level + "";
			int x = (g.guiWidth() - mc.font.width(text)) / 2;
			int y = g.guiHeight() - 31 - 4;
			g.drawString(mc.font, text, x + 1, y, 0, false);
			g.drawString(mc.font, text, x - 1, y, 0, false);
			g.drawString(mc.font, text, x, y + 1, 0, false);
			g.drawString(mc.font, text, x, y - 1, 0, false);
			g.drawString(mc.font, text, x, y, 8453920, false);
		}
		//#elif MC >= 1.20
		mc.gui.renderExperienceBar(g, left);
		//#elif MC >= 1.16
		mc.gui.renderExperienceBar(g.pose(), left);
		//#else
		mc.gui.renderExperienceBar(left);
		//#endif
		//#if MC >= 1.16
		gfx.pop();
		//#elif MC >= 1.15
		com.mojang.blaze3d.systems.RenderSystem.popMatrix();
		//#else
		com.mojang.blaze3d.platform.GlStateManager.popMatrix();
		//#endif
	}
}
