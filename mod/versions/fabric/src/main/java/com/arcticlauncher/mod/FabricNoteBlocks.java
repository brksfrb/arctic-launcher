package com.arcticlauncher.mod;

import com.arcticlauncher.client.feature.NoteBlocks;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.state.BlockState;

/** From 1.13 on both properties are available even on a silent note block. */
public final class FabricNoteBlocks {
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

	public interface Billboard {
		void draw(String text, double x, double y, double z);
	}

	public static void draw(Billboard billboard) {
		if (!NoteBlocks.visible()) return;
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null || mc.player == null) return;
		for (BlockPos pos : NEARBY.get(mc.level, Compat.x(mc.player), Compat.y(mc.player), Compat.z(mc.player))) {
			String text = label(mc.level, pos);
			if (text != null) billboard.draw(text, pos.getX() + 0.5, pos.getY() + 1.22, pos.getZ() + 0.5);
		}
	}
}
