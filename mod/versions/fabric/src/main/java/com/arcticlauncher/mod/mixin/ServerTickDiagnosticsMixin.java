package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.CrashDiagnostics;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import java.util.function.BooleanSupplier;
import net.minecraft.client.server.IntegratedServer;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(IntegratedServer.class)
abstract class ServerTickDiagnosticsMixin {
    @WrapMethod(method = "tickServer(Ljava/util/function/BooleanSupplier;)V", require = 0, expect = 0)
    private void arctic$watchServerTick(BooleanSupplier haveTime, Operation<Void> original) {
        CrashDiagnostics.serverTickStart();
        try {
            original.call(haveTime);
        } finally {
            CrashDiagnostics.serverTickEnd();
        }
    }
}
