package com.arcticlauncher.client.menu;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.account.AccountSwitcher;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Button;
import com.arcticlauncher.client.ui.TextField;
import java.util.List;

/**
 * Accounts as a screen of its own (the sidebar's Accounts button): the launcher's accounts with
 * their heads, the one playing, switching, removing (asks first) and adding. No token ever
 * reaches this page: the launcher only sends names, ids and heads.
 */
final class AccountPage implements MenuTab {
	private static final int ROW = 26;
	private static final int ROW_GAP = 3;
	private static final int REMOVE_W = 58;
	private static final int ADD_W = 200;
	private static final int FIELD_H = 18;
	private static final int GAP = 6;
	private static final int HEAD = 16;
	private static final int MAX_NAME = 16;
	/** What a Minecraft name may hold. */
	private static final TextField.Filter NAME_CHARS = new TextField.Filter() {
		@Override
		public boolean accepts(int c) {
			return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
		}
	};
	/** Room kept under the list: the pager, Add account, the offline row and two note lines. */
	private static final int FOOTER = ROW + 4 * (ROW + ROW_GAP) + 20;

	private int x;
	private int w;
	private int notesY;
	private int pagerY;
	private String pagerLabel;
	private boolean addOfflineAllowed;
	private boolean refreshingSession;
	/** Which screenful of accounts shows (the list pages when it doesn't fit). */
	private int accountPage;

	/** One account: the switch button, drawn with the head and the name on it. */
	private static final class Row extends Button {
		private final AccountSwitcher.Entry entry;
		private final String head;
		private final boolean playing;

		Row(AccountSwitcher.Entry entry, String head, boolean playing, Runnable switchTo) {
			super("", switchTo);
			this.entry = entry;
			this.head = head;
			this.playing = playing;
		}

		@Override
		protected void draw(Gfx g, Style s, int mx, int my, float dt) {
			super.draw(g, s, mx, my, dt);
			if (playing) {
				Draw.outline(g, x, y, x + w, y + h, 1, s.accent);
			}
			int hy = y + (h - HEAD) / 2;
			if (head != null) {
				g.texture(head, x + 5, hy, HEAD, HEAD, 0, 0, 8, 8, 8, 8);
			} else {
				g.fill(x + 5, hy, x + 5 + HEAD, hy + HEAD, s.border);
				String initial = entry.name.isEmpty() ? "?" : entry.name.substring(0, 1).toUpperCase(); // i18n-ignore
				g.text(initial, x + 5 + (HEAD - g.textWidth(initial)) / 2, hy + 4, s.text, false);
			}
			if (armed()) {
				return;
			}
			String kind = entry.microsoft ? Lang.t("accounts.microsoft") : Lang.t("accounts.offline");
			int tx = x + 5 + HEAD + 6;
			boolean twoLines = h >= 22;
			g.text(Draw.fit(g, entry.name, w - (tx - x) - 6), tx, y + (twoLines ? 5 : (h - 8) / 2), enabled || playing ? s.text : s.muted, false);
			if (twoLines) {
				String line = playing ? Lang.t("accounts.playing_now") : kind;
				g.text(Draw.fit(g, line, w - (tx - x) - 6), tx, y + 15, playing ? s.accent : s.muted, false);
			}
		}
	}

	@Override
	public String title() {
		return Lang.t("mods.accounts");
	}

	@Override
	public String hint() {
		return Lang.t("accounts.hint");
	}

