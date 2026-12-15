//#if MC >= 1.14
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.mod.InventorySlots;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.InventorySearch;
import com.arcticlauncher.client.feature.SlotLocks;
import com.arcticlauncher.mod.GfxImpl;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
//#if MC >= 1.20
import net.minecraft.client.gui.GuiGraphicsExtractor;
//#endif
import net.minecraft.world.inventory.Slot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Lock Slots: a padlock on every locked slot, drawn with the slot's own item (so under tooltips). */
//#if MC >= 26.4
@Mixin(net.minecraft.client.gui.components.inventory.SlotWidget.class)
//#else
@Mixin(AbstractContainerScreen.class)
//#endif
abstract class SlotLockDrawMixin {
	//#if MC >= 26.4
	@Inject(method = "extractWidgetRenderState", at = @At("RETURN"))
	private void arctic$padlock(GuiGraphicsExtractor g, CallbackInfo ci) {
		var widget = (net.minecraft.client.gui.components.inventory.SlotWidget) (Object) this;
		if (widget.slot().isActive()) arctic$draw(new GfxImpl(g), widget.slot(), widget.getX() + 1, widget.getY() + 1);
	}
	//#elif MC >= 1.21.11
	@Inject(method = "extractSlot", at = @At("TAIL"), require = 0)
	private void arctic$padlock(GuiGraphicsExtractor g, Slot slot, int mouseX, int mouseY, CallbackInfo ci) {
		arctic$draw(new GfxImpl(g), slot);
	}
	//#elif MC >= 1.20
	@Inject(method = "extractSlot", at = @At("TAIL"), require = 0)
	private void arctic$padlock(GuiGraphicsExtractor g, Slot slot, CallbackInfo ci) {
		arctic$draw(new GfxImpl(g), slot);
	}
	//#elif MC >= 1.16
	@Inject(method = "renderSlot", at = @At("TAIL"), require = 0)
	private void arctic$padlock(com.mojang.blaze3d.vertex.PoseStack pose, Slot slot, CallbackInfo ci) {
		arctic$draw(GfxImpl.of(pose), slot);
	}
	//#else
	@Inject(method = "renderSlot", at = @At("TAIL"), require = 0)
	private void arctic$padlock(Slot slot, CallbackInfo ci) {
		arctic$draw(GfxImpl.of(new com.mojang.blaze3d.vertex.PoseStack()), slot);
	}
	//#endif

	private static void arctic$draw(GfxImpl g, Slot slot) {
		arctic$draw(g, slot, slot.x, slot.y);
	}

	private static void arctic$draw(GfxImpl g, Slot slot, int x, int y) {
		ClientConfig c = ArcticClient.config();
		if (c == null) {
			return;
		}
		int index = InventorySlots.index(slot);
		if (c.slotLocks && index >= 0 && SlotLocks.locked(c, index)) {
			SlotLocks.draw(g, x, y);
		}
		if (c.containerSearch && InventorySearch.filtering()) {
			InventorySearch.slot(g, x, y, slot.hasItem() ? slot.getItem().getHoverName().getString() : null);
		}
	}
}
//#endif
