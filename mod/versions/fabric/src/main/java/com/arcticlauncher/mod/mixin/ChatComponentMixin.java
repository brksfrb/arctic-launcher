package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.ChatHudBudget;
import com.arcticlauncher.client.feature.ChatLog;
import com.arcticlauncher.client.feature.PersistentChat;
import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.ChatComponent;
//#if MC >= 26.1
import net.minecraft.client.multiplayer.chat.GuiMessage;
//#else
import net.minecraft.client.GuiMessage;
//#endif
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.arcticlauncher.client.Lang;
/** Chat timestamps, repeated lines stacked as "(x3)", mentions of you marked, and a longer history. */
@Mixin(ChatComponent.class)
abstract class ChatComponentMixin implements PersistentChat.Hud {
	/** Text width in GUI pixels, fractions included where the game keeps them (a proportional font's digits are not whole pixels). */
	@Unique
	private static com.arcticlauncher.client.feature.ChatStampWidth.Measure arctic$measure(net.minecraft.client.gui.Font font) {
		//#if MC >= 1.16
		return text -> font.getSplitter().stringWidth(text);
		//#else
		return font::width;
		//#endif
	}

	@Unique
	private final ChatHudBudget arctic$budget = new ChatHudBudget();

	/** Lines (and display lines) put into the chat from the saved log: the history limit does not count them. */
	@Unique
	private int arctic$loadedLines;

	/** True while saved lines are put into the chat (the history limit is lifted for that). */
	@Unique
	private boolean arctic$loading;

	@Unique
	private static final int ARCTIC_PAGE = 200;

	@Shadow
	@Final
	private List<?> trimmedMessages;

	@Shadow
	private int chatScrollbarPos;

	@Shadow
	private boolean newMessageSinceScroll;

	@Shadow
	public int getLinesPerPage() {
		return 0;
	}

	@Unique
	private void arctic$add(Component text) {
		final ChatComponent chat = (ChatComponent) (Object) this;
		//#if MC >= 26.1
		chat.addClientSystemMessage(text);
		//#else
		chat.addMessage(text);
		//#endif
	}

	/**
	 * One slice of putting the saved chat back (the disk was read in the background; at most one batch of
	 * lines per call). Each batch is older than the lines already in the chat, so it goes to the far end.
	 */
	@Unique
	private void arctic$restore() {
		com.arcticlauncher.client.feature.PersistentChat history = ArcticClient.persistentChat();
		if (history == null || history.restoring() || arctic$loading) return;
		final ChatComponent chat = (ChatComponent) (Object) this;
		int scroll = chatScrollbarPos;
		boolean unread = newMessageSinceScroll;
		int messagesBefore = allMessages.size();
		int linesBefore = trimmedMessages.size();
		arctic$loading = true;
		try {
			history.restoreStep(new com.arcticlauncher.client.feature.PersistentChat.View() {
				public void message(String text, long time) {
					arctic$add(com.arcticlauncher.mod.ChatHistoryText.decode(text));
				}
				public void sent(String text, int index) {
					// Populate up-arrow history directly: newer games also write command history
					// from addRecentChat, which must not run while restoring. Lines sent before the saved
					// ones arrived are newer, so the saved ones go in at the old end.
					java.util.List<String> recent = chat.getRecentChat();
					recent.add(Math.min(index, recent.size()), text);
				}
			});
		} finally {
			arctic$loading = false;
			java.util.Collections.rotate(allMessages, -(allMessages.size() - messagesBefore));
			java.util.Collections.rotate((List) trimmedMessages, -(trimmedMessages.size() - linesBefore));
			arctic$loadedLines += trimmedMessages.size() - linesBefore;
			arctic$budget.trim(allMessages, trimmedMessages);
			arctic$loadedLines = Math.min(arctic$loadedLines, trimmedMessages.size());
			chatScrollbarPos = Math.min(scroll, Math.max(0, trimmedMessages.size() - getLinesPerPage()));
			newMessageSinceScroll = unread;
		}
	}

