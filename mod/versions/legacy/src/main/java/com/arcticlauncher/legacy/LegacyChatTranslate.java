package com.arcticlauncher.legacy;

import com.arcticlauncher.client.feature.ChatCopy;
import com.arcticlauncher.client.feature.ChatTranslate;
import com.arcticlauncher.legacy.mixin.ChatTranslateLegacyAccess;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.hud.ChatHud;
import net.minecraft.client.gui.hud.ChatHudLine;
import net.minecraft.client.gui.screen.ChatScreen;
import net.minecraft.text.LiteralText;
import net.minecraft.text.Style;
import net.minecraft.text.Text;

/**
 * The chat translator on 1.8.9–1.12.2 (Fabric and Forge): where the message under the mouse ends, in the
 * geometry the chat is drawn with, and the translated text put in when the chat lines are wrapped.
 */
public final class LegacyChatTranslate {
	/** The chat's origin above the bottom of the screen: the hud's {@code height - 48}, then the chat's own translate. */
	//#if MC >= 1.9
	private static final int ORIGIN = 40;
	//#else
	private static final int ORIGIN = 28;
	//#endif

	private LegacyChatTranslate() {}

	/** The message under the mouse (chat open), or null. */
	public static ChatTranslate.Hover hover(int mx, int my, int screenH) {
		MinecraftClient mc = MinecraftClient.getInstance();
		if (!(mc.currentScreen instanceof ChatScreen) || !ChatTranslate.enabled()) return null;
		ChatHud chat = mc.inGameHud.getChatHud();
		List<ChatHudLine> lines = ((ChatTranslateLegacyAccess) chat).arctic$lines();
		int scroll = ((ChatTranslateLegacyAccess) chat).arctic$scroll();
		float s = chat.getChatScale();
		int lh = LegacySmoothFont.aligned() ? LegacySmoothFont.lineHeight() : mc.textRenderer.fontHeight;
		if (lines.isEmpty() || s <= 0 || lh <= 0) return null;
		double base = screenH - ORIGIN;
		double row = (base - my) / (s * lh);
		if (row < 0) return null;
		int n = (int) Math.floor(row);
		int shown = Math.min(chat.getVisibleLineCount(), lines.size() - scroll);
		if (n >= shown) return null;
		int index = n + scroll;
		ChatCopy.Data data = lineData(lines.get(index).getText());
		if (data == null) return null;
		int end = index;
		while (end > 0 && data.equals(lineData(lines.get(end - 1).getText()))) end--;
		int endRow = end - scroll;
		if (endRow < 0) return null;
		double bottom = base - endRow * s * lh;
		double top = bottom - s * lh;
		int width = width(mc, lines.get(end).getText());
		int chatW = (int) Math.ceil(chat.getWidth() / s);
		return new ChatTranslate.Hover(data, (int) Math.ceil(2 + s * width), (int) Math.round(top), (int) Math.round(bottom),
				(int) Math.ceil(2 + s * (chatW + 4)));
	}

	private static int width(MinecraftClient mc, Text line) {
		if (line instanceof LegacyStampedLine) {
			LegacyStampedLine stamped = (LegacyStampedLine) line;
			return stamped.slot + mc.textRenderer.getStringWidth(stamped.body.asFormattedString());
		}
		return mc.textRenderer.getStringWidth(line.asFormattedString());
	}

	private static ChatCopy.Data lineData(Text line) {
		for (Object each : line) {
			Text part = (Text) each; // 1.7.10's Text is a raw Iterable
			ChatCopy.Data d = ChatCopy.data(part.getStyle());
			if (d != null && !d.target && !d.stamp) return d;
		}
		return null;
	}

	public static void render(int mx, int my, int screenW, int screenH) {
		ChatTranslate.render(new LegacyGfx(), hover(mx, my, screenH), mx, my, screenW, screenH);
	}

	/** The translation in place of (or under) the message, for wrapping. */
	public static Text apply(Text message) {
		if (!ChatTranslate.enabled()) return message;
		List<ChatTranslate.Run<Style>> runs = new ArrayList<ChatTranslate.Run<Style>>();
		ChatCopy.Data data = null;
		for (Object each : message) {
			Text part = (Text) each; // 1.7.10's Text is a raw Iterable
			String raw = part instanceof LiteralText ? ((LiteralText) part).getRawString() : part.asUnformattedString();
			if (part instanceof LegacyStampedLine.Gap || raw.isEmpty()) continue;
			ChatCopy.Data d = ChatCopy.data(part.getStyle());
			Style st = part.getStyle();
			boolean keep = st.getClickEvent() != null || st.getHoverEvent() != null && !(d != null && d.target);
			runs.add(new ChatTranslate.Run<Style>(raw, st, keep, ChatTranslate.legacyColor(st.getColor())));
			if (data == null && d != null && !d.target && !d.stamp) data = d;
		}
		List<ChatTranslate.Run<Style>> out = ChatTranslate.apply(runs, data);
		if (out == null) return message;
		Text root = new LiteralText("");
		// deepCopy resolves inherited formatting and keeps the copy tag (ChatCopyStyleMixin).
		for (ChatTranslate.Run<Style> r : out) {
			root.append(r.style == null ? LegacyChatCopy.tag(new LiteralText(r.text), data)
					: new LiteralText(r.text).setStyle(r.style.deepCopy()));
		}
		return root;
	}
}
