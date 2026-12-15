package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.CrashDiagnostics;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(MinecraftServer.class)
abstract class ServerTickDiagnosticsMixin {
    // The mapped setupWorld method contains the server loop on 1.8.9–1.12.2.
    @WrapOperation(method = "setupWorld()V", require = 0, expect = 0,
        at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;tick()V"))
    private void arctic$watchServerTick(MinecraftServer server, Operation<Void> original) {
        CrashDiagnostics.serverTickStart();
        try {
            original.call(server);
        } finally {
            CrashDiagnostics.serverTickEnd();
        }
    }
}
