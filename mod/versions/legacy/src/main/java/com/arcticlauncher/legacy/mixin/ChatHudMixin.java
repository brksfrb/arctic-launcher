package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.legacy.LegacyHooks;
import com.arcticlauncher.legacy.LegacyStampedLine;
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.feature.ChatCopy;
import com.arcticlauncher.client.feature.ChatStampWidth;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.text.LiteralText;
import net.minecraft.client.gui.hud.ChatHud;
import net.minecraft.text.Text;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.feature.PersistentChat;
/** Chat timestamps, repeated lines stacked, mentions of you marked, and Auto GG. */
@Mixin(ChatHud.class)
abstract class ChatHudMixin implements PersistentChat.Hud {
	/** Lines (and display lines) put into the chat from the saved log: the history limit does not count them. */
	@Unique
	private int arctic$loadedLines;

	/** True while saved lines are put into the chat (the history limit is lifted for that). */
	@Unique
	private boolean arctic$loading;

	/** Vanilla can call scroll while it is still iterating the message list. */
	@Unique private boolean arctic$rewrapping;

	@Unique
	private static final int ARCTIC_PAGE = 200;

	@Shadow
	@Final
	private java.util.List<net.minecraft.client.gui.hud.ChatHudLine> visibleMessages;

	@Shadow
	private int scrolledLines;

	@Shadow
	private boolean hasUnreadNewMessages;

	@Shadow
	public int getVisibleLineCount() {
		return 0;
	}

	/**
	 * One slice of putting the saved chat back (the disk was read in the background; at most one batch of
	 * lines per call). Each batch is older than the lines already in the chat, so it goes to the far end.
	 */
	@Unique
	private void arctic$restore() {
		com.arcticlauncher.client.feature.PersistentChat history = ArcticClient.persistentChat();
		if (history == null || history.restoring() || arctic$loading) return;
		final ChatHud chat = (ChatHud) (Object) this;
		int scroll = scrolledLines;
		boolean unread = hasUnreadNewMessages;
		int messagesBefore = messages.size();
		int linesBefore = visibleMessages.size();
		arctic$loading = true;
		try {
			history.restoreStep(new com.arcticlauncher.client.feature.PersistentChat.View() {
				public void message(String text, long time) {
					chat.addMessage(new net.minecraft.text.LiteralText(com.arcticlauncher.client.feature.ChatArchiveText.toLegacy(text)));
				}
				public void sent(String text, int index) {
					// Lines sent before the saved ones arrived are newer: the saved ones go in at the old end.
					java.util.List<String> recent = chat.getMessageHistory();
					recent.add(Math.min(index, recent.size()), text);
				}
			});
		} finally {
			arctic$loading = false;
			java.util.Collections.rotate(messages, -(messages.size() - messagesBefore));
			java.util.Collections.rotate(visibleMessages, -(visibleMessages.size() - linesBefore));
			arctic$loadedLines += visibleMessages.size() - linesBefore;
			scrolledLines = scroll;
			hasUnreadNewMessages = unread;
		}
	}

	/** Scrolled near the top of what is loaded: read the next older page from the log and put it above. */
	@Inject(method = "scroll", at = @At("RETURN"))
	private void arctic$older(int amount, CallbackInfo ci) {
		com.arcticlauncher.client.feature.PersistentChat history = ArcticClient.persistentChat();
		if (amount <= 0 || arctic$rewrapping || history == null || arctic$loading || history.restoring() || !history.hasOlder()
				|| visibleMessages.size() - scrolledLines > getVisibleLineCount() * 3) {
			return;
		}
		java.util.List<com.arcticlauncher.client.feature.PersistentChat.Entry> page = history.olderMessages(ARCTIC_PAGE);
		if (page.isEmpty()) return;
		final ChatHud chat = (ChatHud) (Object) this;
		int scroll = scrolledLines;
		boolean unread = hasUnreadNewMessages;
		int messagesBefore = messages.size();
		int linesBefore = visibleMessages.size();
		arctic$loading = true;
		try {
			// Added the usual way, each at the front (oldest first), then the block moves to the far end.
			history.replay(page, new com.arcticlauncher.client.feature.PersistentChat.View() {
				public void message(String text, long time) {
					chat.addMessage(new net.minecraft.text.LiteralText(com.arcticlauncher.client.feature.ChatArchiveText.toLegacy(text)));
				}
				public void sent(String text, int index) {}
			});
			java.util.Collections.rotate(messages, -(messages.size() - messagesBefore));
			java.util.Collections.rotate(visibleMessages, -(visibleMessages.size() - linesBefore));
			arctic$loadedLines += visibleMessages.size() - linesBefore;
		} finally {
			arctic$loading = false;
			scrolledLines = scroll;
			hasUnreadNewMessages = unread;
		}
	}

