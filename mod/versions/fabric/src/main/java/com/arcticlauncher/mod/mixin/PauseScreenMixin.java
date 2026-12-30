package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.mod.ArcticButton;
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.style.Style;
//#if MC >= 26.1
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.StringWidget;
//#endif
//#if MC >= 26.2
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
//#endif
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
//#if MC < 1.20.2
import org.spongepowered.asm.mixin.Shadow;
//#endif

/** Adds the Arctic button to the pause menu. */
@Mixin(PauseScreen.class)
abstract class PauseScreenMixin extends Screen {
	//#if MC >= 1.14 && MC < 1.20.2
	// Before 1.20.2 there's no public showsPauseMenu(): shadow the private field instead.
	@Shadow
	private boolean showPauseMenu;
	//#endif

	//#if MC >= 1.14
	private PauseScreenMixin(Component title) {
		super(title);
	}
	//#else
	private PauseScreenMixin() {
		super();
	}
	//#endif

	//#if MC >= 1.14
	@Inject(method = "init", at = @At("TAIL"))
	//#else
	@Inject(method = "method_1044", at = @At("TAIL"))
	//#endif
	private void arctic$button(CallbackInfo ci) {
		//#if MC >= 1.20.2
		if (((PauseScreen) (Object) this).showsPauseMenu()) {
		//#elif MC < 1.14
		// 1.13: always the full menu.
		if (true) {
		//#else
		if (showPauseMenu) {
		//#endif
			Button button = ArcticButton.create();
			com.arcticlauncher.mod.Compat.visible(button, false);
			addRenderableWidget(button);
			//#if MC >= 1.14
			if (com.arcticlauncher.mod.svc.SchemUploader.available()) {
				int sw = 108;
				int sx = Math.max(4, this.width - sw - 8);
				String label = com.arcticlauncher.client.Lang.t("platform.load_schematic");
				Runnable run = () -> com.arcticlauncher.mod.svc.SchemUploader.pickAndUpload(
						() -> com.arcticlauncher.mod.Compat.setScreen(null));
				Button schemBtn;
				//#if MC >= 1.19.3
				schemBtn = Button.builder(com.arcticlauncher.mod.Compat.literal(label), b -> run.run()).bounds(sx, 8, sw, 20).build();
				//#elif MC >= 1.16
				schemBtn = new Button(sx, 8, sw, 20, com.arcticlauncher.mod.Compat.literal(label), b -> run.run());
				//#else
				schemBtn = new Button(sx, 8, sw, 20, label, b -> run.run());
				//#endif
				//#if MC >= 1.17
				addRenderableWidget(schemBtn);
				//#else
				addButton(schemBtn);
				//#endif
			}
			//#endif
			if (com.arcticlauncher.client.menu.MenuCustomizer.showPencil()) addRenderableWidget(ArcticButton.createEdit(this));
		}
	}

	//#if MC >= 1.16
	@Override
	public void onFilesDrop(java.util.List<java.nio.file.Path> paths) {
		if (com.arcticlauncher.mod.svc.SchemUploader.available() && paths != null) {
			for (java.nio.file.Path path : paths) {
				if (path != null && java.nio.file.Files.isRegularFile(path)
						&& path.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".schem")) {
					com.arcticlauncher.mod.svc.SchemUploader.uploadFile(
							path.toFile(), () -> com.arcticlauncher.mod.Compat.setScreen(null));
					return;
				}
			}
		}
		super.onFilesDrop(paths);
	}
	//#endif
	//#if MC >= 26.1
	@WrapOperation(method = "init", at = @At(value = "NEW", target = "(IIIILnet/minecraft/network/chat/Component;Lnet/minecraft/client/gui/Font;)Lnet/minecraft/client/gui/components/StringWidget;"))
	private StringWidget arctic$heading(int x, int y, int w, int h, Component title, Font font, Operation<StringWidget> original) {
		if (!ArcticClient.style().isArctic() || y != 40 || ((Object) this).getClass() != PauseScreen.class) {
			return original.call(x, y, w, h, title, font);
		}
		return com.arcticlauncher.mod.ArcticPauseHeading.create(x, Math.max(40, height / 4 - 18), w, h, title, font);
	}
	//#endif

	//#if MC >= 26.2
	@WrapWithCondition(method = "extractBackground", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/gui/screens/PauseScreen;extractBlurredBackground(Lnet/minecraft/client/gui/GuiGraphicsExtractor;)V"))
	private boolean arctic$blur(PauseScreen screen, GuiGraphicsExtractor graphics) {
		if (!ArcticClient.style().isArctic() || screen.getClass() != PauseScreen.class) {
			return true;
		}
		return !com.arcticlauncher.mod.VulkanCompat.ACTIVE;
	}

	@WrapWithCondition(method = "extractBackground", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/gui/screens/PauseScreen;extractMenuBackground(Lnet/minecraft/client/gui/GuiGraphicsExtractor;)V"))
	private boolean arctic$dim(PauseScreen screen, GuiGraphicsExtractor graphics) {
		if (!ArcticClient.style().isArctic() || screen.getClass() != PauseScreen.class) return true;
		graphics.fill(0, 0, width, height, 0x5E070E1B);
		return false;
	}
	//#endif

}
