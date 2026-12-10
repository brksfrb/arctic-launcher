package com.arcticlauncher.legacy.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.netty.bootstrap.Bootstrap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Server address check. */
@Mixin(value = Bootstrap.class, remap = false)
abstract class LegacyMojangBlocklistMixin {
	@WrapOperation(method = "checkAddress", at = @At(value = "INVOKE",
			target = "Lcom/mojang/patchy/BlockedServers;isBlockedServer(Ljava/lang/String;)Z"))
	private boolean arctic$checkMojangBlocklist(String address, Operation<Boolean> original) {
		return false;
	}
}
