//#if MC >= 1.14
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import net.minecraft.client.gui.components.toasts.AdvancementToast;
import net.minecraft.client.gui.components.toasts.RecipeToast;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.components.toasts.Toast;
//#if MC >= 1.21.3
import net.minecraft.client.gui.components.toasts.ToastManager;
//#else
import net.minecraft.client.gui.components.toasts.ToastComponent;
//#endif
import net.minecraft.client.gui.components.toasts.TutorialToast;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Suppresses selected Mojang / vanilla toast pop-ups (unverified chat warning, tutorials, recipes, etc.). */
//#if MC >= 1.21.3
@Mixin(ToastManager.class)
//#else
@Mixin(ToastComponent.class)
//#endif
abstract class ToastFilterMixin {
	@Inject(method = "addToast", at = @At("HEAD"), cancellable = true, require = 0)
	private void arctic$filterToast(Toast toast, CallbackInfo ci) {
		ClientConfig c = ArcticClient.config();
		if (c == null || !c.hideToasts || toast == null) {
			return;
		}
		if (toast instanceof TutorialToast) {
			if (c.hideTutorialToasts) {
				ci.cancel();
			}
			return;
		}
		if (toast instanceof RecipeToast) {
			if (c.hideRecipeToasts) {
				ci.cancel();
			}
			return;
		}
		if (toast instanceof AdvancementToast) {
			if (c.hideAdvancementToasts) {
				ci.cancel();
			}
			return;
		}
		if (toast instanceof SystemToast) {
			Object token = toast.getToken();
			//#if MC >= 1.20.4
			if (token == SystemToast.SystemToastId.UNSECURE_SERVER_WARNING) {
				if (c.hideUnverifiedChatToast) {
					ci.cancel();
				}
				return;
			}
			if (token == SystemToast.SystemToastId.NARRATOR_TOGGLE) {
				if (c.hideNarratorToast) {
					ci.cancel();
				}
				return;
			}
			//#elif MC >= 1.19.2
			if (token == SystemToast.SystemToastIds.UNSECURE_SERVER_WARNING) {
				if (c.hideUnverifiedChatToast) {
					ci.cancel();
				}
				return;
			}
			if (token == SystemToast.SystemToastIds.NARRATOR_TOGGLE) {
				if (c.hideNarratorToast) {
					ci.cancel();
				}
				return;
			}
			//#else
			if (token == SystemToast.SystemToastIds.NARRATOR_TOGGLE) {
				if (c.hideNarratorToast) {
					ci.cancel();
				}
				return;
			}
			//#endif
			if (c.hideSystemToasts) {
				ci.cancel();
			}
		}
	}
}
//#endif
