package com.arcticlauncher.legacy;

import com.arcticlauncher.client.feature.NoteBlocks;
import com.arcticlauncher.client.feature.NoteBlocks.Support;
import com.mojang.blaze3d.platform.GlStateManager;
import java.util.List;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.material.Material;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.entity.EntityRenderDispatcher;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

public final class LegacyNoteBlocks {
	/** Implemented by the block entity so breaking the block or discarding the world also discards its pitch. */
	public interface Pitch {
		int arctic$pitch();
		void arctic$played(int pitch);
	}

	private static final NoteBlocks.Nearby<World, BlockPos> NEARBY = new NoteBlocks.Nearby<World, BlockPos>() {
		private final BlockPos.Mutable cursor = new BlockPos.Mutable();

		@Override
		protected BlockPos find(World world, int x, int y, int z) {
			cursor.setPosition(x, y, z);
			return world.getBlockState(cursor).getBlock() == Blocks.NOTEBLOCK ? new BlockPos(x, y, z) : null;
		}
	};

	private LegacyNoteBlocks() {}

	private static Support support(BlockState state) {
		//#if MC >= 1.12
		Block block = state.getBlock();
		if (block == Blocks.CLAY) return Support.CLAY;
		if (block == Blocks.GOLD_BLOCK) return Support.GOLD;
		if (block == Blocks.WOOL) return Support.WOOL;
		if (block == Blocks.PACKED_ICE) return Support.PACKED_ICE;
		if (block == Blocks.BONE_BLOCK) return Support.BONE;
		//#endif
		//#if MC >= 1.9
		Material material = state.getMaterial();
		//#else
		Material material = state.getBlock().getMaterial();
		//#endif
		if (material == Material.WOOD) return Support.WOOD;
		if (material == Material.STONE) return Support.STONE;
		if (material == Material.SAND) return Support.SAND;
		if (material == Material.GLASS) return Support.GLASS;
		return Support.OTHER;
	}

	private static String label(World world, BlockPos pos) {
		if (world.getBlockState(pos).getBlock() != Blocks.NOTEBLOCK) return null;
		BlockEntity entity = world.getBlockEntity(pos);
		int pitch = entity instanceof Pitch ? ((Pitch) entity).arctic$pitch() : -1;
		Support below = support(world.getBlockState(pos.down()));
		//#if MC >= 1.12
		return NoteBlocks.label(pitch, NoteBlocks.legacyInstrument(below, true));
		//#else
		return NoteBlocks.label(pitch, NoteBlocks.legacyInstrument(below, false));
		//#endif
	}

	static String aimed(MinecraftClient mc) {
		BlockHitResult hit = mc.result;
		return mc.world != null && hit != null && hit.type == BlockHitResult.Type.BLOCK ? label(mc.world, hit.getBlockPos()) : null;
	}

	/** Before weather, the view rotation and terrain depth are still in place. Use the
	 * same interpolated camera and angles as entity name tags, including front view. */
	public static void draw() {
		if (!NoteBlocks.visible()) return;
		MinecraftClient mc = MinecraftClient.getInstance();
		if (mc.world == null || mc.player == null) return;
		EntityRenderDispatcher camera = mc.getEntityRenderManager();
		List<BlockPos> blocks = NEARBY.get(mc.world, camera.cameraX, camera.cameraY, camera.cameraZ);
		if (blocks.isEmpty()) return;
		// Vanilla keeps the depth test on but turns off writes just before renderWeather.
		GlStateManager.depthMask(true);
		try {
			for (BlockPos pos : blocks) {
				String text = label(mc.world, pos);
				if (text == null) continue;
				GlStateManager.pushMatrix();
				try {
					GlStateManager.translate(pos.getX() + 0.5 - camera.cameraX, pos.getY() + 1.22 - camera.cameraY,
							pos.getZ() + 0.5 - camera.cameraZ);
					GlStateManager.rotate(-camera.yaw, 0, 1, 0);
					GlStateManager.rotate(mc.options.perspective == 2 ? -camera.pitch : camera.pitch, 1, 0, 0);
					GlStateManager.scale(-NoteBlocks.LABEL_SCALE, -NoteBlocks.LABEL_SCALE, NoteBlocks.LABEL_SCALE);
					mc.textRenderer.draw(text, -mc.textRenderer.getStringWidth(text) / 2, 0, -1);
				} finally {
					GlStateManager.popMatrix();
				}
			}
		} finally {
			GlStateManager.color(1f, 1f, 1f, 1f);
			GlStateManager.depthMask(false);
		}
	}
}
