package com.arcticlauncher.mod;

import com.arcticlauncher.client.feature.ChatCopy;
import com.arcticlauncher.client.feature.PersistentChat;
import com.arcticlauncher.client.feature.ScreenshotChat;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

/** The screenshot line's chat text: plain words, then buttons whose clicks Arctic handles itself (never the server). */
final class ScreenshotChatHost implements ScreenshotChat.Host {
	@Override
	public Object create(ScreenshotChat.Line line) {
		MutableComponent root = Compat.empty();
		fill(root, line);
		return root;
	}

	@Override
	public void refresh(ScreenshotChat.Line line) {
		if (!(line.root instanceof MutableComponent)) {
			return;
		}
		fill((MutableComponent) line.root, line);
		Minecraft mc = Minecraft.getInstance();
		//#if MC >= 26.2
		Object chat = mc.gui.hud.getChat();
		//#else
		Object chat = mc.gui.getChat();
		//#endif
		((PersistentChat.Hud) chat).arctic$rewrap();
	}

	@Override
	public void note(String text) {
		Minecraft mc = Minecraft.getInstance();
		//#if MC >= 26.2
		net.minecraft.client.gui.components.ChatComponent chat = mc.gui.hud.getChat();
		//#else
		net.minecraft.client.gui.components.ChatComponent chat = mc.gui.getChat();
		//#endif
		MutableComponent message = Compat.literal(text).withStyle(ChatFormatting.GRAY);
		//#if MC >= 26.1
		chat.addClientSystemMessage(message);
		//#else
		chat.addMessage(message);
		//#endif
	}

	private static void fill(MutableComponent root, ScreenshotChat.Line line) {
		root.getSiblings().clear();
		boolean first = true;
		for (ScreenshotChat.Part part : line.parts()) {
			if (!first) {
				root.append(Compat.literal(" "));
			}
			first = false;
			MutableComponent piece = Compat.literal(part.text);
			if (part.click == null) {
				root.append(piece.withStyle(ChatFormatting.GRAY));
				continue;
			}
			ChatCopy.Data data = new ChatCopy.Data(line.id(part), false);
			data.action = part.click;
			data.hover = part.hover;
			MutableComponent button = ChatCopyComponents.tag(piece.withStyle("delete".equals(part.key) ? ChatFormatting.RED : ChatFormatting.AQUA), data);
			//#if MC >= 1.21.11
			// The game only shows a chat tooltip over text that has a click event; Arctic's own click handler runs first.
			button = button.withStyle(style -> style.withClickEvent(new net.minecraft.network.chat.ClickEvent.CopyToClipboard(line.id(part))));
			//#endif
			root.append(button);
		}
	}
}
