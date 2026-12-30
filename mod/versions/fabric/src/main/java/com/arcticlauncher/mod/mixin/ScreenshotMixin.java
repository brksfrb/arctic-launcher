package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.feature.ScreenshotFiles;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.platform.NativeImage;
import java.io.File;
import java.io.IOException;
import net.minecraft.client.Screenshot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Vanilla already hands the captured NativeImage to an I/O worker; publish its PNG atomically there. */
@Mixin(Screenshot.class)
abstract class ScreenshotMixin {
	//#if MC >= 26.2
	@WrapOperation(method = "lambda$grab$3", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/NativeImage;writeToFile(Ljava/io/File;)V"))
	//#elif MC >= 26.1
	@WrapOperation(method = "lambda$grab$1", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/NativeImage;writeToFile(Ljava/io/File;)V"))
	//#elif MC >= 1.21.5
	@WrapOperation(method = "method_22691", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/NativeImage;writeToFile(Ljava/io/File;)V"))
	//#elif MC >= 1.14
	// Named/intermediary keep method_1661. Forge 1.16.5 recompiles ScreenShotHelper, so
	// the I/O worker lambda is lambda$_grab$N with extra Forge event arguments.
	@WrapOperation(method = "/method_1661|lambda\\$_grab\\$\\d+/", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/NativeImage;writeToFile(Ljava/io/File;)V"))
	//#else
	@WrapOperation(method = "lambda$grab$1", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/NativeImage;writeToFile(Ljava/io/File;)V"))
	//#endif
	private static void arctic$write(NativeImage image, File file, Operation<Void> original) throws IOException {
		ScreenshotFiles.write(file, temporary -> original.call(image, temporary));
	}

	@Inject(method = "getFile", at = @At("RETURN"), cancellable = true)
	private static void arctic$reserve(File directory, CallbackInfoReturnable<File> cir) {
		cir.setReturnValue(ScreenshotFiles.reserve(cir.getReturnValue()));
	}
}