	@Override
	public void build(final Host host, int x, int top, int w, int bottom) {
		this.x = x;
		this.w = w;
		final AccountSwitcher switcher = ArcticClient.accounts();
		notesY = top;
		pagerLabel = null;
		if (switcher == null || !switcher.available()) {
			return;
		}
		// Fresh every time the page opens (an account may have been added).
		switcher.refresh();
		String current = ArcticClient.platform().playerName();
		boolean inWorld = ArcticClient.platform().inWorld();
		int y = top;
		List<AccountSwitcher.Entry> all = switcher.accounts();
		addOfflineAllowed = switcher.canAddOffline();
		int footer = addOfflineAllowed ? FOOTER : FOOTER - ROW - FIELD_H - ROW_GAP;
		int perPage = Math.max(1, (bottom - top - footer) / (ROW + ROW_GAP));
		int pages = Math.max(1, (all.size() + perPage - 1) / perPage);
		accountPage = Math.max(0, Math.min(accountPage, pages - 1));
		for (int i = accountPage * perPage; i < Math.min(all.size(), (accountPage + 1) * perPage); i++) {
			final AccountSwitcher.Entry entry = all.get(i);
			boolean isCurrent = isPlaying(entry, current);
			Row row = new Row(entry, switcher.headKey(entry), isCurrent, new Runnable() {
				@Override
				public void run() {
					switcher.switchTo(entry);
				}
			});
			if (inWorld && !isCurrent) {
				// Switching means leaving; ask once, then rejoin as the new account.
				row.confirm(Lang.t("social.click_again_leave_switch_and_rejoin"));
			}
			row.enabled = !isCurrent && !switcher.busy();
			host.add(row).bounds(x, y, w - REMOVE_W - GAP, ROW);
			Button remove = new Button(Lang.t("accounts.remove"), new Runnable() {
				@Override
				public void run() {
					switcher.remove(entry);
				}
			}).confirm(Lang.t("accounts.remove_sure"));
			remove.enabled = !isCurrent && !switcher.busy();
			host.add(remove).bounds(x + w - REMOVE_W, y, REMOVE_W, ROW);
			y += ROW + ROW_GAP;
		}
		if (pages > 1) {
			final int last = pages - 1;
			Button prev = new Button("<", new Runnable() {
				@Override
				public void run() {
					accountPage = Math.max(0, accountPage - 1);
					host.rebuild();
				}
			});
			prev.enabled = accountPage > 0;
			Button next = new Button(">", new Runnable() {
				@Override
				public void run() {
					accountPage = Math.min(last, accountPage + 1);
					host.rebuild();
				}
			});
			next.enabled = accountPage < last;
			host.add(prev).bounds(x, y, 40, ROW - 6);
			host.add(next).bounds(x + w - 40, y, 40, ROW - 6);
			pagerLabel = Lang.t("social.accounts", accountPage + 1, pages);
			pagerY = y + 5;
			y += ROW;
		}
		Button add = new Button(switcher.signingIn() ? Lang.t("social.signing_in") : Lang.t("social.add_account"), new Runnable() {
			@Override
			public void run() {
				switcher.addAccount();
			}
		}).primary();
		add.enabled = !switcher.signingIn();
		int addW = Math.min(w, ADD_W);
		host.add(add).bounds(x, y, addW, FIELD_H + 2);
		if (!switcher.offlineSession() && w - addW - GAP >= 96) {
			Button fix = new Button(refreshingSession ? Lang.t("servers.refreshing_session") : Lang.t("accounts.refresh_session"), new Runnable() {
				@Override
				public void run() {
					if (refreshingSession) return;
					refreshingSession = true;
					host.rebuild();
					switcher.renewSession(ok -> {
						refreshingSession = false;
						com.arcticlauncher.client.notice.Notices.post(
								Lang.t("mods.accounts"),
								ok ? Lang.t("accounts.session_refreshed") : Lang.t("servers.invalid_session_refresh_failed"));
						host.rebuild();
					});
				}
			});
			fix.enabled = !refreshingSession && !switcher.busy();
			host.add(fix).bounds(x + addW + GAP, y, Math.min(w - addW - GAP, 130), FIELD_H + 2);
		}
		y += ROW;
		if (addOfflineAllowed) {
			// An offline account: just a name (the launcher keeps it).
			final TextField offline = new TextField(Lang.t("social.offline_name"), MAX_NAME, NAME_CHARS);
			Runnable addOffline = new Runnable() {
				@Override
				public void run() {
					String name = offline.text().trim();
					if (!name.isEmpty()) {
						switcher.addOffline(name);
						offline.text("");
						host.rebuild();
					}
				}
			};
			offline.onEnter(addOffline);
			host.add(offline).bounds(x, y, Math.min(w, ADD_W), FIELD_H);
			y += FIELD_H + ROW_GAP;
			host.add(new Button(Lang.t("social.add_offline"), addOffline)).bounds(x, y, Math.min(w, ADD_W), FIELD_H + 2);
			y += ROW;
		}
		notesY = y + 2;
	}

	@Override
	public void draw(Gfx g, Style s, int mx, int my) {
		AccountSwitcher switcher = ArcticClient.accounts();
		if (pagerLabel != null) {
			g.text(pagerLabel, x + (w - g.textWidth(pagerLabel)) / 2, pagerY, s.muted, false);
		}
		int y = notesY;
		if (switcher == null || !switcher.available()) {
			g.text(Draw.fit(g, Lang.t("social.start_the_game_from_arctic_launcher_and_keep"), w, x, y), x, y, s.muted, false);
			g.text(Draw.fit(g, Lang.t("social.or_in_the_tray_to_switch_accounts_here"), w, x, y + 11), x, y + 11, s.muted, false);
			return;
		}
		String status = switcher.status();
		if (!status.isEmpty()) {
			g.text(Draw.fit(g, status, w, x, y), x, y, s.accent, false);
			y += 12;
		}
		if (ArcticClient.platform().inWorld()) {
			g.text(Draw.fit(g, Lang.t("social.leave_the_world_to_switch_accounts"), w, x, y), x, y, s.muted, false);
		}
	}

	@Override
	public void tick(Host host) {
		AccountSwitcher switcher = ArcticClient.accounts();
		if (switcher != null && switcher.available()) {
			switcher.refresh();
			if (addOfflineAllowed != switcher.canAddOffline()) {
				host.rebuild();
			}
		}
	}

	@Override
	public String state() {
		AccountSwitcher s = ArcticClient.accounts();
		if (s == null) {
			return "";
		}
		StringBuilder b = new StringBuilder().append(s.busy()).append('/').append(s.signingIn()).append('/')
				.append(ArcticClient.platform().playerName());
		for (AccountSwitcher.Entry e : s.accounts()) {
			b.append('/').append(e.id).append(s.headKey(e) != null ? "+" : "-");
		}
		return b.toString();
	}

	/**
	 * The account the game runs as: the name matches and so does the kind (an offline account is the
	 * one whose id is the name-derived one, so an offline and a Microsoft account of the same name
	 * aren't both "playing").
	 */
	private static boolean isPlaying(AccountSwitcher.Entry entry, String current) {
		if (!entry.name.equalsIgnoreCase(current)) {
			return false;
		}
		java.util.UUID id = ArcticClient.platform().playerId();
		if (id == null) {
			return true;
		}
		java.util.UUID offline = java.util.UUID.nameUUIDFromBytes(
				("OfflinePlayer:" + entry.name).getBytes(java.nio.charset.StandardCharsets.UTF_8)); // i18n-ignore
		return id.equals(offline) != entry.microsoft;
	}
}
