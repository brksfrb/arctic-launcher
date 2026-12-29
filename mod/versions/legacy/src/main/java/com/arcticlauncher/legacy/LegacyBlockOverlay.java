package com.arcticlauncher.legacy;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.feature.BlockOverlay;
import com.mojang.blaze3d.platform.GlStateManager;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.math.Box;
import org.lwjgl.opengl.GL11;

/** Renders the translucent Block Overlay fill on Legacy 1.7.10-1.12.2. */
public final class LegacyBlockOverlay {
	private LegacyBlockOverlay() {}

	/** Draw filled faces around an already camera-relative selection {@code box}. */
	public static void drawBox(Box box) {
		int argb = BlockOverlay.effectiveArgb(ArcticClient.config(), System.currentTimeMillis());
		if (argb == 0 || box == null) {
			return;
		}
		drawRaw(box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ, argb);
	}

	//#if MC < 1.8
	public static void drawAimed17(
			net.minecraft.entity.player.PlayerEntity player,
			net.minecraft.util.hit.BlockHitResult hit,
			int execute,
			float tickDelta) {
		int argb = BlockOverlay.effectiveArgb(ArcticClient.config(), System.currentTimeMillis());
		if (argb == 0 || execute != 0 || player == null || hit == null
				|| hit.hitResult != net.minecraft.util.hit.HitResultType.BLOCK) {
			return;
		}
		MinecraftClient mc = MinecraftClient.getInstance();
		if (mc == null || mc.world == null) {
			return;
		}
		net.minecraft.block.Block block = mc.world.getBlock(hit.x, hit.y, hit.z);
		if (block == null || block.getMaterial() == net.minecraft.block.material.Material.AIR) {
			return;
		}
		block.setBoundingBox(mc.world, hit.x, hit.y, hit.z);
		Box box = block.getSelectionBox(mc.world, hit.x, hit.y, hit.z);
		if (box == null) {
			return;
		}
		double camX = player.prevTickX + (player.x - player.prevTickX) * tickDelta;
		double camY = player.prevTickY + (player.y - player.prevTickY) * tickDelta;
		double camZ = player.prevTickZ + (player.z - player.prevTickZ) * tickDelta;
		drawRaw(box.minX - camX, box.minY - camY, box.minZ - camZ,
				box.maxX - camX, box.maxY - camY, box.maxZ - camZ, argb);
	}
	//#endif

	private static void drawRaw(
			double minX, double minY, double minZ,
			double maxX, double maxY, double maxZ,
			int argb) {
		float r = ((argb >>> 16) & 0xFF) / 255f;
		float g = ((argb >>> 8) & 0xFF) / 255f;
		float b = (argb & 0xFF) / 255f;
		float a = ((argb >>> 24) & 0xFF) / 255f;
		GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
		GlStateManager.disableTexture();
		GlStateManager.disableLighting();
		GlStateManager.disableCull();
		GlStateManager.enableBlend();
		GlStateManager.blendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
		GlStateManager.depthMask(false);
		GL11.glColor4f(r, g, b, a);
		GL11.glBegin(GL11.GL_QUADS);
		BlockOverlay.emitBoxQuads(minX, minY, minZ, maxX, maxY, maxZ, GL11::glVertex3d);
		GL11.glEnd();
		GL11.glPopAttrib();
	}
}
