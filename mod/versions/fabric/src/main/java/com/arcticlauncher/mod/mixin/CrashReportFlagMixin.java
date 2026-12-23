package com.arcticlauncher.mod.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Every Minecraft crash (the "Unreported exception thrown!" path included) builds a CrashReport,
 * which gathers slow system info on the render thread. A thread dump from the watchdogs during that
 * crashed the JVM natively (crash #1085), so they stop dumping once a report exists.
 */
@Mixin(targets = "net.minecraft.CrashReport")
abstract class CrashReportFlagMixin {
	@Inject(method = "<init>", at = @At("HEAD"), require = 0)
	private static void arctic$crashing(CallbackInfo ci) {
		try {
			com.arcticlauncher.client.CrashDiagnostics.crashing();
		} catch (Throwable ignored) {
			// A diagnostic must never change how the game crashes.
		}
	}
}
