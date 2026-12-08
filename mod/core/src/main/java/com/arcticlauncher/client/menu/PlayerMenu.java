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
 * The player menu (middle click by default, while the crosshair is on another player): things to
 * do with them around a circle, their name in the middle. Click one, or press the key again (or
 * Escape) to close. It looks and opens like the emote wheel.
 */
public final class PlayerMenu extends Page {
	private static final int RADIUS = 92;
	private static final int INNER = 44;
	private static final int ITEM_R = 22;
	private static final int DANGER = 0xFFF87171;
	private static final long CONFIRM_NS = 3_000_000_000L;
	/** The name in the middle is drawn no smaller than this to fit. */
	private static final float MIN_NAME_SCALE = 0.7f;

	private final String player;
	/** The key must be let go before pressing it again closes the wheel. */
	private boolean keyWasDown = true;
	/** "Remove friend" was clicked once: a second click before this removes them. */
	private long removeArmedUntil;

	public PlayerMenu(String player) {
		this.player = player;
	}

	/**
	 * Open the menu for the player under the crosshair. False (and nothing opens, so the key keeps
	 * whatever else it does, like pick block) when you aren't looking at one.
	 */
	public static boolean open(Platform platform) {
		Object[] aimed = platform.aimedPlayer();
		if (aimed == null || aimed.length < 2 || !(aimed[1] instanceof String) || !PlayerActions.validName((String) aimed[1])) {
			return false;
		}
		platform.openPage(new PlayerMenu((String) aimed[1]));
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

	/**
	 * The friend entry shows only when it can work: signed in to Arctic with its server answering,
	 * and a name the server can look up (a Bedrock bridge's "." names it can't) or a friend already.
	 */
	private boolean canFriend() {
		Social social = ArcticClient.social();
		if (social == null || !social.signedIn() || !social.available()) {
			return false;
		}
		char first = player.charAt(0);
		return isFriend() || (first != '.' && first != '*');
	}

	private boolean isFriend() {
		Social social = ArcticClient.social();
		return social != null && social.friendNamed(player) != null;
	}

	private List<Entry> entries() {
		return PlayerActions.entries(ArcticClient.config(), player, canFriend(), isFriend());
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

	private boolean removeArmed() {
		return System.nanoTime() < removeArmedUntil;
	}

	/** A built-in entry's name on the wheel. */
	private String title(Entry e) {
		switch (e.kind) {
			case ADD_FRIEND:
				return Lang.t("mods.add_friend");
			case REMOVE_FRIEND:
				return removeArmed() ? Lang.t("mods.sure") : Lang.t("mods.remove_friend");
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

	/** What a click on the entry does, in a line above the wheel. */
	private String detail(Entry e) {
		switch (e.kind) {
			case ADD_FRIEND:
				return Lang.t("mods.send_an_arctic_friend_request");
			case REMOVE_FRIEND:
				return removeArmed() ? Lang.t("mods.click_again_to_remove_them") : Lang.t("mods.remove_them_from_your_arctic_friends");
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
		List<Entry> entries = entries();
		Draw.disc(g, cx, cy, RADIUS + ITEM_R + 6, Draw.alpha(s.panel, 0.85f));
		int hovered = pointed(mx, my, width, height, entries.size());
		for (int i = 0; i < entries.size(); i++) {
			double a = i * 2 * Math.PI / entries.size() - Math.PI / 2;
			int ex = cx + (int) Math.round(Math.cos(a) * RADIUS);
			int ey = cy + (int) Math.round(Math.sin(a) * RADIUS);
			boolean on = i == hovered;
			Entry e = entries.get(i);
			boolean danger = e.kind == Kind.REMOVE_FRIEND && removeArmed();
			Draw.disc(g, ex, ey, ITEM_R, danger ? DANGER : on ? s.accent : s.button);
			EmoteWheel.label(g, title(e), ex, ey, on || danger ? s.onAccent : s.text);
		}
		// Who it is about.
		Draw.disc(g, cx, cy, INNER - 4, Draw.alpha(s.button, 0.6f));
		int max = (INNER - 8) * 2;
		int nameWidth = g.textWidth(player);
		float scale = nameWidth <= max ? 1f : Math.max(MIN_NAME_SCALE, max / (float) nameWidth);
		Draw.big(g, player, Math.round(cx - nameWidth * scale / 2f), Math.round(cy - 9 * scale), scale, s.text);
		String hint = hovered >= 0 ? title(entries.get(hovered)) : Lang.t("mods.pick_an_action");
		Draw.centered(g, Draw.fit(g, hint, max), cx, cy + 4, s.muted, false);
		if (hovered >= 0) {
			// Above the wheel: below it would cover the hotbar.
			String detail = Draw.fit(g, detail(entries.get(hovered)), Math.max(40, width - 16));
			Draw.centered(g, detail, cx, Math.max(6, cy - RADIUS - ITEM_R - 22), s.text, true);
		}
	}

	/** Do what the entry at the mouse says (once), and close. */
	private void choose(double mx, double my) {
		List<Entry> entries = entries();
		int i = pointed(mx, my, width, height, entries.size());
		if (i < 0) {
			close();
			return;
		}
		Entry e = entries.get(i);
		Platform platform = ArcticClient.platform();
		ClientConfig c = ArcticClient.config();
		Social social = ArcticClient.social();
		switch (e.kind) {
			case ADD_FRIEND:
				social.request(player);
				break;
			case REMOVE_FRIEND: {
				if (!removeArmed()) {
					removeArmedUntil = System.nanoTime() + CONFIRM_NS;
					return;
				}
				Social.Friend friend = social.friendNamed(player);
				if (friend != null) {
					social.unfriend(friend);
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
		close();
	}

	@Override
	public void tick() {
		Platform platform = ArcticClient.platform();
		if (!platform.inWorld()) {
			close();
			return;
		}
		boolean down = platform.isKeyDown(ArcticClient.config().playerMenuKey);
		if (down && !keyWasDown) {
			close();
		}
		keyWasDown = down;
	}

	@Override
	public boolean mouseClicked(double mx, double my, int button) {
		if (button != Keys.MOUSE_LEFT) {
			return false;
		}
		choose(mx, my);
		return true;
	}

	@Override
	protected boolean menuKey() {
		close();
		return true;
	}
}
