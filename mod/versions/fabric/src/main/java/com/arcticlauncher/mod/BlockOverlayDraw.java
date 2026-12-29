package com.arcticlauncher.mod;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.feature.BlockOverlay;
import net.minecraft.world.phys.shapes.VoxelShape;

//#if MC >= 1.15
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
//#endif
//#if MC >= 26.2
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderTypes;
//#elif MC >= 1.21.11
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.rendertype.RenderTypes;
//#elif MC >= 1.20
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
//#elif MC >= 1.15
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.Tesselator;
//#else
import com.mojang.blaze3d.platform.GlStateManager;
import org.lwjgl.opengl.GL11;
//#endif

/** Renders the Block Overlay translucent fill inside the block-outline pass across Fabric 1.13.2-26.4. */
public final class BlockOverlayDraw {
	private BlockOverlayDraw() {}

	//#if MC >= 26.2
	public static void submit(PoseStack pose, SubmitNodeCollector collector, VoxelShape shape) {
		int argb = BlockOverlay.effectiveArgb(ArcticClient.config(), System.currentTimeMillis());
		if (argb == 0 || shape == null || shape.isEmpty()) {
			return;
		}
		collector.submitCustomGeometry(pose, RenderTypes.debugQuads(), (p, out) ->
				emitShape(p.pose(), out, shape, 0, 0, 0, argb));
	}
	//#elif MC >= 1.20
	public static void draw(PoseStack pose, VoxelShape shape, double ox, double oy, double oz) {
		int argb = BlockOverlay.effectiveArgb(ArcticClient.config(), System.currentTimeMillis());
		if (argb == 0 || shape == null || shape.isEmpty()) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) {
			return;
		}
		MultiBufferSource.BufferSource source = mc.renderBuffers().bufferSource();
		//#if MC >= 1.21.11
		VertexConsumer out = source.getBuffer(RenderTypes.debugQuads());
		emitShape(pose.last().pose(), out, shape, ox, oy, oz, argb);
		source.endBatch(RenderTypes.debugQuads());
		//#else
		VertexConsumer out = source.getBuffer(RenderType.debugQuads());
		emitShape(pose.last().pose(), out, shape, ox, oy, oz, argb);
		source.endBatch(RenderType.debugQuads());
		//#endif
	}
	//#elif MC >= 1.15
	public static void draw(PoseStack pose, VoxelShape shape, double ox, double oy, double oz) {
		int argb = BlockOverlay.effectiveArgb(ArcticClient.config(), System.currentTimeMillis());
		if (argb == 0 || shape == null || shape.isEmpty()) {
			return;
		}
		float r = ((argb >>> 16) & 0xFF) / 255f;
		float g = ((argb >>> 8) & 0xFF) / 255f;
		float b = (argb & 0xFF) / 255f;
		float a = ((argb >>> 24) & 0xFF) / 255f;
		Tesselator tess = Tesselator.getInstance();
		BufferBuilder buf = tess.getBuilder();
		RenderSystem.enableBlend();
		RenderSystem.defaultBlendFunc();
		RenderSystem.disableCull();
		RenderSystem.depthMask(false);
		//#if MC >= 1.17
		RenderSystem.setShader(net.minecraft.client.renderer.GameRenderer::getPositionColorShader);
		buf.begin(com.mojang.blaze3d.vertex.VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
		//#else
		RenderSystem.disableTexture();
		buf.begin(org.lwjgl.opengl.GL11.GL_QUADS, DefaultVertexFormat.POSITION_COLOR);
		//#endif
		final Object m = pose.last().pose();
		emitShapeImmediate(m, buf, shape, ox, oy, oz, r, g, b, a);
		tess.end();
		RenderSystem.depthMask(true);
		RenderSystem.enableCull();
		RenderSystem.disableBlend();
		//#if MC < 1.17
		RenderSystem.enableTexture();
		//#endif
	}
	//#else
	public static void drawLegacy(VoxelShape shape, double ox, double oy, double oz) {
		int argb = BlockOverlay.effectiveArgb(ArcticClient.config(), System.currentTimeMillis());
		if (argb == 0 || shape == null || shape.isEmpty()) {
			return;
		}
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
		shape.forAllBoxes((x0, y0, z0, x1, y1, z1) ->
				BlockOverlay.emitBoxQuads(x0 + ox, y0 + oy, z0 + oz, x1 + ox, y1 + oy, z1 + oz, GL11::glVertex3d));
		GL11.glEnd();
		GL11.glPopAttrib();
	}
	//#endif

	//#if MC >= 1.20
	private static void emitShape(
			org.joml.Matrix4f matrix, VertexConsumer out,
			VoxelShape shape, double ox, double oy, double oz, int argb) {
		//#if MC >= 1.21
		shape.forAllBoxes((x0, y0, z0, x1, y1, z1) ->
				BlockOverlay.emitBoxQuads(x0 + ox, y0 + oy, z0 + oz, x1 + ox, y1 + oy, z1 + oz,
						(vx, vy, vz) -> out.addVertex(matrix, (float) vx, (float) vy, (float) vz).setColor(argb)));
		//#else
		final float r = ((argb >>> 16) & 0xFF) / 255f;
		final float g = ((argb >>> 8) & 0xFF) / 255f;
		final float b = (argb & 0xFF) / 255f;
		final float a = ((argb >>> 24) & 0xFF) / 255f;
		shape.forAllBoxes((x0, y0, z0, x1, y1, z1) ->
				BlockOverlay.emitBoxQuads(x0 + ox, y0 + oy, z0 + oz, x1 + ox, y1 + oy, z1 + oz,
						(vx, vy, vz) -> out.vertex(matrix, (float) vx, (float) vy, (float) vz).color(r, g, b, a).endVertex()));
		//#endif
	}
	//#elif MC >= 1.19.3
	private static void emitShapeImmediate(
			Object matrix, BufferBuilder buf,
			VoxelShape shape, double ox, double oy, double oz,
			float r, float g, float b, float a) {
		org.joml.Matrix4f m = (org.joml.Matrix4f) matrix;
		shape.forAllBoxes((x0, y0, z0, x1, y1, z1) ->
				BlockOverlay.emitBoxQuads(x0 + ox, y0 + oy, z0 + oz, x1 + ox, y1 + oy, z1 + oz,
						(vx, vy, vz) -> buf.vertex(m, (float) vx, (float) vy, (float) vz).color(r, g, b, a).endVertex()));
	}
	//#elif MC >= 1.15
	private static void emitShapeImmediate(
			Object matrix, BufferBuilder buf,
			VoxelShape shape, double ox, double oy, double oz,
			float r, float g, float b, float a) {
		com.mojang.math.Matrix4f m = (com.mojang.math.Matrix4f) matrix;
		shape.forAllBoxes((x0, y0, z0, x1, y1, z1) ->
				BlockOverlay.emitBoxQuads(x0 + ox, y0 + oy, z0 + oz, x1 + ox, y1 + oy, z1 + oz,
						(vx, vy, vz) -> buf.vertex(m, (float) vx, (float) vy, (float) vz).color(r, g, b, a).endVertex()));
	}
	//#endif
}
