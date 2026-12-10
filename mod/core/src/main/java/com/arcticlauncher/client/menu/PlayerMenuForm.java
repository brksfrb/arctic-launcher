package com.arcticlauncher.client.menu;

import java.util.List;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.config.PlayerAction;
import com.arcticlauncher.client.feature.PlayerActions;
import com.arcticlauncher.client.ui.Button;
import com.arcticlauncher.client.ui.Label;
import com.arcticlauncher.client.ui.TextField;

/** The player menu's settings: its key, and the editor for your own entries (name, command, order). */
final class PlayerMenuForm {
	private static final int FIELD_H = 18;
	private static final int GAP = 4;
	private static final int MOVE_W = 16;
	private static final int REMOVE_W = 20;
	private static final int NAME_W = 92;
	private static final int ADD_W = 110;
	private static final int RESET_W = 120;
	private static final int HEAD_H = 11;

	private PlayerMenuForm() {}

	static void build(final Host host, Form f) {
		final ClientConfig c = ArcticClient.config();
		f.section(Lang.t("mods.key"));
		f.key(Lang.t("mods.player_menu_key"), Lang.t("mods.press_it_with_the_crosshair_on_a_player"),
				Form.key(() -> c.playerMenuKey, k -> c.playerMenuKey = k));
		f.gap(2);
		f.note(Lang.t("mods.aimed_anywhere_else_the_key_does_what_it"));

		f.section(Lang.t("mods.your_actions"));
		f.note(Lang.t("mods.a_name_for_the_wheel_and_the_chat_line_or"));
		f.note(Lang.t("mods.player_becomes_their_name_one_click_sends_it"));
		f.gap(4);
		final List<PlayerAction> list = c.playerActions;
		int nameX = f.x + (MOVE_W + 2) * 2 + GAP;
		int commandX = nameX + NAME_W + GAP;
		int commandW = f.x + f.w - REMOVE_W - GAP - commandX;
		if (!list.isEmpty()) {
			int head = f.row(HEAD_H);
			f.put(new Label(Lang.t("mods.name"), Label.Kind.MUTED), nameX + 2, head, NAME_W, HEAD_H);
			f.put(new Label(Lang.t("mods.what_it_sends"), Label.Kind.MUTED), commandX + 2, head, commandW, HEAD_H);
		}
		for (int i = 0; i < list.size(); i++) {
			final int index = i;
			final PlayerAction a = list.get(i);
			int top = f.row(FIELD_H + GAP);
			f.put(new Button("▲", () -> move(host, list, index, -1)).enabled(i > 0), f.x, top, MOVE_W, FIELD_H);
			f.put(new Button("▼", () -> move(host, list, index, 1)).enabled(i < list.size() - 1), f.x + MOVE_W + 2, top, MOVE_W, FIELD_H);
			final TextField name = new TextField(Lang.t("mods.name"), PlayerActions.MAX_LABEL, TextField.ANY).text(a.label);
			name.onChange(() -> a.label = name.text());
			f.put(name, nameX, top, NAME_W, FIELD_H);
			final TextField command = new TextField("/msg {player} hi", PlayerActions.MAX_COMMAND, TextField.ANY).text(a.command); // i18n-ignore
			command.onChange(() -> a.command = command.text());
			f.put(command, commandX, top, commandW, FIELD_H);
			f.put(new Button("×", () -> {
				list.remove(a);
				ArcticClient.saveConfig();
				host.rebuild();
			}), f.x + f.w - REMOVE_W, top, REMOVE_W, FIELD_H);
		}
		int top = f.row(FIELD_H + GAP);
		f.put(new Button(Lang.t("mods.add_an_action"), () -> {
			list.add(new PlayerAction());
			ArcticClient.saveConfig();
			host.rebuild();
		}).primary().enabled(list.size() < PlayerActions.MAX), f.x, top, ADD_W, FIELD_H);
		f.put(new Button(Lang.t("mods.restore_the_examples"), () -> {
			list.clear();
			list.addAll(PlayerActions.defaults());
			ArcticClient.saveConfig();
			host.rebuild();
		}).confirm(Lang.t("mods.sure")), f.x + ADD_W + GAP, top, RESET_W, FIELD_H);
		if (list.size() >= PlayerActions.MAX) {
			f.note(Lang.t("mods.the_wheel_holds_of_your_own", PlayerActions.MAX));
		}

		f.section(Lang.t("mods.always_on_the_wheel"));
		f.note(Lang.t("mods.copy_name_and_mute_chat_which_fills_the"));
		f.note(Lang.t("mods.add_friend_or_remove_friend_shows_when_you"));
	}

	private static void move(Host host, List<PlayerAction> list, int index, int by) {
		if (PlayerActions.move(list, index, by)) {
			ArcticClient.saveConfig();
			host.rebuild();
		}
	}
}
