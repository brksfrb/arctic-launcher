package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.CrashDiagnostics;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MinecraftServer.class)
abstract class ServerTickDiagnosticsMixin {
    @Inject(method = "tick", at = @At("HEAD"))
    private void arctic$serverTickStart(CallbackInfo ci) {
        CrashDiagnostics.serverTickStart();
    }

    @Inject(method = "tick", at = @At("RETURN"))
    private void arctic$serverTickEnd(CallbackInfo ci) {
        CrashDiagnostics.serverTickEnd();
    }
}
