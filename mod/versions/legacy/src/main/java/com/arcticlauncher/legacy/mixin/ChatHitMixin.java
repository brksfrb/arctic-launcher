package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.legacy.LegacySmoothFont;
import com.arcticlauncher.legacy.LegacyStampedLine;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import java.util.List;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.hud.ChatHud;
import net.minecraft.client.gui.hud.ChatHudLine;
import net.minecraft.client.util.Window;
import net.minecraft.text.LiteralText;
import net.minecraft.text.Text;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Chat lines are spaced by a hardcoded 9, and clicks divide by the vanilla font height, which is
 * also 9. Inter's own line (ascent, descent and leading) is taller, so a click on the text lands
 * on the neighbouring line. Drawing and hit-testing share that line height.
 *
 * <p>The click's origin is the same translate the chat is drawn with (2 across, and 48 down from
 * the bottom of the screen then 20 back up). The vanilla click math uses 3 and 27, one pixel off
 * that translate; with the vanilla bitmap that pixel is the empty top of a 9px cell, and with
 * Inter it cuts into the letter.
 */
@Mixin(ChatHud.class)
abstract class ChatHitMixin {
	/** {@code GlStateManager.translate(2, 20)} inside the chat, after the hud's {@code scaledHeight - 48}. */
	private static final int RENDER_X = 2;
	private static final int RENDER_Y = 48 - 20;

	@Shadow
	private int scrolledLines;
	@Shadow
	private List<ChatHudLine> visibleMessages;

	@Shadow
	public abstract boolean isChatFocused();

	@Shadow
	public abstract int getVisibleLineCount();

	@Shadow
	public abstract float getChatScale();

	@Shadow
	public abstract int getWidth();

	@ModifyConstant(method = {"render", "getVisibleLineCount"}, constant = @Constant(intValue = 9))
	private int arctic$line(int vanilla) {
		return LegacySmoothFont.aligned() ? LegacySmoothFont.lineHeight() : vanilla;
	}

	/** The pen sits one pixel below the top of the line, as the vanilla 8 does in a line of 9. */
	@ModifyConstant(method = "render", constant = @Constant(intValue = 8))
	private int arctic$pen(int vanilla) {
		return LegacySmoothFont.aligned() ? LegacySmoothFont.lineHeight() - 1 : vanilla;
	}

	@Redirect(method = "render", at = @At(value = "FIELD", target = "Lnet/minecraft/client/font/TextRenderer;fontHeight:I"))
	private int arctic$height(TextRenderer font) {
		return LegacySmoothFont.aligned() ? LegacySmoothFont.lineHeight() : font.fontHeight;
	}

	//#if MC >= 1.8
	@WrapOperation(method = "render", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/font/TextRenderer;drawWithShadow(Ljava/lang/String;FFI)I"))
	private int arctic$drawStamp(TextRenderer font, String text, float x, float y, int color,
			Operation<Integer> draw, @Local ChatHudLine row) {
	//#else
	// 1.7.10 draws chat lines with method_956 (drawWithShadow at whole pixels).
	@WrapOperation(method = "render", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/font/TextRenderer;method_956(Ljava/lang/String;III)I"))
	private int arctic$drawStamp(TextRenderer font, String text, int x, int y, int color,
			Operation<Integer> draw, @Local ChatHudLine row) {
	//#endif
		if (!(row.getText() instanceof LegacyStampedLine)) return draw.call(font, text, x, y, color);
		LegacyStampedLine line = (LegacyStampedLine) row.getText();
		if (line.stamp != null) draw.call(font, line.stamp.asFormattedString(), x, y, color);
		return draw.call(font, line.body.asFormattedString(), x + line.slot, y, color);
	}

	@WrapOperation(method = "getTextAt", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/font/TextRenderer;getStringWidth(Ljava/lang/String;)I"))
	private int arctic$stampHitWidth(TextRenderer font, String text, Operation<Integer> width, @Local Text part) {
		return part instanceof LegacyStampedLine.Gap ? ((LegacyStampedLine.Gap) part).width : width.call(font, text);
	}

	@Inject(method = "getTextAt", at = @At("HEAD"), cancellable = true)
	private void arctic$hit(int mouseX, int mouseY, CallbackInfoReturnable<Text> cir) {
		if (!LegacySmoothFont.aligned()) {
			return;
		}
		if (!isChatFocused()) {
			cir.setReturnValue(null);
			return;
		}
		MinecraftClient mc = MinecraftClient.getInstance();
		int scale = com.arcticlauncher.legacy.LegacyCompat.window(mc).getScaleFactor();
		float chatScale = getChatScale();
		int x = (int) Math.floor((mouseX / (float) scale - RENDER_X) / chatScale);
		int y = (int) Math.floor((mouseY / (float) scale - RENDER_Y) / chatScale);
		if (x < 0 || y < 0) {
			cir.setReturnValue(null);
			return;
		}
		int visible = Math.min(getVisibleLineCount(), visibleMessages.size());
		int lineHeight = LegacySmoothFont.lineHeight();
		if (x > (int) Math.floor(getWidth() / chatScale) || y >= lineHeight * visible) {
			cir.setReturnValue(null);
			return;
		}
		int index = y / lineHeight + scrolledLines;
		if (index < 0 || index >= visibleMessages.size()) {
			cir.setReturnValue(null);
			return;
		}
		int pen = 0;
		TextRenderer font = mc.textRenderer;
		for (Object o : visibleMessages.get(index).getText()) {
			Text part = (Text) o;
			if (!(part instanceof LiteralText)) {
				continue;
			}
			pen += part instanceof LegacyStampedLine.Gap ? ((LegacyStampedLine.Gap) part).width
					: font.getStringWidth(com.arcticlauncher.legacy.LegacyCompat.renderChatText(((LiteralText) part).getRawString(), false));
			if (pen > x) {
				cir.setReturnValue(part);
				return;
			}
		}
		cir.setReturnValue(null);
	}
}
