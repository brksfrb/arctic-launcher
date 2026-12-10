package com.arcticlauncher.client.menu;

import java.util.List;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.config.QuickMessage;
import com.arcticlauncher.client.feature.QuickMessages;
import com.arcticlauncher.client.ui.Button;
import com.arcticlauncher.client.ui.KeyButton;
import com.arcticlauncher.client.ui.Label;
import com.arcticlauncher.client.ui.TextField;

import com.arcticlauncher.client.Lang;
/** Settings forms for the chat mods: quick messages, Auto GG, streamer mode. */
final class ChatForms {
	private static final int FIELD_H = 18;
	private static final int GAP = 4;
	private static final int REMOVE_W = 20;
	private static final int ADD_W = 120;
	private static final int SIDE_FIELD_W = 140;
	private static final int MAX_TEXT = 256;
	private static final int MAX_GG = 64;
	private static final int MAX_NAME = 16;

	private ChatForms() {}

	/** Keys that send a line: key, text, remove; then Add. */
	static void quickMessages(final Host host, Form f) {
		final List<QuickMessage> list = ArcticClient.config().quickMessages;
		f.section(Lang.t("social.messages"));
		f.note(Lang.t("social.press_the_key_to_send_the_line_start_with"));
		f.note(Lang.t("social.fills_in") + QuickMessages.PLACEHOLDERS);
		f.gap(4);
		for (final QuickMessage m : list) {
			int top = f.row(FIELD_H + GAP);
			KeyButton key = f.put(new KeyButton(new KeyButton.Binding() {
				@Override
				public String get() {
					return m.key;
				}

				@Override
				public void set(String k) {
					m.key = k;
					ArcticClient.saveConfig();
				}
			}), f.x, top, Form.KEY_W, FIELD_H);
			host.listenKeys(key);
			final TextField text = new TextField(Lang.t("social.message_or_command"), MAX_TEXT, TextField.ANY).text(m.text);
			text.onChange(() -> m.text = text.text());
			f.put(text, f.x + Form.KEY_W + GAP, top, f.w - Form.KEY_W - REMOVE_W - GAP * 2, FIELD_H);
			f.put(new Button("×", () -> {
				list.remove(m);
				ArcticClient.saveConfig();
				host.rebuild();
			}), f.x + f.w - REMOVE_W, top, REMOVE_W, FIELD_H);
		}
		if (list.size() < QuickMessages.MAX) {
			int top = f.row(FIELD_H + GAP);
			f.put(new Button(Lang.t("social.add_a_message"), () -> {
				QuickMessage m = new QuickMessage();
				m.text = list.isEmpty() ? Lang.t("social.im_at") : "";
				list.add(m);
				ArcticClient.saveConfig();
				host.rebuild();
			}).primary(), f.x, top, ADD_W, FIELD_H);
		}
	}

	static void autoText(final Host host, Form f) {
		final java.util.List<com.arcticlauncher.client.config.AutoReply> list = ArcticClient.config().autoReplies;
		f.section(Lang.t("social.answers"));
		f.note(Lang.t("social.when_a_chat_line_contains_the_left_text_the"));
		f.note(Lang.t("social.a_left_text_starting_with_is_a_command_you_type"));
		f.note(Lang.t("social.each_answer_is_sent_at_most_every_5_seconds") + QuickMessages.PLACEHOLDERS);
		f.gap(4);
		for (final com.arcticlauncher.client.config.AutoReply r : list) {
			int top = f.row(FIELD_H + GAP);
			int half = (f.w - REMOVE_W - GAP * 2) / 2;
			final TextField when = new TextField(Lang.t("social.when_a_line_says"), MAX_TEXT, TextField.ANY).text(r.when);
			when.onChange(() -> r.when = when.text());
			f.put(when, f.x, top, half, FIELD_H);
			final TextField say = new TextField(Lang.t("social.send"), MAX_TEXT, TextField.ANY).text(r.say);
			say.onChange(() -> r.say = say.text());
			f.put(say, f.x + half + GAP, top, f.w - half - REMOVE_W - GAP * 2, FIELD_H);
			f.put(new Button("×", () -> {
				list.remove(r);
				ArcticClient.saveConfig();
				host.rebuild();
			}), f.x + f.w - REMOVE_W, top, REMOVE_W, FIELD_H);
		}
		if (list.size() < com.arcticlauncher.client.feature.AutoReplies.MAX) {
			int top = f.row(FIELD_H + GAP);
			f.put(new Button(Lang.t("social.add_an_answer"), () -> {
				list.add(new com.arcticlauncher.client.config.AutoReply());
				ArcticClient.saveConfig();
				host.rebuild();
			}).primary(), f.x, top, ADD_W, FIELD_H);
		}
	}

