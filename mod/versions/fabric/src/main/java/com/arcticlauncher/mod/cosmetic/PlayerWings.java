package com.arcticlauncher.mod.cosmetic;

import com.arcticlauncher.mod.Compat;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
//#if MC >= 1.14
import net.minecraft.world.item.Items;
//#else
import net.minecraft.item.Items;
//#endif

public final class PlayerWings {
	private PlayerWings() {}

	/** Whether the worn elytra shimmers (is enchanted). */
	public static boolean hasGlint(LivingEntity player) {
		return player.getItemBySlot(EquipmentSlot.CHEST).hasFoil();
	}

	public static boolean crouching(net.minecraft.world.entity.player.Player player) {
		//#if MC >= 1.15
		return player.isCrouching();
		//#else
		return player.isShiftKeyDown();
		//#endif
	}

	/** How far the player moved over the last tick, which is what vanilla's glide pose reads as velocity. */
	public static double[] motion(net.minecraft.world.entity.Entity player) {
		return new double[] {Compat.x(player) - player.xo, Compat.y(player) - player.yo, Compat.z(player) - player.zo};
	}

	public static boolean hasElytra(LivingEntity player) {
		return player.getItemBySlot(EquipmentSlot.CHEST).getItem() == Items.ELYTRA;
	}
}
