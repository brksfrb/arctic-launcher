package com.arcticlauncher.legacy.mixin;

import net.minecraft.client.gui.widget.ListWidget;
import org.lwjgl.input.Mouse;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.Slice;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** GuiSlot in MCP names. Only the 1.8 menu lists opt into this mixin. */
@Mixin(ListWidget.class)
abstract class GuiSlotSmoothScrollMixin {
	@Shadow protected float scrollAmount;
	@Shadow protected int yDrag;
	@Shadow public abstract int getMaxScroll();
	@Unique private float arctic$target;
	@Unique private float arctic$rendered;
	@Unique private long arctic$lastFrame;

	@Unique
	private float arctic$clamp(float value) {
		return Math.max(0, Math.min(getMaxScroll(), value));
	}

	@Unique
	private void arctic$sync() {
		// Selection/keyboard scrolling, subclasses writing the field, and dragging
		// remain immediate and cancel any outstanding wheel glide.
		if (scrollAmount != arctic$rendered || (yDrag >= 0 && Mouse.isButtonDown(0))) {
			scrollAmount = arctic$clamp(scrollAmount);
			arctic$target = scrollAmount;
			arctic$rendered = scrollAmount;
			arctic$lastFrame = 0;
		}
	}

	@Inject(method = "handleMouse", at = @At(value = "INVOKE", target = "Lorg/lwjgl/input/Mouse;getEventDWheel()I"))
	private void arctic$afterDrag(CallbackInfo ci) {
		arctic$sync();
	}

	// Keep vanilla's hit testing and event consumption; redirect only the wheel
	// assignment, after the separate drag assignment in handleMouse.
	@Redirect(method = "handleMouse", slice = @Slice(from = @At(value = "INVOKE", target = "Lorg/lwjgl/input/Mouse;getEventDWheel()I")),
			at = @At(value = "FIELD", target = "Lnet/minecraft/client/gui/widget/ListWidget;scrollAmount:F", opcode = 181))
	private void arctic$wheel(ListWidget list, float value) {
		// Match the newer shared ui.Scroll: 20 pixels per notch, 60 ms glide.
		arctic$target = arctic$clamp(arctic$target + Math.signum(value - scrollAmount) * 20f);
	}

	@Inject(method = "render", at = @At("HEAD"))
	private void arctic$ease(int mouseX, int mouseY, float tickDelta, CallbackInfo ci) {
		arctic$sync();
		arctic$target = arctic$clamp(arctic$target);
		scrollAmount = arctic$clamp(scrollAmount);
		long now = System.nanoTime();
		float dt = arctic$lastFrame == 0 ? 0.016f : Math.min(0.05f, (now - arctic$lastFrame) / 1e9f);
		float diff = arctic$target - scrollAmount;
		scrollAmount += diff * (1f - (float) Math.exp(-dt / 0.06f));
		if (Math.abs(arctic$target - scrollAmount) < 0.01f) scrollAmount = arctic$target;
		arctic$rendered = scrollAmount;
		arctic$lastFrame = scrollAmount == arctic$target ? 0 : now;
	}
}
