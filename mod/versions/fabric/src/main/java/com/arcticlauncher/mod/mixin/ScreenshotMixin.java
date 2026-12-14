package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.feature.ScreenshotFiles;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.platform.NativeImage;
import java.io.File;
import java.io.IOException;
import java.util.function.Consumer;
import net.minecraft.client.Screenshot;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Vanilla already hands the captured NativeImage to an I/O worker; publish its PNG atomically there. */
@Mixin(Screenshot.class)
abstract class ScreenshotMixin {
	//#if MC >= 1.21.6
	@ModifyVariable(method = "grab(Ljava/io/File;Ljava/lang/String;Lcom/mojang/blaze3d/pipeline/RenderTarget;ILjava/util/function/Consumer;)V", at = @At("HEAD"), argsOnly = true)
	//#elif MC >= 1.17
	@ModifyVariable(method = "grab(Ljava/io/File;Ljava/lang/String;Lcom/mojang/blaze3d/pipeline/RenderTarget;Ljava/util/function/Consumer;)V", at = @At("HEAD"), argsOnly = true)
	//#else
	@ModifyVariable(method = "grab(Ljava/io/File;Ljava/lang/String;IILcom/mojang/blaze3d/pipeline/RenderTarget;Ljava/util/function/Consumer;)V", at = @At("HEAD"), argsOnly = true)
	//#endif
	private static Consumer<Component> arctic$captureOrigin(Consumer<Component> callback, File gameDir) {
		return ScreenshotFiles.captureCallback(callback, gameDir);
	}

	//#if MC >= 26.2
	@WrapOperation(method = "lambda$grab$3", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/NativeImage;writeToFile(Ljava/io/File;)V"))
	//#elif MC >= 26.1
	@WrapOperation(method = "lambda$grab$1", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/NativeImage;writeToFile(Ljava/io/File;)V"))
	//#elif MC >= 1.21.5
	@WrapOperation(method = "method_22691", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/NativeImage;writeToFile(Ljava/io/File;)V"))
	//#elif MC >= 1.14
	@WrapOperation(method = "method_1661", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/NativeImage;writeToFile(Ljava/io/File;)V"))
	//#else
	@WrapOperation(method = "lambda$grab$1", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/NativeImage;writeToFile(Ljava/io/File;)V"))
	//#endif
	private static void arctic$write(NativeImage image, File file, Operation<Void> original,
			@Local(argsOnly = true) Consumer<Component> callback) throws IOException {
		ScreenshotFiles.write(file, temporary -> original.call(image, temporary), ScreenshotFiles.fromGame(callback));
	}

	@Inject(method = "getFile", at = @At("RETURN"), cancellable = true)
	private static void arctic$reserve(File directory, CallbackInfoReturnable<File> cir) {
		cir.setReturnValue(ScreenshotFiles.reserve(cir.getReturnValue()));
	}
}
