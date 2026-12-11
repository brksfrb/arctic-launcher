package com.arcticlauncher.legacy;

import com.arcticlauncher.client.feature.ChatCopy;
import com.arcticlauncher.client.feature.PersistentChat;
import com.arcticlauncher.client.feature.ScreenshotChat;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.LiteralText;
import net.minecraft.text.Text;

/** The screenshot line's chat text: plain words, then buttons whose clicks Arctic handles itself (never the server). */
final class LegacyScreenshotChatHost implements ScreenshotChat.Host {
	@Override
	public Object create(ScreenshotChat.Line line) {
		Text root = new LiteralText("");
		fill(root, line);
		return root;
	}

	@Override
	public void refresh(ScreenshotChat.Line line) {
		if (!(line.root instanceof Text)) {
			return;
		}
		fill((Text) line.root, line);
		((PersistentChat.Hud) MinecraftClient.getInstance().inGameHud.getChatHud()).arctic$rewrap();
	}

	@Override
	public void note(String text) {
		MinecraftClient.getInstance().inGameHud.getChatHud().addMessage(new LiteralText("§7" + text));
	}

	private static void fill(Text root, ScreenshotChat.Line line) {
		root.getSiblings().clear();
		boolean first = true;
		for (ScreenshotChat.Part part : line.parts()) {
			if (!first) {
				root.append(new LiteralText(" "));
			}
			first = false;
			if (part.click == null) {
				root.append(new LiteralText("§7" + part.text));
				continue;
			}
			ChatCopy.Data data = new ChatCopy.Data(line.id(part), false);
			data.action = part.click;
			data.hover = part.hover;
			root.append(LegacyChatCopy.tag(new LiteralText(("delete".equals(part.key) ? "§c" : "§b") + part.text), data));
		}
	}
}