	@Inject(method = "addToMessageHistory", at = @At("HEAD"))
	private void arctic$sent(String text, CallbackInfo ci) {
		arctic$restore();
		if (ArcticClient.persistentChat() != null) ArcticClient.persistentChat().sent(text);
	}

	@Shadow
	@Final
	private java.util.List<net.minecraft.client.gui.hud.ChatHudLine> messages;

	@Shadow
	public void reset() {}

	@Unique
	private final com.arcticlauncher.client.feature.ChatStacker arctic$stacker = new com.arcticlauncher.client.feature.ChatStacker();

	@Unique private boolean arctic$emojiWasOn = true;
	@Unique private int arctic$translateSeen;

	// Timestamps get a slot of their own and chat emoji become pictures in the lines a message is wrapped into
	// (1.7.10 wraps inside addMessage itself: no Texts.wrapLines to hold, so it has its own hooks below).
	//#if MC >= 1.8
	@WrapOperation(method = "addMessage(Lnet/minecraft/text/Text;IIZ)V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/client/util/Texts;wrapLines(Lnet/minecraft/text/Text;ILnet/minecraft/client/font/TextRenderer;ZZ)Ljava/util/List;"))
	private List<Text> arctic$layout(Text message, int width, TextRenderer font, boolean trimSpace, boolean colors,
			Operation<List<Text>> wrap) {
		message = com.arcticlauncher.legacy.LegacyChatTranslate.apply(message);
		List<Text> parts = message.getSiblings();
		Text stamp = parts.isEmpty() ? null : parts.get(0);
		ChatCopy.Data data = stamp == null ? null : ChatCopy.data(stamp.getStyle());
		if (data == null || !data.stamp) {
			return wrap.call(com.arcticlauncher.legacy.LegacyEmotes.layout(message), width, font, trimSpace, colors);
		}
		ChatStampWidth.Measure measure = text -> font.getStringWidth(com.arcticlauncher.legacy.LegacyCompat.renderChatText(text, colors));
		int stampWidth = (int) measure.width(((LiteralText) stamp).getRawString());
		int slot = Math.max(stampWidth, ChatStampWidth.slot(ArcticClient.config(), font, measure));
		if (slot >= width) {
			return wrap.call(com.arcticlauncher.legacy.LegacyEmotes.layout(message), width, font, trimSpace, colors);
		}

		Text body = new LiteralText("");
		for (int i = 1; i < parts.size(); i++) body.append(parts.get(i).copy());
		List<Text> wrapped = wrap.call(com.arcticlauncher.legacy.LegacyEmotes.layout(body), width - slot, font, trimSpace, colors);
		List<Text> lines = new ArrayList<Text>(wrapped.size());
		Text displayedStamp = new LiteralText(com.arcticlauncher.legacy.LegacyCompat.renderChatText(((LiteralText) stamp).getRawString(), colors))
				.setStyle(stamp.getStyle().deepCopy());
		for (int i = 0; i < wrapped.size(); i++) {
			lines.add(new LegacyStampedLine(i == 0 ? displayedStamp : null, wrapped.get(i), slot, i == 0 ? stampWidth : 0));
		}
		return lines;
	}
	//#else
	/** The message being added starts with a timestamp (or [Copy]) that gets a slot of its own: its text, and the slot. */
	@Unique private Text arctic$stamp;
	@Unique private int arctic$slot;
	@Unique private int arctic$stampWidth;
	/** The next display line of that message is its first (the one that shows the stamp). */
	@Unique private boolean arctic$firstRow;

	/**
	 * 1.7.10 wraps the message inside addMessage, into this width: a stamped message's body wraps in what is left
	 * beside the stamp's slot (as Texts.wrapLines is given on 1.8+).
	 */
	@WrapOperation(method = "addMessage(Lnet/minecraft/text/Text;IIZ)V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/util/math/MathHelper;floor(F)I"))
	private int arctic$bodyWidth(float exact, Operation<Integer> floor,
			@com.llamalad7.mixinextras.sugar.Local(argsOnly = true) Text message) {
		int width = floor.call(exact);
		arctic$stamp = null;
		List<?> parts = message.getSiblings();
		Text stamp = parts.isEmpty() ? null : (Text) parts.get(0);
		ChatCopy.Data data = stamp == null ? null : ChatCopy.data(stamp.getStyle());
		if (data == null || !data.stamp || !(stamp instanceof LiteralText)) {
			return width;
		}
		final TextRenderer font = net.minecraft.client.MinecraftClient.getInstance().textRenderer;
		// The line's text as 1.7.10 shows it: without its colors when chat colors are off.
		ChatStampWidth.Measure measure = text -> font.getStringWidth(com.arcticlauncher.legacy.LegacyCompat.renderChatText(text, false));
		int stampWidth = (int) measure.width(((LiteralText) stamp).getRawString());
		int slot = Math.max(stampWidth, ChatStampWidth.slot(ArcticClient.config(), font, measure));
		if (slot >= width) {
			return width;
		}
		arctic$stamp = new LiteralText(com.arcticlauncher.legacy.LegacyCompat.renderChatText(((LiteralText) stamp).getRawString(), false))
				.setStyle(stamp.getStyle().deepCopy());
		arctic$slot = slot;
		arctic$stampWidth = stampWidth;
		arctic$firstRow = true;
		return width - slot;
	}

	/** What gets wrapped: without the stamp when it has a slot, and with chat emoji shown as pictures. */
	@WrapOperation(method = "addMessage(Lnet/minecraft/text/Text;IIZ)V",
			at = @At(value = "INVOKE", target = "Lcom/google/common/collect/Lists;newArrayList(Ljava/lang/Iterable;)Ljava/util/ArrayList;"))
	private ArrayList<?> arctic$layout(Iterable<?> source, Operation<ArrayList<?>> list) {
		Text message = (Text) source;
		if (arctic$stamp != null) {
			List<?> parts = message.getSiblings();
			Text body = new LiteralText("");
			for (int i = 1; i < parts.size(); i++) body.append(((Text) parts.get(i)).copy());
			message = body;
		}
		return list.call(com.arcticlauncher.legacy.LegacyEmotes.layout(message));
	}

	/** Each display line of a stamped message: the stamp on the first, the body beside the slot on all. */
	@org.spongepowered.asm.mixin.injection.ModifyArg(method = "addMessage(Lnet/minecraft/text/Text;IIZ)V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/hud/ChatHudLine;<init>(ILnet/minecraft/text/Text;I)V", ordinal = 0),
			index = 1)
	private Text arctic$stampRow(Text row) {
		if (arctic$stamp == null) {
			return row;
		}
		boolean first = arctic$firstRow;
		arctic$firstRow = false;
		return new LegacyStampedLine(first ? arctic$stamp : null, row, arctic$slot, first ? arctic$stampWidth : 0);
	}
	//#endif

	@Inject(method = "render", at = @At("HEAD"))
	private void arctic$emojiSetting(CallbackInfo ci) {
		com.arcticlauncher.client.config.ClientConfig c = com.arcticlauncher.client.ArcticClient.config();
		boolean on = c != null && c.chatEmoji;
		// The visible lines are wrapped once, with the font of that moment: when the smooth font is
		// switched (or its widths change) they are wrapped again, or they run past the box.
		net.minecraft.client.font.TextRenderer font = net.minecraft.client.MinecraftClient.getInstance().textRenderer;
		float probe = font == null ? 0f : font.getStringWidth("The quick brown fox WMi. 0123456789 [:]"); // i18n-ignore
		boolean fontChanged = arctic$fontSeen && probe != arctic$fontProbe;
		arctic$fontSeen = font != null;
		arctic$fontProbe = probe;
		// A translation landed or was switched back: the lines are wrapped again with it.
		int translated = com.arcticlauncher.client.feature.ChatTranslate.generation();
		boolean translateChanged = translated != arctic$translateSeen;
		arctic$translateSeen = translated;
		if (on == arctic$emojiWasOn && !fontChanged && !translateChanged) return;
		arctic$emojiWasOn = on;
		arctic$rewrap();
	}

	@Unique
	private void arctic$rewrap() {
		int scroll = scrolledLines;
		boolean unread = hasUnreadNewMessages;
		arctic$rewrapping = true;
		try {
			scrolledLines = 0;
			reset();
		} finally {
			arctic$rewrapping = false;
			scrolledLines = Math.max(0, Math.min(scroll, visibleMessages.size() - getVisibleLineCount()));
			hasUnreadNewMessages = scrolledLines > 0 && unread;
		}
	}

	/** The width of a probe string when the visible lines were last wrapped (0 before the first frame). */
	@Unique private float arctic$fontProbe;
	@Unique private boolean arctic$fontSeen;

	@Override
	public int arctic$historyLimit(int limit) {
		com.arcticlauncher.client.config.ClientConfig c = com.arcticlauncher.client.ArcticClient.config();
		return c == null ? limit : PersistentChat.historyLimit(limit,
				arctic$loading, c.chatHistory, arctic$loadedLines);
	}

	/** Hide the chat: none of its lines are drawn. */
	@Inject(method = "render", at = @At("HEAD"), cancellable = true)
	private void arctic$hide(CallbackInfo ci) {
		arctic$restore();
		com.arcticlauncher.client.config.ClientConfig c = com.arcticlauncher.client.ArcticClient.config();
		if (c != null && c.chatOff) {
			ci.cancel();
		}
	}

	/** Keep chat when leaving: the game clears the chat on disconnect; this lets it stay. */
	@Inject(method = {"clear()V", "clear(Z)V"}, at = @At("HEAD"), cancellable = true, require = 1)
	private void arctic$keep(CallbackInfo ci) {
		com.arcticlauncher.client.config.ClientConfig c = com.arcticlauncher.client.ArcticClient.config();
		if (c != null && c.chatKeep) {
			ci.cancel();
		}
	}

	@Inject(method = {"clear()V", "clear(Z)V"}, at = @At("RETURN"), require = 1)
	private void arctic$resetHistoryAfterClear(CallbackInfo ci) {
		arctic$loadedLines = 0;
		com.arcticlauncher.client.feature.PersistentChat history = ArcticClient.persistentChat();
		if (history != null) {
			history.resetAfterGameClear();
		}
	}

	/** Muted players and hidden words: the line never reaches the chat. */
	@Inject(method = "addMessage(Lnet/minecraft/text/Text;I)V", at = @At("HEAD"), cancellable = true)
	private void arctic$mute(Text message, int id, CallbackInfo ci) {
		if (ArcticClient.persistentChat() != null && ArcticClient.persistentChat().restoring()) return;
		if (com.arcticlauncher.client.ArcticClient.chatHidden(message.asUnformattedString())) {
			ci.cancel();
		}
	}

	@ModifyVariable(method = "addMessage(Lnet/minecraft/text/Text;I)V", at = @At("HEAD"), argsOnly = true)
	private Text arctic$chat(Text message) {
		com.arcticlauncher.client.FreezeWatchdog.note("chat line, chars", // i18n-ignore: diagnostics
				 message.asUnformattedString().length());
		// Blank lines (a server clearing the chat) stay plain: no stack, timestamp, mention or archive entry.
		if (com.arcticlauncher.client.feature.ChatStacker.isBlank(message.asUnformattedString())) {
			arctic$stacker.reset();
			return message;
		}
		String source = message.asUnformattedString();
		PersistentChat history = ArcticClient.persistentChat();
		ChatCopy.Data data = history != null && history.restoringSource() != null
				? new ChatCopy.Data(source, false, false, history.restoringSource()) : com.arcticlauncher.legacy.LegacyChatCopy.data(message, source);
		if (history != null) {
			if (history.restoring()) {
				return LegacyHooks.restoredChat(message, history.restoringTime(), data);
			}
			if (!ArcticClient.chatHidden(source)) {
				history.message(com.arcticlauncher.client.feature.ChatArchiveText.toLegacy(message.asFormattedString()), data.source);
			}
		}
		com.arcticlauncher.client.config.ClientConfig c = com.arcticlauncher.client.ArcticClient.config();
		Text base = message;
		if (c != null && c.chatStack) {
			int count = arctic$stacker.next(message.asUnformattedString(), c);
			if (count > 1 && !messages.isEmpty()) {
				// The newest message is first: replace it with a counted copy.
				messages.remove(0);
				arctic$rewrap();
				base = message.copy().append(new net.minecraft.text.LiteralText("§7 (x" + count + ")"));
			}
		} else {
			arctic$stacker.reset();
		}
		return LegacyHooks.chat(base, data);
	}
}
