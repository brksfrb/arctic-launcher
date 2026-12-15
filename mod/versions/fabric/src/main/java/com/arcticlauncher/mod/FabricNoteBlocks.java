package com.arcticlauncher.mod;

import com.arcticlauncher.client.feature.NoteBlocks;
import java.util.Collections;
import java.util.List;
import net.minecraft.client.Minecraft;
//#if MC >= 1.15 && MC < 1.19.4
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
//#if MC >= 1.19.3
import org.joml.Matrix4f;
//#else
import com.mojang.math.Matrix4f;
//#endif
//#elif MC < 1.14
import com.mojang.blaze3d.platform.GlStateManager;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
//#endif
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.state.BlockState;

/** From 1.13 on both properties are available even on a silent note block. */
public final class FabricNoteBlocks {
	private static final double LABEL_Y = 1.22;
	// renderFloatingText adds this offset internally. Match it when rendering the glyphs ourselves.
	private static final double TEXT_Y = LABEL_Y + 0.07;

	private static final NoteBlocks.Nearby<ClientLevel, BlockPos> NEARBY = new NoteBlocks.Nearby<ClientLevel, BlockPos>() {
		private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

		@Override
		protected BlockPos find(ClientLevel level, int x, int y, int z) {
			cursor.set(x, y, z);
			return level.getBlockState(cursor).getBlock() instanceof NoteBlock ? cursor.immutable() : null;
		}
	};

	private FabricNoteBlocks() {}

	private static String label(ClientLevel level, BlockPos pos) {
		BlockState state = level.getBlockState(pos);
		if (!(state.getBlock() instanceof NoteBlock)) return null;
		return NoteBlocks.label(state.getValue(NoteBlock.NOTE), state.getValue(NoteBlock.INSTRUMENT).getSerializedName());
	}

	static String aimed(Minecraft mc) {
		if (mc.level == null || mc.hitResult == null) return null;
		//#if MC >= 1.14
		if (mc.hitResult.getType() != net.minecraft.world.phys.HitResult.Type.BLOCK) return null;
		return label(mc.level, ((net.minecraft.world.phys.BlockHitResult) mc.hitResult).getBlockPos());
		//#else
		return "BLOCK".equals(String.valueOf(mc.hitResult.type)) ? label(mc.level, mc.hitResult.getBlockPos()) : null; // i18n-ignore: enum name
		//#endif
	}

	private static List<BlockPos> nearby(Minecraft mc) {
		if (!NoteBlocks.visible() || mc.level == null) return Collections.emptyList();
		Entity eye = mc.getCameraEntity();
		if (eye == null) return Collections.emptyList();
		return NEARBY.get(mc.level, Compat.x(eye), Compat.y(eye), Compat.z(eye));
	}

	//#if MC >= 1.15 && MC < 1.19.4
	/** These versions' debug helper creates and flushes an immediate buffer for each string.
	 * Use the level's matrices and shared buffer, like entity name tags. */
	public static void draw(PoseStack poses, Camera camera, Matrix4f projection) {
		Minecraft mc = Minecraft.getInstance();
		List<BlockPos> blocks = nearby(mc);
		if (blocks.isEmpty()) return;
		Vec3 eye = camera.getPosition();
		Frustum frustum = new Frustum(poses.last().pose(), projection);
		frustum.prepare(eye.x, eye.y, eye.z);
		MultiBufferSource buffers = mc.renderBuffers().bufferSource();
		for (BlockPos pos : blocks) {
			String text = label(mc.level, pos);
			if (text == null) continue;
			// Bound the whole rotated string so labels stay visible at the edges of the screen.
			double x = pos.getX() + 0.5, y = pos.getY() + TEXT_Y, z = pos.getZ() + 0.5;
			float halfWidth = mc.font.width(text) / 2f;
			double radius = (halfWidth + mc.font.lineHeight) * NoteBlocks.LABEL_SCALE;
			if (!frustum.isVisible(new AABB(x - radius, y - radius, z - radius, x + radius, y + radius, z + radius))) continue;
			poses.pushPose();
			try {
				poses.translate(x - eye.x, y - eye.y, z - eye.z);
				poses.mulPose(camera.rotation());
				poses.scale(-NoteBlocks.LABEL_SCALE, -NoteBlocks.LABEL_SCALE, NoteBlocks.LABEL_SCALE);
				mc.font.drawInBatch(text, -halfWidth, 0, -1, false, poses.last().pose(), buffers, false, 0, 0xF000F0);
			} finally {
				poses.popPose();
			}
		}
	}
	//#elif MC < 1.14
	/** The dispatcher already interpolated the active camera entity. Lighting is off and
	 * depth testing and writes are on here, so leave them untouched for destroy progress. */
	public static void draw() {
		Minecraft mc = Minecraft.getInstance();
		EntityRenderDispatcher camera = mc.getEntityRenderDispatcher();
		if (camera.options == null || camera.level != mc.level) return;
		for (BlockPos pos : nearby(mc)) {
			String text = label(mc.level, pos);
			if (text == null) continue;
			GlStateManager.pushMatrix();
			try {
				GlStateManager.translated(pos.getX() + 0.5 - camera.cameraX, pos.getY() + TEXT_Y - camera.cameraY,
						pos.getZ() + 0.5 - camera.cameraZ);
				GlStateManager.rotatef(-camera.playerRotY, 0, 1, 0);
				GlStateManager.rotatef(mc.options.thirdPersonView == 2 ? -camera.playerRotX : camera.playerRotX, 1, 0, 0);
				GlStateManager.scalef(-NoteBlocks.LABEL_SCALE, -NoteBlocks.LABEL_SCALE, NoteBlocks.LABEL_SCALE);
				mc.font.draw(text, -mc.font.width(text) / 2f, 0, -1);
			} finally {
				GlStateManager.color4f(1f, 1f, 1f, 1f);
				GlStateManager.popMatrix();
			}
		}
	}
	//#else
	public interface Billboard {
		void draw(String text, double x, double y, double z);
	}

	public static void draw(Billboard billboard) {
		Minecraft mc = Minecraft.getInstance();
		for (BlockPos pos : nearby(mc)) {
			String text = label(mc.level, pos);
			if (text != null) billboard.draw(text, pos.getX() + 0.5, pos.getY() + LABEL_Y, pos.getZ() + 0.5);
		}
	}
	//#endif
}
