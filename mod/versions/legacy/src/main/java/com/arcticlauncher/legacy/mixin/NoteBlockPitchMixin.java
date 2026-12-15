package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.legacy.LegacyNoteBlocks;
import net.minecraft.block.entity.NoteBlockBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Separate from vanilla's unsynced note field. Zero is a playable pitch. */
@Mixin(NoteBlockBlockEntity.class)
abstract class NoteBlockPitchMixin implements LegacyNoteBlocks.Pitch {
	@Unique private int arctic$lastPitch = -1;

	@Override
	public int arctic$pitch() {
		return arctic$lastPitch;
	}

	@Override
	public void arctic$played(int pitch) {
		arctic$lastPitch = pitch;
	}
}