	static void autoGg(Host host, Form f) {
		final ClientConfig c = ArcticClient.config();
		f.section(Lang.t("social.message"));
		int top = f.row(Form.ROW);
		f.put(new Label(Lang.t("social.what_to_say"), Label.Kind.TEXT), f.x + 4, top, f.w - SIDE_FIELD_W - 8, Form.ROW);
		final TextField gg = new TextField("gg", MAX_GG, TextField.ANY).text(c.autoGgMessage);
		gg.onChange(() -> c.autoGgMessage = gg.text().trim().isEmpty() ? "gg" : gg.text());
		f.put(gg, f.x + f.w - SIDE_FIELD_W, top + (Form.ROW - FIELD_H) / 2, SIDE_FIELD_W, FIELD_H);
		f.note(Lang.t("social.sent_once_when_a_game_ends_hypixel_minemen"));
	}

	static void streamer(Host host, Form f) {
		final ClientConfig c = ArcticClient.config();
		f.section(Lang.t("social.key"));
		f.key(Lang.t("social.streamer_mode_key"), Lang.t("social.switches_it_on_and_off"), Form.key(() -> c.streamerKey, k -> c.streamerKey = k));
		f.section(Lang.t("social.name"));
		int top = f.row(Form.ROW);
		f.put(new Label(Lang.t("social.shown_instead_of_yours"), Label.Kind.TEXT), f.x + 4, top, f.w - SIDE_FIELD_W - 8, Form.ROW);
		final TextField name = new TextField(Lang.t("social.streamer"), MAX_NAME, TextField.ANY).text(c.streamerName);
		name.onChange(() -> c.streamerName = name.text().trim().isEmpty() ? "Streamer" : name.text().trim());
		f.put(name, f.x + f.w - SIDE_FIELD_W, top + (Form.ROW - FIELD_H) / 2, SIDE_FIELD_W, FIELD_H);
		f.note(Lang.t("social.also_hides_your_skin_and_the_server_address"));
	}

	/** Proximity voice chat: the switch (kept by the launcher) and the push-to-talk key. */
	static void voice(Host host, Form f) {
		final ClientConfig c = ArcticClient.config();
		final com.arcticlauncher.client.voice.VoiceLink voice = ArcticClient.voice();
		f.section(Lang.t("social.voice_chat"));
		if (voice != null) {
			f.toggle(Lang.t("social.voice_chat"), Lang.t("social.voice_switch_hint"), voice::enabled, voice::setEnabled);
			f.put(new Label("", Label.Kind.ACCENT) {
				@Override
				protected void draw(com.arcticlauncher.client.gfx.Gfx g, com.arcticlauncher.client.style.Style s, int mx, int my, float dt) {
					text(voice.statusText());
					super.draw(g, s, mx, my, dt);
				}
			}, f.x + 4, f.row(14), f.w - 4, 14);
		}
		f.key(Lang.t("social.voice_talk_key"), Lang.t("social.voice_hold_to_talk"), Form.key(() -> c.voiceKey, k -> c.voiceKey = k));
		f.note(Lang.t("social.voice_more_settings_note"));
	}
}
