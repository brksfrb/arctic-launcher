package com.arcticlauncher.mod;

import com.arcticlauncher.client.feature.ChatCopy;
import com.arcticlauncher.client.feature.ChatTranslate;
import com.arcticlauncher.mod.mixin.ChatTranslateChatAccess;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.ChatComponent;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
//#if MC >= 1.16
import net.minecraft.network.chat.FormattedText;
import net.minecraft.util.FormattedCharSequence;
//#endif
//#if MC >= 26.1
import net.minecraft.client.multiplayer.chat.GuiMessage;
//#else
import net.minecraft.client.GuiMessage;
//#endif

/**
 * The chat translator on Fabric: where the message under the mouse ends (the same geometry the chat is
 * drawn with), the button's clicks, and the translated text put in when the chat lines are wrapped.
 */
public final class ChatTranslateInput {
	private ChatTranslateInput() {}

	private static ChatComponent chat(Minecraft mc) {
		//#if MC >= 26.2
		return mc.gui.hud.getChat();
		//#else
		return mc.gui.getChat();
		//#endif
	}

	/** The message under the mouse (chat open), or null. */
	public static ChatTranslate.Hover hover(int mx, int my) {
		Minecraft mc = Minecraft.getInstance();
		if (!(Compat.screen() instanceof ChatScreen) || !ChatTranslate.enabled()) return null;
		ChatComponent chat = chat(mc);
		ChatTranslateChatAccess access = (ChatTranslateChatAccess) chat;
		List<?> lines = access.arctic$lines();
		int scroll = access.arctic$scroll();
		double s = access.arctic$scale();
		//#if MC >= 1.19
		double lh = access.arctic$lineHeight();
		//#elif MC >= 1.16
		double lh = 9.0 * (mc.options.chatLineSpacing + 1.0);
		//#else
		double lh = 9.0;
		//#endif
		int h = mc.getWindow().getGuiScaledHeight();
		if (lines.isEmpty() || s <= 0 || lh <= 0) return null;
		double base = baseline(h, s);
		double row = (base - my) / (s * lh);
		if (row < 0) return null;
		int n = (int) Math.floor(row);
		int shown = Math.min(chat.getLinesPerPage(), lines.size() - scroll);
		if (n >= shown) return null;
		int index = n + scroll;
		ChatCopy.Data data = lineData(lines.get(index));
		if (data == null) return null;
		int end = index;
		//#if MC >= 1.19
		while (end > 0 && !((GuiMessage.Line) lines.get(end)).endOfEntry()) end--;
		//#else
		while (end > 0 && data.equals(lineData(lines.get(end - 1)))) end--;
		//#endif
		int endRow = end - scroll;
		if (endRow < 0) return null;
		double bottom = base - endRow * s * lh;
		double top = bottom - s * lh;
		int width = width(mc, lines.get(end));
		int chatW = (int) Math.ceil(access.arctic$width() / s);
		return new ChatTranslate.Hover(data, (int) Math.ceil(x(s, width)), (int) Math.round(top), (int) Math.round(bottom),
				(int) Math.ceil(x(s, chatW + 4)));
	}

	/** From 1.19.3 the renderer rounds down in chat space before applying the scale. */
	static double baseline(int h, double s) {
		//#if MC >= 1.19.3
		return s * Math.floor((h - 40) / s);
		//#else
		return h - 40;
		//#endif
	}

	/** Screen x of a chat-local x (the chat's own translate and scale). */
	static double x(double s, double local) {
		//#if MC >= 1.19.3
		return s * (4 + local);
		//#elif MC >= 1.17
		return 4 + s * local;
		//#else
		return 2 + s * local;
		//#endif
	}

	private static int width(Minecraft mc, Object line) {
		//#if MC >= 1.19
		return mc.font.width(((GuiMessage.Line) line).content());
		//#elif MC >= 1.16
		return mc.font.width((FormattedCharSequence) ((GuiMessage<?>) line).getMessage());
		//#else
		Component row = ((GuiMessage) line).getMessage();
		if (row instanceof ChatStampLegacyLine) {
			ChatStampLegacyLine stamped = (ChatStampLegacyLine) row;
			return stamped.slot + mc.font.width(stamped.body.getColoredString());
		}
		return mc.font.width(row.getColoredString());
		//#endif
	}

