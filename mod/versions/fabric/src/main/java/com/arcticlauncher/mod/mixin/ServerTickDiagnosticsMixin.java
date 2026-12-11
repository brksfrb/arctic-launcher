package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.CrashDiagnostics;
import net.minecraft.client.server.IntegratedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(IntegratedServer.class)
abstract class ServerTickDiagnosticsMixin {
    @Inject(method = "tickServer", at = @At("HEAD"))
    private void arctic$serverTickStart(CallbackInfo ci) {
        CrashDiagnostics.serverTickStart();
    }

    @Inject(method = "tickServer", at = @At("RETURN"))
    private void arctic$serverTickEnd(CallbackInfo ci) {
        CrashDiagnostics.serverTickEnd();
    }
}
