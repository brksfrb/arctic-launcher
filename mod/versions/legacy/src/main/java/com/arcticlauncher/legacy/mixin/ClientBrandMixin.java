package com.arcticlauncher.legacy.mixin;

import net.minecraft.client.ClientBrandRetriever;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * The brand the game tells servers it is. Only a truly mod-free Vanilla instance (which still
 * runs on Fabric underneath) gets "vanilla" from the launcher. Anything with the Arctic Client,
 * performance mods, shaders, extras or a loader sets no override and sends its real loader brand.
 */
@Mixin(ClientBrandRetriever.class)
abstract class ClientBrandMixin {
	@Inject(method = "getClientModName", at = @At("HEAD"), cancellable = true, remap = false)
	private static void arctic$brand(CallbackInfoReturnable<String> cir) {
		String brand = System.getProperty("arctic.brand");
		if (brand != null && !brand.isEmpty()) {
			cir.setReturnValue(brand);
		}
	}
}
