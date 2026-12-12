package com.arcticlauncher.client.menu;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.PlayerActions;
import com.arcticlauncher.client.feature.PlayerActions.Entry;
import com.arcticlauncher.client.feature.PlayerActions.Kind;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.notice.Notices;
import com.arcticlauncher.client.social.Social;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Page;
import java.util.List;

/**
 * Hold the player menu key while aiming at a player, point at an action, and release to select it.
 * Release in the center or press Escape to cancel.
 */
public final class PlayerMenu extends Page {
	private static final int RADIUS = 92;
	private static final int INNER = 44;
	private static final int ITEM_R = 22;
	private static final int DANGER = 0xFFF87171;
	private static final long CONFIRM_NS = 3_000_000_000L;
	/** The name in the middle is drawn no smaller than this to fit. */
	private static final float MIN_NAME_SCALE = 0.7f;
	/** Removing a friend takes two selections of that friend's entry. */
	private static String removeFriendId;
	private static long removeArmedUntil;

	private final String player;
	private final String key;
	private final String friendId;
	/** Keep each action in the same sector for the whole gesture. */
	private final List<Entry> entries;
	private final Selection selection = new Selection();

	private PlayerMenu(String player, String key) {
		this.player = player;
		this.key = key;
		Social social = ArcticClient.social();
		Social.Friend friend = social == null ? null : social.friendNamed(player);
		friendId = friend == null ? null : friend.id;
		char first = player.charAt(0);
		boolean canFriend = socialAvailable(social) && (friend != null || (first != '.' && first != '*'));
		entries = PlayerActions.entries(ArcticClient.config(), player, canFriend, friend != null);
	}

	/**
	 * Open the menu for the player under the crosshair. False (and nothing opens, so the key keeps
	 * whatever else it does, like pick block) when you aren't looking at one.
	 */
	public static boolean open(Platform platform, String key) {
		Object[] aimed = platform.aimedPlayer();
		if (aimed == null || aimed.length < 2 || !(aimed[1] instanceof String) || !PlayerActions.validName((String) aimed[1])) {
			return false;
		}
		platform.openPage(new PlayerMenu((String) aimed[1], key));
		return true;
	}

	@Override
	public boolean pausesGame() {
		return false;
	}

	@Override
	public boolean dimWorld() {
		return false;
	}

	@Override
	protected void build() {}

	private static boolean socialAvailable(Social social) {
		return social != null && social.signedIn() && social.available();
	}

	/** The entry the mouse points at, or -1. */
	static int pointed(double mx, double my, int width, int height, int count) {
		double dx = mx - width / 2.0;
		double dy = my - height / 2.0;
		if (count <= 0 || mx < 0 || Math.hypot(dx, dy) < INNER) {
			return -1;
		}
		double step = 2 * Math.PI / count;
		int i = (int) Math.round((Math.atan2(dy, dx) + Math.PI / 2) / step);
		return ((i % count) + count) % count;
	}

	static final class Selection {
		private boolean active = true;
		private boolean shown;

		int highlight(double mx, double my, int width, int height, int count) {
			shown = true;
			return active ? pointed(mx, my, width, height, count) : -1;
		}

		int release(double mx, double my, int width, int height, int count) {
			// A tap that ends before the first frame cannot choose an action.
			int index = active && shown ? pointed(mx, my, width, height, count) : -1;
			cancel();
			return index;
		}

		void cancel() {
			active = false;
		}
	}

	private boolean removeArmed() {
		return friendId != null && friendId.equals(removeFriendId) && removeArmedUntil - System.nanoTime() > 0;
	}

	/** A built-in entry's name on the wheel. */
	private String title(Entry e, boolean armed) {
		switch (e.kind) {
			case ADD_FRIEND:
				return Lang.t("mods.add_friend");
			case REMOVE_FRIEND:
				return armed ? Lang.t("mods.sure") : Lang.t("mods.remove_friend");
			case COPY_NAME:
				return Lang.t("mods.copy_name");
			case MUTE:
				return Lang.t("mods.mute_chat");
			case UNMUTE:
				return Lang.t("mods.unmute_chat");
			default:
				return e.label;
		}
	}

	/** What releasing on the entry does, in a line above the wheel. */
	private String detail(Entry e, boolean armed) {
		switch (e.kind) {
			case ADD_FRIEND:
				return Lang.t("mods.send_an_arctic_friend_request");
			case REMOVE_FRIEND:
				return armed ? Lang.t("mods.release_to_remove_friend") : Lang.t("mods.remove_them_from_your_arctic_friends");
			case COPY_NAME:
				return Lang.t("mods.copy_their_name_to_the_clipboard");
			case MUTE:
				return Lang.t("mods.hide_their_chat_lines");
			case UNMUTE:
				return Lang.t("mods.show_their_chat_lines_again");
			default:
				return Lang.t("mods.sends", e.line);
		}
	}

