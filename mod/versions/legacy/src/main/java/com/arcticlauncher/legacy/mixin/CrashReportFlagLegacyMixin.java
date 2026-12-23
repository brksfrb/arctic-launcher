package com.arcticlauncher.legacy.mixin;

import net.minecraft.util.crash.CrashReport;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Every Minecraft crash builds a CrashReport, which gathers slow system info on the render thread.
 * A thread dump from the watchdogs during that crashed the JVM natively (crash #1085), so they
 * stop dumping once a report exists.
 */
@Mixin(CrashReport.class)
abstract class CrashReportFlagLegacyMixin {
	//#if FABRIC || MC >= 1.8
	//#else
	@org.spongepowered.asm.mixin.Shadow
	@org.spongepowered.asm.mixin.Final
	private String message;

	//#endif
	//#if FABRIC || MC >= 1.8
	@Inject(method = "<init>", at = @At("HEAD"), require = 0)
	private static void arctic$crashing(CallbackInfo ci) {
	//#else
	// Forge 1.7.10 packs bring other Mixin builds, which don't take a hook at a constructor's start: the constructor
	// gathers the system info in this method.
	@Inject(method = "fillSystemDetails", at = @At("HEAD"))
	private void arctic$crashing(CallbackInfo ci) {
		// Forge builds two at every start: one to print the system info, one to have the classes loaded.
		if ("Loading screen debug info".equals(message) || "ThisIsFake".equals(message)) { // i18n-ignore: Forge's titles
			return;
		}
	//#endif
		try {
			com.arcticlauncher.client.CrashDiagnostics.crashing();
		} catch (Throwable ignored) {
			// A diagnostic must never change how the game crashes.
		}
	}
}
