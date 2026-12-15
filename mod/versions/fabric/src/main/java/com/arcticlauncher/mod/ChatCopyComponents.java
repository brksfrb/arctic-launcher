package com.arcticlauncher.mod;

import com.arcticlauncher.client.feature.ChatCopy;
import com.arcticlauncher.client.feature.ChatTranslate;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;

/** Attach source text before wrapping, without replacing any server click/hover/insertion events. */
public final class ChatCopyComponents {
	private ChatCopyComponents() {}

	public static ChatCopy.Data data(Component message, String text) {
		String key = Compat.translationKey(message);
		Object[] args = null;
		if (key != null) {
			//#if MC >= 1.19
			args = ((net.minecraft.network.chat.contents.TranslatableContents) message.getContents()).getArgs();
			//#else
			args = ((net.minecraft.network.chat.TranslatableComponent) message).getArgs();
			//#endif
		}
		ChatTranslate.Source source = ChatTranslate.formats((k, a) -> Compat.translatable(k, a).getString()).source(text, key, args,
				arg -> arg instanceof Component ? ((Component) arg).getString() : String.valueOf(arg),
				arg -> arg instanceof Component ? ((Component) arg).getStyle().getInsertion() : null);
		return new ChatCopy.Data(text, false, false, source);
	}

	public static MutableComponent tag(Component message, String text, boolean target) {
		return tag(message, new ChatCopy.Data(text, target));
	}

	public static MutableComponent tag(Component message, ChatCopy.Data data) {
		//#if MC >= 1.16
		return tag(message, Style.EMPTY, data);
		//#else
		return tag(message, new Style(), data);
		//#endif
	}

	private static MutableComponent tag(Component message, Style parent, ChatCopy.Data data) {
		MutableComponent copy = message.copy();
		copy.getSiblings().clear();
		//#if MC >= 1.16
		Style style = message.getStyle().applyTo(parent);
		// An explicit effective bold value ensures a private, non-empty style, including for plain
		// text. Vanilla must not collapse this message's ownership into the shared EMPTY style.
		style = style.withInsertion(style.getInsertion() == null ? "" : null).withInsertion(style.getInsertion()).withBold(style.isBold());
		//#else
		Style style = message.getStyle().copy().inheritFrom(parent);
		//#endif
		((ChatCopy.Tagged) (Object) style).arctic$copyData(data);
		copy.setStyle(style);
		for (Component child : message.getSiblings()) {
			copy.append(tag(child, style, data));
		}
		return copy;
	}
}
