package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.feature.EmojiPicker;
import com.arcticlauncher.mod.compat.KeyCodes;
import com.arcticlauncher.mod.CapsLockInput;
import com.arcticlauncher.mod.Compat;
import com.arcticlauncher.mod.Input;
//#if MC >= 1.21.2
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
//#endif
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.MouseHandler;
//#if MC >= 1.21.9
import net.minecraft.client.input.MouseButtonInfo;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Counts clicks for the CPS widgets and keeps held buttons; the wheel zooms while zooming. */
@Mixin(MouseHandler.class)
abstract class MouseHandlerMixin {
	//#if MC >= 1.21.9
	@Inject(method = "onButton", at = @At("HEAD"), cancellable = true)
	private void arctic$click(long window, MouseButtonInfo info, int action, CallbackInfo ci) {
		if (pickerClicked(info.button(), action)) return;
		if (translateClicked(info.button(), action) || copyClicked(info.button(), action) || nowPlayingClicked(info.button(), action) || containerActionClicked(info.button(), action) || noticeClicked(action)) {
			ci.cancel();
			return;
		}
		pressed(info.button(), action);
	}
	//#else
	@Inject(method = "onPress", at = @At("HEAD"), cancellable = true)
	private void arctic$click(long window, int button, int action, int modifiers, CallbackInfo ci) {
		if (pickerClicked(button, action)) return;
		if (translateClicked(button, action) || copyClicked(button, action) || nowPlayingClicked(button, action) || containerActionClicked(button, action) || noticeClicked(action)) {
			ci.cancel();
			return;
		}
		pressed(button, action);
	}
	//#endif
	//#if MC >= 1.21.9
	@Inject(method = "onButton", at = @At("RETURN"))
	//#else
	@Inject(method = "onPress", at = @At("RETURN"))
	//#endif
	private void arctic$inputContext(CallbackInfo ci) {
		CapsLockInput.refresh();
	}

	/** Scrolling while zoomed zooms (instead of changing the hotbar slot). */
	@Inject(method = "onScroll", at = @At("HEAD"), cancellable = true)
	private void arctic$scroll(long window, double dx, double dy, CallbackInfo ci) {
		if (Compat.screen() == null && com.arcticlauncher.client.replay.Replays.scroll(dy)) {
			ci.cancel();
			return;
		}
		if (Compat.screen() == null && ArcticClient.features() != null && ArcticClient.features().scroll(dy)) {
			ci.cancel();
		}
	}

	/**
	 * Hotbar slot only (1.21.2+ picks the next slot here, after the spectator and screen branches).
	 * Bundle scrolling and every open screen call {@code getNextScrollWheelSelection} on their own.
	 */
	//#if MC >= 1.21.2
	@WrapOperation(method = "onScroll", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/ScrollWheelHandler;getNextScrollWheelSelection(DII)I"))
	private int arctic$hotbarWrap(double wheel, int current, int limit, Operation<Integer> original) {
		com.arcticlauncher.client.config.ClientConfig config = ArcticClient.config();
		if (config == null || !config.hotbarScrollStop || limit != com.arcticlauncher.client.feature.HotbarScroll.SLOTS) {
			return original.call(wheel, current, limit);
		}
		return com.arcticlauncher.client.feature.HotbarScroll.wheel(current, wheel, false);
	}
	//#endif

	/** Let ChatEmojiMixin handle the press before any underlying chat action. */
	private static boolean pickerClicked(int button, int action) {
		if (button != KeyCodes.MOUSE_LEFT || action != KeyCodes.PRESS
				|| !(Compat.screen() instanceof net.minecraft.client.gui.screens.ChatScreen)) return false;
		double[] at = Compat.guiMouse();
		return EmojiPicker.captures(ArcticClient.config(), (int) at[0], (int) at[1], Compat.screen().width, Compat.screen().height);
	}

	/** The translate button on a chat message. */
	private static boolean translateClicked(int button, int action) {
		if (action != com.arcticlauncher.mod.compat.KeyCodes.PRESS) {
			return false;
		}
		double[] at = Compat.guiMouse();
		return com.arcticlauncher.mod.ChatTranslateInput.click(button, at[0], at[1]);
	}

	/** Dedicated chat target, or Shift + right-click on a message. */
	private static boolean copyClicked(int button, int action) {
		if (action != com.arcticlauncher.mod.compat.KeyCodes.PRESS) {
			return false;
		}
		double[] at = Compat.guiMouse();
		return com.arcticlauncher.mod.ChatCopyInput.click(button, at[0], at[1],
				Compat.keyDown("key.keyboard.left.shift") || Compat.keyDown("key.keyboard.right.shift"));
	}

	private static boolean nowPlayingClicked(int button, int action) {
		if (button != KeyCodes.MOUSE_LEFT || action != KeyCodes.PRESS
				|| !(Compat.screen() instanceof net.minecraft.client.gui.screens.ChatScreen)) {
			return false;
		}
		double[] at = Compat.guiMouse();
		return com.arcticlauncher.client.hud.NowPlayingWidget.click(at[0], at[1]);
	}

	private static boolean containerActionClicked(int button, int action) {
		//#if MC >= 1.14
		if (button != KeyCodes.MOUSE_LEFT || action != KeyCodes.PRESS
				|| !(Compat.screen() instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen)) {
			return false;
		}
		double[] at = Compat.guiMouse();
		return com.arcticlauncher.mod.ContainerActionsOverlay.click(at[0], at[1]);
		//#else
		return false;
		//#endif
	}

	private static boolean noticeClicked(int action) {
		if (action != com.arcticlauncher.mod.compat.KeyCodes.PRESS || Compat.screen() == null) {
			return false;
		}
		double[] at = Compat.guiMouse();
		return com.arcticlauncher.client.notice.Notices.click(at[0], at[1]);
	}

	private static void pressed(int button, int action) {
		Compat.mouseButton(button, action != com.arcticlauncher.mod.compat.KeyCodes.RELEASE);
		if (action == com.arcticlauncher.mod.compat.KeyCodes.PRESS && Compat.screen() == null) {
			ArcticClient.mousePressed(Input.mouse(button));
		}
	}
}