	@Override
	protected void drawBehind(Gfx g, Style s, int mx, int my) {
		int cx = width / 2;
		int cy = height / 2;
		Draw.disc(g, cx, cy, RADIUS + ITEM_R + 6, Draw.alpha(s.panel, 0.85f));
		int hovered = selection.highlight(mx, my, width, height, entries.size());
		boolean armed = removeArmed();
		for (int i = 0; i < entries.size(); i++) {
			double a = i * 2 * Math.PI / entries.size() - Math.PI / 2;
			int ex = cx + (int) Math.round(Math.cos(a) * RADIUS);
			int ey = cy + (int) Math.round(Math.sin(a) * RADIUS);
			boolean on = i == hovered;
			Entry e = entries.get(i);
			int highlight = e.kind == Kind.REMOVE_FRIEND && armed ? DANGER : s.accent;
			Draw.disc(g, ex, ey, ITEM_R, on ? highlight : s.button);
			EmoteWheel.label(g, title(e, armed), ex, ey, on ? s.onAccent : s.text);
		}
		// Who it is about.
		Draw.disc(g, cx, cy, INNER - 4, Draw.alpha(s.button, 0.6f));
		int max = (INNER - 8) * 2;
		int nameWidth = g.textWidth(player);
		float scale = nameWidth <= max ? 1f : Math.max(MIN_NAME_SCALE, max / (float) nameWidth);
		Draw.big(g, player, Math.round(cx - nameWidth * scale / 2f), Math.round(cy - 9 * scale), scale, s.text);
		String hint = hovered >= 0 ? title(entries.get(hovered), armed) : Lang.t("mods.pick_an_action");
		Draw.centered(g, Draw.fit(g, hint, max), cx, cy + 4, s.muted, false);
		// Above the wheel: below it would cover the hotbar.
		String info = hovered >= 0 ? detail(entries.get(hovered), armed) : Lang.t("mods.move_and_release_to_select");
		Draw.centered(g, Draw.fit(g, info, Math.max(40, width - 16)), cx, Math.max(6, cy - RADIUS - ITEM_R - 22), s.text, true);
	}

	private void choose(Entry e) {
		Platform platform = ArcticClient.platform();
		ClientConfig c = ArcticClient.config();
		Social social = ArcticClient.social();
		switch (e.kind) {
			case ADD_FRIEND:
				if (socialAvailable(social) && social.friendNamed(player) == null) {
					social.request(player);
				}
				break;
			case REMOVE_FRIEND: {
				Social.Friend friend = socialAvailable(social) ? social.friendNamed(player) : null;
				if (friend == null || !friend.id.equals(friendId)) {
					break;
				}
				if (removeArmed()) {
					removeFriendId = null;
					social.unfriend(friend);
				} else {
					removeFriendId = friendId;
					removeArmedUntil = System.nanoTime() + CONFIRM_NS;
					Notices.post(Lang.t("mods.remove_friend"), Lang.t("mods.select_remove_friend_again"));
				}
				break;
			}
			case COPY_NAME:
				platform.setClipboard(player);
				Notices.post(Lang.t("common.copied"), player);
				break;
			case MUTE:
				c.chatMuted = PlayerActions.mute(c.chatMuted, player);
				ArcticClient.saveConfig();
				Notices.post(Lang.t("mods.muted", player), Lang.t("mods.their_chat_lines_are_hidden_unmute_them_from"));
				break;
			case UNMUTE:
				c.chatMuted = PlayerActions.unmute(c.chatMuted, player);
				ArcticClient.saveConfig();
				Notices.post(Lang.t("mods.unmuted", player), "");
				break;
			default:
				PlayerActions.send(platform, e.line);
				break;
		}
	}

	private void release(double mx, double my) {
		if (!selection.active) {
			return;
		}
		Platform platform = ArcticClient.platform();
		int index = platform.inWorld() && platform.windowFocused() && !platform.isKeyDown("key.keyboard.escape")
				? selection.release(mx, my, width, height, entries.size()) : -1;
		close();
		if (index >= 0) {
			choose(entries.get(index));
		}
	}

	@Override
	public void tick() {
		Platform platform = ArcticClient.platform();
		if (!platform.inWorld() || !platform.windowFocused()) {
			close();
			return;
		}
		if (!platform.isKeyDown(key)) {
			// Keyboard bindings and screens that did not receive a mouse release event.
			double[] cursor = platform.cursor();
			if (cursor == null || cursor[2] <= 0 || cursor[3] <= 0) {
				close();
			} else {
				release(cursor[0] * width / cursor[2], cursor[1] * height / cursor[3]);
			}
		}
	}

	@Override
	public boolean mouseReleased(double mx, double my, int button) {
		// Some adapters report -1 for middle and side buttons. They still track the binding's held state.
		boolean released = button >= 0 ? key.equals(Keys.mouseName(button))
				: key.startsWith("key.mouse.") && !ArcticClient.platform().isKeyDown(key);
		if (!released) {
			return false;
		}
		release(mx, my);
		return true;
	}

	@Override
	public void close() {
		selection.cancel();
		super.close();
	}

	@Override
	public void removed() {
		selection.cancel();
		super.removed();
	}

	@Override
	protected boolean menuKey() {
		close();
		return true;
	}
}