	/** Scrolled near the top of what is loaded: read the next older page from the log and put it above. */
	@Inject(method = "scrollChat", at = @At("RETURN"))
	//#if MC >= 1.18
	private void arctic$older(int amount, CallbackInfo ci) {
	//#else
	private void arctic$older(double amount, CallbackInfo ci) {
	//#endif
		com.arcticlauncher.client.feature.PersistentChat history = ArcticClient.persistentChat();
		if (amount <= 0 || history == null || arctic$loading || history.restoring() || !history.hasOlder()
				|| trimmedMessages.size() >= arctic$budget.limit()
				|| trimmedMessages.size() - chatScrollbarPos > getLinesPerPage() * 3) {
			return;
		}
		java.util.List<com.arcticlauncher.client.feature.PersistentChat.Entry> page = history.olderMessages(ARCTIC_PAGE);
		if (page.isEmpty()) return;
		int scroll = chatScrollbarPos;
		boolean unread = newMessageSinceScroll;
		int messagesBefore = allMessages.size();
		int linesBefore = trimmedMessages.size();
		arctic$loading = true;
		try {
			// Added the usual way, each at the front (oldest first), then the block moves to the far end.
			history.replay(page, new com.arcticlauncher.client.feature.PersistentChat.View() {
				public void message(String text, long time) {
					arctic$add(com.arcticlauncher.mod.ChatHistoryText.decode(text));
				}
				public void sent(String text, int index) {}
			});
			java.util.Collections.rotate(allMessages, -(allMessages.size() - messagesBefore));
			java.util.Collections.rotate((List) trimmedMessages, -(trimmedMessages.size() - linesBefore));
			arctic$loadedLines += trimmedMessages.size() - linesBefore;
			arctic$budget.trim(allMessages, trimmedMessages);
			arctic$loadedLines = Math.min(arctic$loadedLines, trimmedMessages.size());
		} finally {
			arctic$loading = false;
			chatScrollbarPos = Math.min(scroll, Math.max(0, trimmedMessages.size() - getLinesPerPage()));
			newMessageSinceScroll = unread;
		}
	}

	@Inject(method = "addRecentChat", at = @At("HEAD"))
	private void arctic$sent(String text, CallbackInfo ci) {
		arctic$restore();
		if (ArcticClient.persistentChat() != null) ArcticClient.persistentChat().sent(text);
	}

	@Unique
	private static final int STACK_REFRESH_ALWAYS = 500;
	@Unique
	private static final long STACK_REFRESH_MS = 250;

	@Shadow
	@Final
	private List<GuiMessage> allMessages;

	@Unique
	private final com.arcticlauncher.client.feature.ChatStacker arctic$stacker = new com.arcticlauncher.client.feature.ChatStacker();

	@Unique
	private int arctic$repeats;

	/** When the visible lines were last rebuilt for a stacked line (a long history makes that slow). */
	@Unique
	private long arctic$stackRefreshAt;

	@Unique private boolean arctic$emojiWasOn = true;
	@Unique private int arctic$translateSeen;

	/** The font (and its width of a probe string) the visible lines were last wrapped with. */
	@Unique private net.minecraft.client.gui.Font arctic$fontSeen;
	@Unique private float arctic$fontProbe;

	@Inject(
			//#if MC >= 26.1
			method = "extractRenderState",
			//#else
			method = "render",
			//#endif
			at = @At("HEAD"))
	private void arctic$emojiSetting(CallbackInfo ci) {
		ClientConfig c = ArcticClient.config();
		boolean on = c != null && c.chatEmoji;
		// The visible lines are wrapped once, with the font of that moment. A font reload (the smooth
		// font switching on or off, a resource pack) changes the glyph widths: lines wrapped before it
		// would run past the box, so they are wrapped again when the font or its widths change.
		net.minecraft.client.gui.Font font = net.minecraft.client.Minecraft.getInstance().font;
		float probe = font == null ? 0f : arctic$measure(font).width("The quick brown fox WMi. 0123456789 [:]"); // i18n-ignore
		boolean fontChanged = arctic$fontSeen != null && (font != arctic$fontSeen || probe != arctic$fontProbe);
		arctic$fontSeen = font;
		arctic$fontProbe = probe;
		// A translation landed or was switched back: the lines are wrapped again with it.
		int translated = com.arcticlauncher.client.feature.ChatTranslate.generation();
		boolean translateChanged = translated != arctic$translateSeen;
		arctic$translateSeen = translated;
		if (on == arctic$emojiWasOn && !fontChanged && !translateChanged) return;
		arctic$emojiWasOn = on;
		//#if MC >= 1.20.6
		refreshTrimmedMessages();
		//#elif MC >= 1.19
		refreshTrimmedMessage();
		//#else
		rescaleChat();
		//#endif
	}

	@Override
	public void arctic$rewrap() {
		//#if MC >= 1.20.6
		refreshTrimmedMessages();
		//#elif MC >= 1.19
		refreshTrimmedMessage();
		//#else
		rescaleChat();
		//#endif
	}

	@Override
	public int arctic$historyLimit(int limit) {
		ClientConfig c = ArcticClient.config();
		int history = c == null ? limit : PersistentChat.historyLimit(limit,
				arctic$loading, c.chatHistory, arctic$loadedLines);
		return arctic$loading ? history : Math.min(history, arctic$budget.limit());
	}

	@Shadow
	//#if MC >= 1.20.6
	private void refreshTrimmedMessages() {}
	//#elif MC >= 1.19
	private void refreshTrimmedMessage() {}
	//#else
	// Before 1.19 the visible lines are rebuilt by rescaleChat.
	public void rescaleChat() {}
	//#endif

	/** Hide the chat: none of its lines are drawn. */
	@Inject(
			//#if MC >= 26.1
			method = "extractRenderState",
			//#else
			method = "render",
			//#endif
			at = @At("HEAD"), cancellable = true)
	private void arctic$hide(CallbackInfo ci) {
		arctic$restore();
		ClientConfig c = ArcticClient.config();
		if (c != null && c.chatOff) {
			ci.cancel();
		}
	}

	/** Keep chat when leaving: the game clears the chat on disconnect; this lets it stay. */
	@Inject(method = "clearMessages", at = @At("HEAD"), cancellable = true)
	private void arctic$keep(CallbackInfo ci) {
		ClientConfig c = ArcticClient.config();
		if (c != null && c.chatKeep && !com.arcticlauncher.client.feature.ChatClear.forced()) {
			ci.cancel();
		}
	}

	@Inject(method = "clearMessages", at = @At("RETURN"))
	private void arctic$resetHistoryAfterClear(CallbackInfo ci) {
		arctic$loadedLines = 0;
		arctic$budget.clear();
		com.arcticlauncher.client.feature.PersistentChat history = ArcticClient.persistentChat();
		if (history != null) {
			history.resetAfterGameClear();
			// A stale scroll offset lets incoming messages trigger vanilla's scroll adjustment.
			((ChatComponent) (Object) this).resetChatScroll();
		}
	}

	/** Muted players and hidden words: the line never reaches the chat. */
	@Inject(
			//#if MC >= 26.1
			method = "addMessage(Lnet/minecraft/network/chat/Component;Lnet/minecraft/network/chat/MessageSignature;Lnet/minecraft/client/multiplayer/chat/GuiMessageSource;Lnet/minecraft/client/multiplayer/chat/GuiMessageTag;)V",
			//#elif MC >= 1.19
			method = "addMessage(Lnet/minecraft/network/chat/Component;Lnet/minecraft/network/chat/MessageSignature;Lnet/minecraft/client/GuiMessageTag;)V",
			//#else
			method = "addMessage(Lnet/minecraft/network/chat/Component;I)V",
			//#endif
			at = @At("HEAD"),
			cancellable = true)
	//#if MC >= 26.1
	private void arctic$mute(Component message, net.minecraft.network.chat.MessageSignature signature,
			net.minecraft.client.multiplayer.chat.GuiMessageSource source, net.minecraft.client.multiplayer.chat.GuiMessageTag tag,
			CallbackInfo ci) {
	//#elif MC >= 1.19
	private void arctic$mute(Component message, net.minecraft.network.chat.MessageSignature signature,
			net.minecraft.client.GuiMessageTag tag, CallbackInfo ci) {
	//#else
	private void arctic$mute(Component message, int id, CallbackInfo ci) {
	//#endif
		if (ArcticClient.persistentChat() != null && ArcticClient.persistentChat().restoring()) return;
		if (ArcticClient.chatHidden(message.getString())) {
			ci.cancel();
		}
	}

	@Unique
	private static final String ARCTIC_ADD_MESSAGE =
			//#if MC >= 26.1
			"addMessage(Lnet/minecraft/network/chat/Component;Lnet/minecraft/network/chat/MessageSignature;Lnet/minecraft/client/multiplayer/chat/GuiMessageSource;Lnet/minecraft/client/multiplayer/chat/GuiMessageTag;)V";
			//#elif MC >= 1.19
			"addMessage(Lnet/minecraft/network/chat/Component;Lnet/minecraft/network/chat/MessageSignature;Lnet/minecraft/client/GuiMessageTag;)V";
			//#else
			"addMessage(Lnet/minecraft/network/chat/Component;I)V";
			//#endif

	@Inject(method = ARCTIC_ADD_MESSAGE, at = @At("RETURN"))
	private void arctic$boundHistory(CallbackInfo ci) {
		if (!arctic$loading) {
			arctic$budget.trim(allMessages, trimmedMessages);
			chatScrollbarPos = Math.min(chatScrollbarPos, Math.max(0, trimmedMessages.size() - getLinesPerPage()));
		}
	}

	@ModifyVariable(method = ARCTIC_ADD_MESSAGE, at = @At("HEAD"), argsOnly = true)
	private Component arctic$chat(Component message) {
		String text = message.getString();
		com.arcticlauncher.client.FreezeWatchdog.note("chat line, chars", text.length()); // i18n-ignore: diagnostics
		if (arctic$budget.record(text, message::toString)) {
			text = ChatLog.cap(text);
			message = com.arcticlauncher.mod.Compat.literal(text);
		}
		// Blank lines (a server clearing the chat) stay plain: no stack, timestamp, mention or archive entry.
		if (com.arcticlauncher.client.feature.ChatStacker.isBlank(text)) {
			arctic$stacker.reset();
			return message;
		}
		if (ArcticClient.persistentChat() != null) {
			if (ArcticClient.persistentChat().restoring()) {
				long time = ArcticClient.persistentChat().restoringTime();
				// Date lines and the session divider carry no time and no stamp.
				return time <= 0 ? message : arctic$stamped(com.arcticlauncher.mod.ChatCopyComponents.tag(message, text, false),
						text, new java.util.Date(time));
			}
			if (!ArcticClient.chatHidden(text)) {
				ArcticClient.persistentChat().message(com.arcticlauncher.mod.ChatHistoryText.encode(message));
			}
		}
		ClientConfig c = ArcticClient.config();
		if ("screenshot.success".equals(com.arcticlauncher.mod.Compat.translationKey(message))) {
			// The game's "Saved screenshot as ..." becomes Arctic's line with its buttons.
			com.arcticlauncher.client.feature.ScreenshotChat.Line shot = com.arcticlauncher.client.feature.ScreenshotChat.replace(text);
			if (shot != null) {
				arctic$stacker.reset();
				Component own = (Component) com.arcticlauncher.client.feature.ScreenshotChat.create(shot);
				return arctic$stamped(own, own.getString(), new java.util.Date());
			}
		}
		ArcticClient.chatLine(text);
		Component out = com.arcticlauncher.mod.ChatCopyComponents.tag(message, text, false);
		int arctic$count = c.chatStack ? arctic$stacker.next(text, c) : 1;
		if (!c.chatStack) {
			arctic$stacker.reset();
		}
		if (arctic$count > 1 && !allMessages.isEmpty()) {
			// The newest message is first: replace it with a counted copy.
			arctic$repeats = arctic$count;
			//#if MC >= 1.20.5
			allMessages.removeFirst();
			//#else
			allMessages.remove(0);
			//#endif
			// Rebuilding every visible line costs time in proportion to the history: a burst of the
			// same line rebuilds at most a few times a second (the lines catch up on the next one).
			long now = System.currentTimeMillis();
			if (allMessages.size() <= STACK_REFRESH_ALWAYS || now - arctic$stackRefreshAt >= STACK_REFRESH_MS) {
				arctic$stackRefreshAt = now;
				//#if MC >= 1.20.6
				refreshTrimmedMessages();
				//#elif MC >= 1.19
				refreshTrimmedMessage();
				//#else
				rescaleChat();
				//#endif
			}
			out = com.arcticlauncher.mod.ChatCopyComponents.tag(message, text, false).append(com.arcticlauncher.mod.ChatCopyComponents.tag(
					com.arcticlauncher.mod.Compat.literal(" (x" + arctic$repeats + ")").withStyle(ChatFormatting.GRAY), text, false));
		}
		if (c.chatMentions && com.arcticlauncher.client.feature.Mentions.mentions(text, ArcticClient.platform().playerName())) {
			// Side by side under a plain parent: as the parent, the marker's color
			// would spread to every part of the message without its own.
			out = com.arcticlauncher.mod.Compat.empty()
					.append(com.arcticlauncher.mod.ChatCopyComponents.tag(
							com.arcticlauncher.mod.Compat.literal("» ").withStyle(ChatFormatting.YELLOW), text, false)).append(out);
			ArcticClient.platform().mentionSound();
		}
		return arctic$stamped(out, text, new java.util.Date());
	}

	/** The time (or the copy tag) in front of a line; restored lines carry the time they arrived. */
	@Unique
	private static Component arctic$stamped(Component out, String text, java.util.Date when) {
		ClientConfig c = ArcticClient.config();
		if (c.chatTimestamps) {
			net.minecraft.network.chat.MutableComponent stamp = com.arcticlauncher.mod.Compat
					.literal(com.arcticlauncher.client.feature.ChatStamp.text(c, when)).withStyle(ChatFormatting.DARK_GRAY);
			if (c.chatStampBold) {
				stamp = stamp.withStyle(ChatFormatting.BOLD);
			}
			if (c.chatStampItalic) {
				stamp = stamp.withStyle(ChatFormatting.ITALIC);
			}
			out = com.arcticlauncher.mod.Compat.empty().append(com.arcticlauncher.mod.ChatCopyComponents.tag(
					stamp, new com.arcticlauncher.client.feature.ChatCopy.Data(text, true, true))).append(out);
		} else if (c.chatCopy) {
			out = com.arcticlauncher.mod.Compat.empty()
					.append(com.arcticlauncher.mod.ChatCopyComponents.tag(
							com.arcticlauncher.mod.Compat.literal("[Copy] ").withStyle(ChatFormatting.DARK_GRAY), text, true)).append(out);
		}
		return out;
	}
}
