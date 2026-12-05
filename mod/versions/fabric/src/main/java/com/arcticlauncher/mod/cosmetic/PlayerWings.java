package com.arcticlauncher.mod.cosmetic;

import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
//#if MC >= 1.14
import net.minecraft.world.item.Items;
//#else
import net.minecraft.item.Items;
//#endif

public final class PlayerWings {
	private PlayerWings() {}

	public static boolean hasElytra(LivingEntity player) {
		return player.getItemBySlot(EquipmentSlot.CHEST).getItem() == Items.ELYTRA;
	}
}
