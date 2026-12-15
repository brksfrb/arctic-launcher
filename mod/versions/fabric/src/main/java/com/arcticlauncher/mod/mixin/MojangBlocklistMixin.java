package com.arcticlauncher.mod.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import org.spongepowered.asm.mixin.Mixin;

/** Server address check. */
@Mixin(targets = "com.mojang.patchy.BlockedServers", remap = false)
abstract class MojangBlocklistMixin {
	//#if MC == 1.17.1
	@WrapMethod(method = "apply(Ljava/lang/String;)Z")
	//#else
	@WrapMethod(method = "test(Ljava/lang/String;)Z")
	//#endif
	private boolean arctic$checkMojangBlocklist(String address, Operation<Boolean> original) {
		return false;
	}
}