	/** The text of the message a wrapped line belongs to (its copy tag), or null. */
	private static ChatCopy.Data lineData(Object line) {
		final ChatCopy.Data[] found = {null};
		//#if MC >= 1.16
		//#if MC >= 1.19
		FormattedCharSequence seq = ((GuiMessage.Line) line).content();
		//#else
		FormattedCharSequence seq = (FormattedCharSequence) ((GuiMessage<?>) line).getMessage();
		//#endif
		seq.accept((i, style, cp) -> {
			ChatCopy.Data d = ChatCopy.data(style);
			if (d != null && !d.target && !d.stamp) {
				found[0] = d;
				return false;
			}
			return true;
		});
		//#else
		for (Component part : ((GuiMessage) line).getMessage()) {
			ChatCopy.Data d = ChatCopy.data(part.getStyle());
			if (d != null && !d.target && !d.stamp) {
				found[0] = d;
				break;
			}
		}
		//#endif
		return found[0];
	}

	/** A click in the chat screen (the game's button number, GUI pixels): true when it hit the button. */
	public static boolean click(int button, double x, double y) {
		// The game's own numbering (SDL's on 26.3, where left is 1).
		int left = button == com.arcticlauncher.mod.compat.KeyCodes.MOUSE_LEFT ? 0 : -1;
		return Compat.screen() instanceof ChatScreen && ChatTranslate.click((int) x, (int) y, left);
	}

	/** The chat screen draws: the button on the message under the mouse. */
	public static void render(com.arcticlauncher.client.gfx.Gfx g, int mx, int my, int screenW) {
		ChatTranslate.render(g, hover(mx, my), mx, my, screenW, Minecraft.getInstance().getWindow().getGuiScaledHeight());
	}

	// ---- The translation in the wrapped lines -------------------------------------------------

	/** A click or hover event of its own (the copy tag's "click to copy" hover is ours, not the server's). */
	private static boolean keeps(Style style, ChatCopy.Data d) {
		return style.getClickEvent() != null || style.getHoverEvent() != null && !(d != null && d.target);
	}

	private static int colorOf(Style style) {
		//#if MC >= 1.16
		return style.getColor() == null ? -1 : style.getColor().getValue();
		//#else
		return ChatTranslate.legacyColor(style.getColor());
		//#endif
	}

	//#if MC >= 1.16
	public static FormattedText apply(FormattedText message) {
		if (!(message instanceof Component) || !ChatTranslate.enabled()) return message;
		Component c = (Component) message;
		final List<ChatTranslate.Run<Style>> runs = new ArrayList<ChatTranslate.Run<Style>>();
		final ChatCopy.Data[] data = {null};
		//#if MC >= 26.4
		c.visitWithoutResult((style, s) -> {
		//#else
		c.visit((style, s) -> {
		//#endif
			ChatCopy.Data d = ChatCopy.data(style);
			runs.add(new ChatTranslate.Run<Style>(s, style, keeps(style, d), colorOf(style)));
			if (data[0] == null && d != null && !d.target && !d.stamp) data[0] = d;
			return java.util.Optional.empty();
		}, Style.EMPTY);
		List<ChatTranslate.Run<Style>> out = ChatTranslate.apply(runs, data[0]);
		if (out == null) return message;
		MutableComponent root = Compat.empty();
		for (ChatTranslate.Run<Style> r : out) {
			root.append(r.style == null ? ChatCopyComponents.tag(Compat.literal(r.text), data[0])
					: Compat.literal(r.text).setStyle(r.style));
		}
		return root;
	}
	//#else
	public static Component apply(Component message) {
		if (!ChatTranslate.enabled()) return message;
		List<ChatTranslate.Run<Style>> runs = new ArrayList<ChatTranslate.Run<Style>>();
		ChatCopy.Data data = null;
		for (Component part : message) {
			String s = part.getContents();
			if (s.isEmpty()) continue;
			Style style = part.getStyle().flatCopy();
			ChatCopy.Data d = ChatCopy.data(part.getStyle());
			((ChatCopy.Tagged) (Object) style).arctic$copyData(d);
			runs.add(new ChatTranslate.Run<Style>(s, style, keeps(style, d), colorOf(style)));
			if (data == null && d != null && !d.target && !d.stamp) data = d;
		}
		List<ChatTranslate.Run<Style>> out = ChatTranslate.apply(runs, data);
		if (out == null) return message;
		Component root = Compat.empty();
		for (ChatTranslate.Run<Style> r : out) {
			if (r.style == null) {
				root.append(ChatCopyComponents.tag(Compat.literal(r.text), data));
				continue;
			}
			Style style = r.style.copy();
			((ChatCopy.Tagged) (Object) style).arctic$copyData(ChatCopy.data(r.style));
			root.append(Compat.literal(r.text).setStyle(style));
		}
		return root;
	}
	//#endif
}
