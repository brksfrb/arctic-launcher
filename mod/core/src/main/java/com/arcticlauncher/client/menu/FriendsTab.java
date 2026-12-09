package com.arcticlauncher.client.menu;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.social.FriendHeads;
import com.arcticlauncher.client.social.Social;
import com.arcticlauncher.client.style.Skin;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.together.Duel;
import com.arcticlauncher.client.ui.Button;
import com.arcticlauncher.client.ui.Hints;
import com.arcticlauncher.client.ui.KeyButton;
import com.arcticlauncher.client.ui.Popup;
import com.arcticlauncher.client.ui.Scroll;
import com.arcticlauncher.client.ui.TextField;
import com.arcticlauncher.client.ui.Widget;
import com.arcticlauncher.client.voice.VoiceLink;
import com.google.gson.JsonObject;

/**
 * The Friends page: a toolbar (voice, duels), Online / All / Requests with a
 * search, friends as cards (face, name, where they are, what you can do with
 * them), an "Add friend" box, and a chat with one friend.
 */
final class FriendsTab {
	static final int VIEW_ONLINE = 0;
	static final int VIEW_ALL = 1;
	static final int VIEW_REQUESTS = 2;

	private static final int BTN_H = 16;
	private static final int BAR = 20;
	private static final int CARD = 30;
	private static final int CARD_GAP = 3;
	private static final int HEADER = 14;
	private static final int HEAD = 20;
	private static final int FIELD_H = 16;
	private static final int INVITE_H = 22;
	private static final int DOT = 3;
	private static final int THUMB_W = 96;
	private static final int LINE = 10;
	private static final int MORE_W = 18;
	private static final int CHAT_W = 44;
	private static final int DUEL_W = 38;
	private static final int INVITE_W = 46;
	private static final int JOIN_W = 38;
	private static final int ACT_GAP = 3;
	private static final int POPUP_W = 110;
	/** Room a friend's name keeps; with less, Invite and Duel move into the "..." menu. */
	private static final int NAME_MIN = 64;
	/** The line under the Add friend box, when there's something to say. */
	private static final int NOTE_H = 11;
	/** The Arctic menu's card fill (the Mods grid's). */
	private static final int D4_CARD = 0xA8121C2B;

	private static final int IN_GAME = 0xFF4ADE80;
	private static final int OFFLINE = 0xFF64748B;
	private static final int OK = 0xFF86EFAC;
	private static final int ERROR = 0xFFF87171;
	private static final int UNREAD = 0xFFEF4444;
	private static final long NOTICE_MS = 8000;
	/** Faces drawn for people without a skin: a calm colour picked by their name. */
	private static final int[] AVATAR = {0xFF3B82F6, 0xFF8B5CF6, 0xFF14B8A6, 0xFFF59E0B, 0xFFEC4899, 0xFF22C55E, 0xFF6366F1, 0xFF0EA5E9};

	/** Kept while the game runs. */
	private static int view = VIEW_ONLINE;
	private static boolean viewChosen;
	private static String query = "";
	/** The friend whose chat is open (null = the list). */
	private static String chatWith;
	private static String chatName = "";
	private static String chatHead;
	/** The voice players list is open instead of friends. */
	private static boolean voiceOpen;
	/** The kit the next duel uses (index into {@link Duel#KITS}). */
	private static int kit;
	/** An open menu: a friend's "..." (their id) or the kit picker. */
	private static String moreFor;
	private static boolean kitOpen;
	/** The Add friend box's answer, and when. */
	private static String notice;
	private static boolean noticeOk;
	private static long noticeAt;
	private static volatile boolean adding;

	/** For the self-test: "online", "all", "requests", "kit" (the kit picker open), "more" (a friend's menu open), "chat", "chatlog" (a chat with messages). */
	static void demo(String v) {
		viewChosen = true;
		view = "requests".equals(v) ? VIEW_REQUESTS : "online".equals(v) ? VIEW_ONLINE : VIEW_ALL;
		kitOpen = "kit".equals(v);
		moreFor = "more".equals(v) ? "p1" : null;
		if ("search".equals(v)) {
			query = "zzz";
		}
		demoAdd = "add".equals(v) ? "Herobrine" : null;
		if ("chat".equals(v) || "chatlog".equals(v)) {
			chatWith = "p1";
			chatName = "Notch"; // i18n-ignore: self-test data
			chatHead = "069a79f444e94726a5befca90e38aaf5";
		} else {
			chatWith = null;
		}
	}

	private static String demoAdd;

	private final TextField search = new TextField(Lang.t("social.search_friends"), 32, TextField.ANY);
	private final TextField add = new TextField(Lang.t("social.add_friend_hint"), 16, TextField.ANY);
	private TextField message;
	/** Whose chat {@link #message} was made for (it keeps what's typed across rebuilds). */
	private String messageFor;

	/** What the list shows, laid out by {@link #build} and drawn by {@link #draw}. */
	private static final class Row {
		static final int FRIEND = 0;
		static final int INCOMING = 1;
		static final int OUTGOING = 2;
		static final int SECTION = 3;
		static final int EMPTY = 4;

		final int kind;
		final int y;
		final int h;
		final Social.Friend friend;
		final Social.Person person;
		final String text;
		final String sub;

		Row(int kind, int y, int h, Social.Friend friend, Social.Person person, String text, String sub) {
			this.kind = kind;
			this.y = y;
			this.h = h;
			this.friend = friend;
			this.person = person;
			this.text = text;
			this.sub = sub;
		}
	}

	private final List<Row> rows = new ArrayList<Row>();
	private final List<int[]> inviteRows = new ArrayList<int[]>();
	private Scroll list;
	private int listTop;
	private int listBottom;
	private int bottom;
	private int toolbarY = -1;
	private int toolbarH;
	private int voiceTextX = -1;
	private int voiceTextW;
	private int duelTextX = -1;
	private int duelTextY;
	private int duelTextW;
	private int actionsW;
	/** Narrow page: a row shows Chat and "..." only. */
	private boolean compact;
	/** Where the notice line is drawn (-1: none). */
	private int noteY = -1;

	FriendsTab() {
		search.text(query);
		search.onChange(() -> {
			query = search.text();
			rebuildLater = true;
		});
		add.onEnter(this::sendRequest);
		// A problem stays until the name is changed; good news fades on its own.
		add.onChange(() -> {
			if (!noticeOk) {
				notice = null;
			}
		});
		Social social = ArcticClient.social();
		if (social != null) {
			social.refresh();
		}
		if (demoAdd != null) {
			add.text(demoAdd);
			demoAdd = null;
			sendRequest();
		}
	}

	private volatile boolean rebuildLater;
	/** Answer to an add-friend request, stored by the Social worker thread and applied on the render thread. */
	private static volatile AddResult pendingAdd;

	private static final class AddResult {
		final boolean ok;
		final boolean friends;
		final String text;

		AddResult(boolean ok, boolean friends, String text) {
			this.ok = ok;
			this.friends = friends;
			this.text = text;
		}
	}
	private Host host;

	void build(final Host host, int x, int top, int w, int bottomY) {
		this.host = host;
		final Social social = ArcticClient.social();
		noteY = -1;
		bottom = bottomY;
		if (social != null && social.available() && noticeText(social) != null) {
			// The answer to "Add friend" (or the server's status) gets a line of its own at the bottom.
			noteY = bottomY - 8;
			bottom = bottomY - NOTE_H;
		}
		if (chatWith == null) {
			resetViewer();
		}
		rows.clear();
		inviteRows.clear();
		list = null;
		toolbarY = -1;
		voiceTextX = -1;
		duelTextX = -1;
		if (social == null || !social.available()) {
			return;
		}
		if (chatWith != null) {
			buildChat(host, social, x, top, w);
			return;
		}
		final VoiceLink voice = ArcticClient.voice();
		if (voiceOpen && voice != null && voice.active()) {
			buildVoice(host, voice, x, top, w);
			return;
		}
		voiceOpen = false;
		if (!viewChosen) {
			// Open on Online when someone is, otherwise on everyone (or the requests waiting).
			viewChosen = true;
			view = online(social.friends()) > 0 ? VIEW_ONLINE : !social.incoming().isEmpty() ? VIEW_REQUESTS : VIEW_ALL;
		}
		int y = buildToolbar(host, voice, x, top, w);
		y = buildTabs(host, social, x, y, w);
		y = buildInvites(host, social, x, y, w);
		listTop = y;
		listBottom = bottom - FIELD_H - 6;
		// Cards span the page like the Mods grid's; the scroll bar sits in the panel's margin.
		list = host.scroll(x, listTop, x + w, listBottom);
		int cardW = w;
		if (view == VIEW_REQUESTS) {
			buildRequests(host, social, x, cardW);
		} else {
			buildFriends(host, social, x, cardW);
		}
		list.settle();
		host.add(add).bounds(x, bottom - FIELD_H, w - 82, FIELD_H);
		host.add(new Button(adding ? Lang.t("social.adding") : Lang.t("social.add_friend"), this::sendRequest).primary().enabled(!adding))
				.bounds(x + w - 78, bottom - FIELD_H, 78, FIELD_H);
		buildPopups(host, social, x, top, w);
	}

	// ---- Toolbar: voice and duels ---------------------------------------------

	private int buildToolbar(final Host host, VoiceLink voice, int x, int top, int w) {
		final Duel duel = ArcticClient.duel();
		boolean hasVoice = voice != null && voice.available();
		boolean hasDuel = duel != null && duel.available();
		if (!hasVoice && !hasDuel) {
			return top;
		}
		toolbarY = top;
		int by = top + (BAR - BTN_H) / 2;
		int vx = x + 6;
		boolean players = hasVoice && voice.active();
		int duelW = !hasDuel ? 0 : duel.hosting() ? 74 : 74 + 4 + 86;
		// Voice and duels share one line: on a narrow page the voice status shrinks to its dot (the tooltip still says it)
		// and the key button gives up room; only when even that doesn't fit do duels get a line of their own.
		int fixed = 6 + 4 + 4 + (players ? 74 : 0) + duelW + 10;
		boolean tight = hasVoice && hasDuel && fixed + 74 + 104 > w && fixed + 8 + 56 <= w;
		if (hasVoice) {
			voiceTextX = vx;
			voiceTextW = tight ? 8 : 74;
			vx += voiceTextW + 4;
			final com.arcticlauncher.client.config.ClientConfig c = ArcticClient.config();
			KeyButton key = new KeyButton(new KeyButton.Binding() {
				@Override
				public String get() {
					return c.voiceKey;
				}

				@Override
				public void set(String k) {
					c.voiceKey = k;
					ArcticClient.saveConfig();
				}
			}).prefix(Lang.t("social.push_to_talk"));
			int keyW = Math.max(56, Math.min(104, x + w - 4 - vx - (players ? 74 : 0) - (tight ? duelW + 10 : 0)));
			host.add(key).bounds(vx, by, keyW, BTN_H);
			host.listenKeys(key);
			vx += keyW + 4;
			if (players && x + w - 4 - vx >= 40) {
				host.add(new Button(Lang.t("social.voice_players", voice.members().size()), () -> {
					voiceOpen = true;
					host.rebuild();
				})).bounds(vx, by, Math.min(70, x + w - 4 - vx), BTN_H);
				vx += 74;
			}
		}
		toolbarH = BAR;
		if (hasDuel) {
			int dy = by;
			int right = x + w - 4;
			if (hasVoice && right - duelW - 6 < vx) {
				// Narrow screens: duels get a line of their own.
				toolbarH = BAR * 2;
				dy = by + BAR;
			}
			if (duel.hosting()) {
				host.add(new Button(Lang.t("social.new_round"), duel::newRound).primary()).bounds(right - 74, dy, 74, BTN_H);
				duelTextX = toolbarH > BAR ? x + 6 : vx + 4;
				duelTextW = right - 74 - 6 - duelTextX;
			} else {
				host.add(new Button(Lang.t("social.start_a_duel"), () -> duel.start(Duel.KITS[kit][0], null, null)).primary()
						.tip(Lang.t("social.start_a_duel_tip"))).bounds(right - 74, dy, 74, BTN_H);
				host.add(new DropButton(Lang.t("social.kit") + Lang.t(Duel.KITS[kit][1]), kitOpen, () -> {
					kitOpen = !kitOpen;
					moreFor = null;
					host.rebuild();
				}).tip(Lang.t("social.duel_a_friend_a_flat_arena_with_a_kit"))).bounds(right - duelW, dy, 86, BTN_H);
				duelTextX = toolbarH > BAR ? x + 6 : -1;
				duelTextW = right - duelW - 6 - (x + 6);
			}
			duelTextY = dy;
		}
		return top + toolbarH + 6;
	}

	// ---- Tabs and search ------------------------------------------------------

	private int buildTabs(final Host host, Social social, int x, int y, int w) {
		List<Social.Friend> friends = social.friends();
		int requests = social.incoming().size() + social.outgoing().size();
		String[] labels = {
				Lang.t("social.tab_online", online(friends)),
				Lang.t("social.tab_all", friends.size()),
				Lang.t("social.tab_requests", requests),
		};
		int[] widths = {66, 54, 78};
		int tx = x;
		for (int i = 0; i < labels.length; i++) {
			final int v = i;
			Button tab = new Button(labels[i], () -> {
				view = v;
				moreFor = null;
				host.rebuild();
			}).selected(view == i);
			if (i == VIEW_REQUESTS && !social.incoming().isEmpty()) {
				tab.tip(Lang.t("social.requests_waiting", social.incoming().size()));
			}
			host.add(tab).bounds(tx, y, widths[i], BTN_H);
			tx += widths[i] + 3;
		}
		int sw = Math.min(150, x + w - tx - 6);
		if (sw >= 60) {
			host.add(search).bounds(x + w - sw, y, sw, BTN_H);
		}
		return y + BTN_H + 6;
	}

	// ---- Game invites (join a server or a duel) ------------------------------

	private int buildInvites(final Host host, final Social social, int x, int y, int w) {
		final Duel duel = ArcticClient.duel();
		int shown = 0;
		for (final JsonObject inv : social.invites()) {
			// One on a short page, so the list keeps a few rows.
			if (shown++ == (bottom - y < 170 ? 1 : 2)) {
				break;
			}
			final String target = inv.get("target").getAsString();
			final String kind = inv.get("kind").getAsString();
			int by = y + (INVITE_H - BTN_H) / 2;
			if ("server".equals(kind)) {
				host.add(new Button(Lang.t("social.join"), () -> {
					social.dismissInvite(inv.get("id").getAsString());
					join(social, target);
				}).primary()).bounds(x + w - 6 - 22 - 4 - 44, by, 44, BTN_H);
			} else if ("together".equals(kind) && duel != null) {
				host.add(new Button(Lang.t("social.join"), () -> {
					social.dismissInvite(inv.get("id").getAsString());
					duel.join(target);
				}).primary()).bounds(x + w - 6 - 22 - 4 - 44, by, 44, BTN_H);
			}
			host.add(new Button("×", () -> {
				social.dismissInvite(inv.get("id").getAsString());
				host.rebuild();
			}).tip(Lang.t("social.dismiss"))).bounds(x + w - 6 - 22, by, 22, BTN_H);
			inviteRows.add(new int[] {y, social.invites().indexOf(inv)});
			y += INVITE_H + 4;
		}
		return y;
	}

	// ---- Friends --------------------------------------------------------------

	private void buildFriends(final Host host, final Social social, int x, int w) {
		List<Social.Friend> all = Social.sorted(social.friends());
		List<Social.Friend> shown = new ArrayList<Social.Friend>();
		String q = query.trim().toLowerCase(Locale.ROOT);
		for (Social.Friend f : all) {
			if ((view == VIEW_ALL || f.online) && (q.isEmpty() || f.name.toLowerCase(Locale.ROOT).contains(q))) {
				shown.add(f);
			}
		}
		int y = listTop;
		if (shown.isEmpty()) {
			String title;
			String sub;
			if (!social.loaded()) {
				title = Lang.t("social.loading_friends");
				sub = "";
			} else if (!q.isEmpty()) {
				title = Lang.t("social.no_friends_match", query.trim());
				sub = Lang.t("social.no_friends_match_sub");
			} else if (all.isEmpty()) {
				title = Lang.t("social.add_your_first_friend");
				sub = Lang.t("social.add_your_first_friend_sub");
			} else {
				title = Lang.t("social.no_friends_online");
				sub = Lang.t("social.no_friends_online_sub", all.size());
			}
			rows.add(new Row(Row.EMPTY, y, listBottom - listTop - 4, null, null, title, sub));
			if (social.loaded() && q.isEmpty() && !all.isEmpty() && view == VIEW_ONLINE) {
				put(host, new Button(Lang.t("social.show_all_friends"), () -> {
					view = VIEW_ALL;
					host.rebuild();
				}).bounds(x + w / 2 - 50, y + (listBottom - listTop) / 2 + 12, 100, BTN_H));
			}
			return;
		}
		final Duel duel = ArcticClient.duel();
		final String here = ArcticClient.platform().server();
		final boolean onServer = here != null && !"Singleplayer".equals(here);
		boolean duels = duel != null && duel.available() && !duel.hosting();
		actionsW = MORE_W + ACT_GAP + CHAT_W + ACT_GAP + (duels ? DUEL_W + ACT_GAP : 0) + INVITE_W + ACT_GAP + JOIN_W;
		compact = w - (6 + HEAD + 8) - actionsW - 12 < NAME_MIN;
		if (compact) {
			actionsW = MORE_W + ACT_GAP + CHAT_W + ACT_GAP + JOIN_W;
		}
		for (final Social.Friend f : shown) {
			rows.add(new Row(Row.FRIEND, y, CARD, f, null, null, null));
			int by = y + (CARD - BTN_H) / 2;
			int bx = x + w - 6 - MORE_W;
			final Button more = new Button("...", () -> {
				moreFor = f.id.equals(moreFor) ? null : f.id;
				kitOpen = false;
				host.rebuild();
			}).selected(f.id.equals(moreFor)).tip(Lang.t("social.more"));
			put(host, more.bounds(bx, by, MORE_W, BTN_H));
			bx -= ACT_GAP + CHAT_W;
			put(host, new ChatButton(f, () -> openChat(host, social, f.id, f.name, f.uuid)).bounds(bx, by, CHAT_W, BTN_H));
			if (duels && !compact) {
				bx -= ACT_GAP + DUEL_W;
				String why = !f.online ? Lang.t("social.is_offline", f.name)
						: !f.takesInvites ? Lang.t("social.no_invites", f.name) : null;
				put(host, new Button(Lang.t("social.duel"), () -> duel.start(Duel.KITS[kit][0], f.id, f.name))
						.enabled(why == null).tip(why != null ? why : Lang.t("social.duel_tip", f.name, Lang.t(Duel.KITS[kit][1])))
						.bounds(bx, by, DUEL_W, BTN_H));
			}
			if (!compact) {
				bx -= ACT_GAP + INVITE_W;
				String why = !f.online ? Lang.t("social.is_offline", f.name)
						: !f.takesInvites ? Lang.t("social.no_invites", f.name)
						: !onServer ? Lang.t("social.invite_needs_server") : null;
				put(host, new Button(Lang.t("social.invite"), () -> social.invite(f, here))
						.enabled(why == null).tip(why != null ? why : Lang.t("social.invite_tip", f.name, here))
						.bounds(bx, by, INVITE_W, BTN_H));
			}
			bx -= ACT_GAP + JOIN_W;
			final String server = f.joinable();
			if (server != null && !server.equals(here)) {
				put(host, new Button(Lang.t("social.join"), () -> join(social, server)).primary()
						.tip(Lang.t("social.join_tip", server)).bounds(bx, by, JOIN_W, BTN_H));
			}
			y += CARD + CARD_GAP;
		}
		list.extendTo(y);
	}

	private void buildRequests(final Host host, final Social social, int x, int w) {
		String q = query.trim().toLowerCase(Locale.ROOT);
		List<Social.Person> in = filter(social.incoming(), q);
		List<Social.Person> out = filter(social.outgoing(), q);
		int y = listTop;
		if (in.isEmpty() && out.isEmpty()) {
			String title = q.isEmpty() ? Lang.t("social.no_requests") : Lang.t("social.no_friends_match", query.trim());
			rows.add(new Row(Row.EMPTY, y, listBottom - listTop - 4, null, null, title, Lang.t("social.no_requests_sub")));
			return;
		}
		if (!in.isEmpty()) {
			rows.add(new Row(Row.SECTION, y, HEADER, null, null, Lang.t("social.requests_incoming", in.size()), null));
			y += HEADER;
			for (final Social.Person p : in) {
				rows.add(new Row(Row.INCOMING, y, CARD, null, p, null, null));
				int by = y + (CARD - BTN_H) / 2;
				put(host, new Button(Lang.t("social.decline"), () -> {
					social.remove(p.id);
					host.rebuild();
				}).bounds(x + w - 6 - 56, by, 56, BTN_H));
				put(host, new Button(Lang.t("social.accept"), () -> {
					social.accept(p.id);
					note(true, Lang.t("social.now_friends", p.name));
					host.rebuild();
				}).primary().bounds(x + w - 6 - 56 - ACT_GAP - 56, by, 56, BTN_H));
				y += CARD + CARD_GAP;
			}
			y += 4;
		}
		if (!out.isEmpty()) {
			rows.add(new Row(Row.SECTION, y, HEADER, null, null, Lang.t("social.requests_outgoing", out.size()), null));
			y += HEADER;
			for (final Social.Person p : out) {
				rows.add(new Row(Row.OUTGOING, y, CARD, null, p, null, null));
				int by = y + (CARD - BTN_H) / 2;
				put(host, new Button(Lang.t("social.cancel_request"), () -> {
					social.remove(p.id);
					host.rebuild();
				}).bounds(x + w - 6 - 56, by, 56, BTN_H));
				y += CARD + CARD_GAP;
			}
		}
		list.extendTo(y);
	}

	/** A widget in the scrolling list (on the page too, clipped to the list). */
	private <T extends com.arcticlauncher.client.ui.Widget> T put(Host host, T w) {
		host.add(list.add(w));
		return w;
	}

	private static List<Social.Person> filter(List<Social.Person> people, String q) {
		List<Social.Person> out = new ArrayList<Social.Person>();
		for (Social.Person p : people) {
			if (q.isEmpty() || p.name.toLowerCase(Locale.ROOT).contains(q)) {
				out.add(p);
			}
		}
		return out;
	}

	// ---- Menus over the page -----------------------------------------------

	private void buildPopups(final Host host, final Social social, int x, int top, int w) {
		int maxX = x + w + 10;
		int maxY = bottom + 10;
		if (kitOpen) {
			Popup menu = new Popup(() -> {
				kitOpen = false;
				host.rebuild();
			});
			for (int i = 0; i < Duel.KITS.length; i++) {
				final int k = i;
				menu.item(Lang.t(Duel.KITS[i][1]), () -> kit = k, kit == i);
			}
			int py = toolbarY + toolbarH - (toolbarH > BAR ? 2 : 2);
			host.add(menu.place(x + w - 4 - 74 - 4 - 86, py, 86, maxX, maxY));
			return;
		}
		if (moreFor == null || list == null) {
			return;
		}
		for (Row r : rows) {
			if (r.kind != Row.FRIEND || !r.friend.id.equals(moreFor)) {
				continue;
			}
			final Social.Friend f = r.friend;
			int sy = list.shown(r.y);
			if (sy + CARD < listTop || sy > listBottom) {
				moreFor = null;
				return;
			}
			Popup menu = new Popup(() -> {
				moreFor = null;
				host.rebuild();
			});
			menu.item(Lang.t("social.message_friend"), () -> openChat(host, social, f.id, f.name, f.uuid));
			if (compact && f.online && f.takesInvites) {
				// The row had no room for these.
				final String here = ArcticClient.platform().server();
				if (here != null && !"Singleplayer".equals(here)) {
					menu.item(Lang.t("social.invite"), () -> social.invite(f, here));
				}
				final Duel duel = ArcticClient.duel();
				if (duel != null && duel.available() && !duel.hosting()) {
					menu.item(Lang.t("social.duel"), () -> duel.start(Duel.KITS[kit][0], f.id, f.name));
				}
			}
			menu.danger(Lang.t("social.remove_friend"), Lang.t("social.remove_friend_confirm", f.name), () -> {
				social.remove(f.id);
				note(true, Lang.t("social.removed_friend", f.name));
			});
			host.add(menu.place(x + w - 6 - POPUP_W, sy + (CARD + BTN_H) / 2 + 1, POPUP_W, maxX, maxY));
			return;
		}
		moreFor = null;
	}

	// ---- Add friend -------------------------------------------------------------

	private void sendRequest() {
		final Social social = ArcticClient.social();
		final String name = add.text().trim();
		if (social == null || adding) {
			return;
		}
		if (name.isEmpty()) {
			note(false, Lang.t("social.add_type_a_name"));
			return;
		}
		if (!name.matches("[A-Za-z0-9_-]{1,16}")) {
			note(false, Lang.t("social.add_bad_name"));
			return;
		}
		adding = true;
		note(true, Lang.t("social.add_sending", name));
		rebuild();
		social.request(name, (ok, friends, text) -> {
			adding = false;
			pendingAdd = new AddResult(ok, friends, text);
			rebuildLater = true;
		});
	}

	private void applyAddResult() {
		AddResult r = pendingAdd;
		if (r == null) {
			return;
		}
		pendingAdd = null;
		if (r.ok) {
			add.text("");
			note(true, r.friends ? Lang.t("social.now_friends", r.text) : Lang.t("social.request_sent", r.text));
			if (!r.friends) {
				view = VIEW_REQUESTS;
			}
		} else {
			note(false, r.text);
		}
	}

	private static void note(boolean ok, String text) {
		notice = text;
		noticeOk = ok;
		noticeAt = System.currentTimeMillis();
	}

	private void rebuild() {
		if (host != null) {
			host.rebuild();
		}
	}

	/** Called 20 times a second: rebuild after typing a search or an answer from the server. */
	void tick(Host host) {
		if (rebuildLater) {
			rebuildLater = false;
			applyAddResult();
			if (this.host != null) {
				this.host.rebuild();
			}
		}
	}

	// ---- Chat and voice --------------------------------------------------

	private static void openChat(Host host, Social social, String id, String name, String head) {
		resetViewer();
		chatWith = id;
		chatName = name;
		chatHead = head;
		moreFor = null;
		social.openChat(id);
		host.rebuild();
	}

	private void buildChat(final Host host, final Social social, int x, int top, int w) {
		host.add(new Button(Lang.t("social.friends_2"), () -> {
			resetViewer();
			chatWith = null;
			social.openChat(null);
			host.rebuild();
		})).bounds(x, top, 64, BTN_H);
		final java.io.File shot = social.lastScreenshot();
		if (shot != null) {
			host.add(new Button(Lang.t("social.send_last_screenshot"), () -> social.sendScreenshot(chatWith, shot)))
					.bounds(x + w - 120, top, 120, BTN_H);
		}
		int fieldY = bottom - FIELD_H;
		if (message == null || !chatWith.equals(messageFor)) {
			message = new TextField(Lang.t("social.message_2") + chatName, 500, TextField.ANY);
			messageFor = chatWith;
		}
		final Runnable send = () -> {
			String text = message.text().trim();
			if (!text.isEmpty()) {
				social.send(chatWith, text);
				message.text("");
			}
		};
		message.onEnter(send);
		host.add(message).bounds(x, fieldY, w - 50, FIELD_H);
		host.add(new Button(Lang.t("social.send"), send).primary()).bounds(x + w - 46, fieldY, 46, FIELD_H);
		host.add(new Viewer()).bounds(x, top + BTN_H + 6, w, Math.max(0, bottom - FIELD_H - 6 - (top + BTN_H + 6)));
	}

	private void buildVoice(final Host host, final VoiceLink voice, int x, int top, int w) {
		host.add(new Button(Lang.t("social.friends_2"), () -> {
			voiceOpen = false;
			host.rebuild();
		})).bounds(x, top, 64, BTN_H);
		listTop = top + BTN_H + 6;
		listBottom = bottom;
		list = host.scroll(x, listTop, x + w, listBottom);
		List<VoiceLink.Member> members = voice.members();
		int y = listTop;
		for (final VoiceLink.Member m : members) {
			put(host, new Button(m.muted ? Lang.t("social.unmute") : Lang.t("social.mute"), () -> voice.toggleMute(m.uuid))
					.selected(m.muted).bounds(x + w - 56, y + 3, 56, BTN_H));
			y += 22;
		}
		list.extendTo(y);
		list.settle();
	}

	private static void join(Social social, String server) {
		if (!social.join(server)) {
			com.arcticlauncher.client.notice.Notices.post(Lang.t("social.join_from_the_multiplayer_list"), server);
		}
	}

	// ---- Drawing ----------------------------------------------------------------

	void draw(Gfx g, Style s, int x, int top, int w, int mx, int my) {
		Social social = ArcticClient.social();
		if (social == null || !social.available()) {
			drawEmpty(g, s, x, top, w, bottom - top, Lang.t("social.sign_in_title"), Lang.t("social.start_the_game_from_arctic_launcher_to_see"));
			return;
		}
		drawNotice(g, s, social, x, w);
		if (chatWith != null) {
			drawChat(g, s, social, x, top + BTN_H + 6, w, mx, my);
			return;
		}
		VoiceLink voice = ArcticClient.voice();
		if (voiceOpen && voice != null && voice.active()) {
			drawVoice(g, s, voice, x, top, w);
			return;
		}
		if (toolbarY >= 0) {
			drawToolbar(g, s, voice, x, w, mx, my);
		}
		drawInvites(g, s, social, x, w);
		if (list == null) {
			return;
		}
		g.scissor(x, listTop, x + w, listBottom);
		try {
			for (Row r : rows) {
				int sy = list.shown(r.y);
				if (sy + r.h < listTop || sy > listBottom) {
					continue;
				}
				drawRow(g, s, social, r, x, sy, w, mx, my);
			}
		} finally {
			g.endScissor();
		}
	}

	private void drawToolbar(Gfx g, Style s, VoiceLink voice, int x, int w, int mx, int my) {
		Skin.inset(g, s, x, toolbarY, x + w, toolbarY + toolbarH);
		int ty = toolbarY + (BAR - 8) / 2;
		if (voiceTextX >= 0 && voice != null) {
			boolean on = voice.active();
			String state = !voice.enabled() ? Lang.t("social.voice_off") : !voice.active() ? Lang.t("social.voice_ready")
					: voice.listenOnly() ? Lang.t("social.voice_listening") : Lang.t("social.voice_on");
			String tip = !voice.enabled() ? Lang.t("social.voice_chat_off_turn_it_on_in_arctic_launcher")
					: !voice.active() ? Lang.t("social.voice_chat_on_starts_on_a_server")
					: voice.listenOnly() ? Lang.t("social.voice_chat_listening_only_microphone_blocked") : Lang.t("social.voice_chat_on_push_to_talk");
			int color = on ? IN_GAME : voice.enabled() ? s.accent : OFFLINE;
			Draw.disc(g, voiceTextX + DOT, ty + 4, DOT, color);
			if (voiceTextW >= 30) {
				g.text(Draw.fit(g, state, voiceTextW - 10), voiceTextX + 10, ty, on ? s.text : s.muted, false);
				Hints.offer(tip, voiceTextX, toolbarY, voiceTextW, BAR);
			} else {
				Hints.offer(tip, voiceTextX - 4, toolbarY, 14, BAR);
			}
		}
		Duel duel = ArcticClient.duel();
		if (duelTextX >= 0 && duel != null && duelTextW > 20) {
			String line = duel.hosting() && duel.code() != null ? Lang.t("social.duel_code") + duel.code() : Lang.t("social.duels");
			int dy = duelTextY + (BTN_H - 8) / 2;
			g.text(Draw.fit(g, line, duelTextW, duelTextX, dy), duelTextX, dy, duel.hosting() ? s.accent : s.muted, false);
		}
	}

	private void drawInvites(Gfx g, Style s, Social social, int x, int w) {
		List<JsonObject> invites = social.invites();
		for (int[] r : inviteRows) {
			if (r[1] < 0 || r[1] >= invites.size()) {
				continue;
			}
			JsonObject inv = invites.get(r[1]);
			int y = r[0];
			Skin.outlined(g, x, y, x + w, y + INVITE_H, 2, Draw.alpha(s.accent, 0.16f), Draw.alpha(s.accent, 0.7f));
			String from = inv.getAsJsonObject("from").get("name").getAsString();
			String what = "together".equals(inv.get("kind").getAsString()) ? Lang.t("social.a_duel_or_their_world") : inv.get("target").getAsString();
			int tx = x + 8;
			g.text(Draw.fit(g, Lang.t("social.invited_you_to", from, what), w - 6 - 84 - 16, tx, y + 7), tx, y + 7, s.text, false);
		}
	}

	private void drawRow(Gfx g, Style s, Social social, Row r, int x, int y, int w, int mx, int my) {
		switch (r.kind) {
			case Row.SECTION:
				g.text(Draw.fit(g, r.text, w), x + 2, y + 3, s.muted, false);
				return;
			case Row.EMPTY:
				drawEmpty(g, s, x, y, w, r.h, r.text, r.sub);
				return;
			default:
				break;
		}
		boolean over = mx >= x && mx < x + w && my >= y && my < y + r.h && my >= listTop && my < listBottom;
		// The Mods grid's card: same fill, rounding and hover.
		int base = s == Style.D4 ? D4_CARD : Draw.alpha(s.button, 0.7f);
		Skin.outlined(g, x, y, x + w, y + r.h, 2, Draw.mix(base, s.buttonHover, over ? 0.45f : 0f),
				Draw.mix(s.border, s.accent, over ? 0.25f : 0f));
		int hx = x + 6;
		int hy = y + (r.h - HEAD) / 2;
		int textX = hx + HEAD + 8;
		if (r.kind == Row.FRIEND) {
			Social.Friend f = r.friend;
			drawHead(g, s, social, f.name, f.uuid, hx, hy);
			int dot = f.inGame ? IN_GAME : f.online ? s.accent : OFFLINE;
			Draw.disc(g, hx + HEAD - 1, hy + HEAD - 1, DOT + 1, (s == Style.D4 ? D4_CARD : Draw.mix(s.button, s.panel, 0.5f)) | 0xFF000000);
			Draw.disc(g, hx + HEAD - 1, hy + HEAD - 1, DOT, dot);
			int room = w - (textX - x) - actionsW - 12;
			g.text(Draw.fit(g, f.name, room, textX, y + 6), textX, y + 6, s.text, false);
			String status = statusOf(f);
			g.text(Draw.fit(g, status, room, textX, y + 17), textX, y + 17, f.inGame ? IN_GAME : f.online ? s.accent : s.muted, false);
		} else {
			Social.Person p = r.person;
			drawHead(g, s, social, p.name, null, hx, hy);
			int room = w - (textX - x) - 130;
			g.text(Draw.fit(g, p.name, room, textX, y + 6), textX, y + 6, s.text, false);
			String sub = r.kind == Row.INCOMING ? Lang.t("social.wants_to_be_friends") : Lang.t("social.request_pending");
			g.text(Draw.fit(g, sub, room, textX, y + 17), textX, y + 17, s.muted, false);
		}
	}

	/** Where a friend is: "In game · server", "Online", "Last seen 3h ago", "Offline". */
	static String statusOf(Social.Friend f) {
		if (f.inGame) {
			String server = f.joinable();
			return server != null ? Lang.t("social.status_in_game_on", server) : Lang.t("social.status_in_game");
		}
		if (f.online) {
			return Lang.t("social.status_online");
		}
		if (f.lastSeen > 0) {
			return Lang.t("social.status_last_seen", ago(System.currentTimeMillis() - f.lastSeen));
		}
		return Lang.t("social.status_offline");
	}

	static String ago(long ms) {
		long min = ms / 60_000L;
		if (min < 1) {
			return Lang.t("social.ago_now");
		}
		if (min < 60) {
			return Lang.t("social.ago_minutes", min);
		}
		long hours = min / 60;
		if (hours < 24) {
			return Lang.t("social.ago_hours", hours);
		}
		return Lang.t("social.ago_days", hours / 24);
	}

	/** Their skin's face (with the hat layer), or a coloured tile with their initial. */
	private static void drawHead(Gfx g, Style s, Social social, String name, String uuid, int x, int y) {
		drawHead(g, s, social, name, uuid, x, y, HEAD);
	}

	private static void drawHead(Gfx g, Style s, Social social, String name, String uuid, int x, int y, int size) {
		FriendHeads.Head head = social.heads().head(uuid);
		if (head != null) {
			g.texture(head.key, x, y, size, size, 8, 8, 8, 8, head.texW, head.texH);
			if (head.texH == 64) {
				g.texture(head.key, x, y, size, size, 40, 8, 8, 8, head.texW, head.texH);
			}
			return;
		}
		int color = AVATAR[Math.abs(name.toLowerCase(Locale.ROOT).hashCode() % AVATAR.length)];
		Draw.round(g, x, y, x + size, y + size, 2, Draw.mix(color, 0xFF000000, 0.25f));
		String initial = name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(Locale.ROOT);
		Draw.centered(g, initial, x + size / 2 + 1, y + (size - 8) / 2, 0xFFFFFFFF, true);
	}

	private static void drawEmpty(Gfx g, Style s, int x, int y, int w, int h, String title, String sub) {
		int cy = y + Math.max(0, h / 2 - 18);
		Draw.centered(g, "§l" + Draw.fit(g, title, w - 20), x + w / 2, cy, s.text, false);
		if (sub != null && !sub.isEmpty()) {
			List<String> lines = Hints.wrap(g, sub, Math.min(w - 20, 300));
			for (int i = 0; i < lines.size(); i++) {
				Draw.centered(g, lines.get(i), x + w / 2, cy + 14 + i * LINE, s.muted, false);
			}
		}
	}

	private static boolean noticeFresh() {
		return notice != null && (!noticeOk || System.currentTimeMillis() - noticeAt < NOTICE_MS);
	}

	/** What the line at the bottom says: the answer to the last action, else the server's status; null for nothing. */
	private static String noticeText(Social social) {
		String text = noticeFresh() ? notice : social.status();
		return text == null || text.isEmpty() ? null : text;
	}

	private void drawNotice(Gfx g, Style s, Social social, int x, int w) {
		String text = noticeText(social);
		if (text == null || noteY < 0) {
			return;
		}
		int color = noticeFresh() ? (noticeOk ? OK : ERROR) : s.accent;
		g.text(Draw.fit(g, text, w, x, noteY), x, noteY, color, false);
	}

	/** Players in voice on this server, with who's talking and who's muted. */
	private void drawVoice(Gfx g, Style s, VoiceLink voice, int x, int top, int w) {
		String title = voice.simpleVoiceChat() ? Lang.t("social.voice_chat_on_this_server_simple_voice_chat") : Lang.t("social.voice_chat_on_this_server");
		g.text(Draw.fit(g, title, w - 74, x + 70, top + 4), x + 70, top + 4, s.text, false);
		List<VoiceLink.Member> members = voice.members();
		if (members.isEmpty()) {
			g.text(Draw.fit(g, Lang.t("social.nobody_else_here_uses_arctic_voice_yet"), w, x, listTop + 4), x, listTop + 4, s.muted, false);
			return;
		}
		if (list == null) {
			return;
		}
		g.scissor(x, listTop, x + w, listBottom);
		try {
			int y = listTop;
			for (VoiceLink.Member m : members) {
				int sy = list.shown(y);
				y += 22;
				if (sy + 22 < listTop || sy > listBottom) {
					continue;
				}
				int color = m.muted ? OFFLINE : m.speaking ? IN_GAME : m.near ? s.accent : OFFLINE;
				Draw.disc(g, x + DOT, sy + 10, DOT, color);
				String status = m.muted ? Lang.t("social.voice_muted") : m.speaking ? Lang.t("social.voice_talking")
						: m.near ? Lang.t("social.voice_nearby") : Lang.t("social.voice_too_far");
				if (m.friend) {
					status += Lang.t("social.voice_friend");
				} else if (m.svc) {
					status += Lang.t("social.simple_voice_chat");
				}
				int room = w - 80;
				g.text(Draw.fit(g, m.name, room, x + 10, sy + 2), x + 10, sy + 2, s.text, false);
				g.text(Draw.fit(g, status, room, x + 10, sy + 11), x + 10, sy + 11, s.muted, false);
			}
		} finally {
			g.endScissor();
		}
	}

	/** Messages bottom-up above the field, each in its bubble (yours on the right); screenshots as small pictures. */
	private void drawChat(Gfx g, Style s, Social social, int x, int top, int w, int mx, int my) {
		shots.clear();
		int hy = top - BTN_H - 6;
		int hx = x + 70;
		drawHead(g, s, social, chatName, chatHead, hx, hy, BTN_H);
		int nx = hx + BTN_H + 6;
		String name = Draw.fit(g, chatName, Math.max(40, w - 220), nx, hy + 4);
		g.text(name, nx, hy + 4, s.text, false);
		for (Social.Friend f : social.friends()) {
			if (f.id.equals(chatWith)) {
				int sx = nx + g.textWidth(name) + 8;
				int end = x + w - (social.lastScreenshot() != null ? 124 : 0);
				g.text(Draw.fit(g, statusOf(f), end - sx, sx, hy + 4), sx, hy + 4, f.inGame ? IN_GAME : f.online ? s.accent : s.muted, false);
			}
		}
		int boxBottom = bottom - FIELD_H - 6;
		if (boxBottom - top < 20) {
			return;
		}
		Skin.inset(g, s, x, top, x + w, boxBottom);
		List<Social.Message> msgs = social.chat(chatWith);
		if (msgs.isEmpty()) {
			drawEmpty(g, s, x, top, w, boxBottom - top, Lang.t("social.no_messages_yet_say_hi"), "");
			return;
		}
		int left = x + 6;
		int right = x + w - 6;
		int wrap = Math.max(40, Math.min(w - 60, 260));
		int floor = top + 3;
		int y = boxBottom - 5;
		g.scissor(x + 1, top + 1, x + w - 1, boxBottom - 1);
		try {
			for (int i = msgs.size() - 1; i >= 0 && y > floor; i--) {
				Social.Message m = msgs.get(i);
				boolean mine = !m.from.equals(chatWith);
				if (m.image != null) {
					int h = m.imageKey != null && m.imageW > 0 ? Math.round(m.imageH * THUMB_W / (float) m.imageW) : 54;
					y -= h;
					int ix = mine ? right - THUMB_W : left;
					String hash = m.imageKey == null ? null : m.imageKey.substring(5);
					if (hash != null && ArcticClient.looks().isReady(hash)) {
						g.texture(m.imageKey, ix, y, THUMB_W, h, 0, 0, m.imageW, m.imageH, m.imageW, m.imageH);
					} else {
						Draw.round(g, ix, y, ix + THUMB_W, y + h, 2, Draw.alpha(s.muted, 0.25f));
					}
					boolean hot = viewing == null && mx >= ix && mx < ix + THUMB_W && my >= y && my < y + h && my > floor - 3 && my < boxBottom;
					if (hot) {
						Draw.round(g, ix, y, ix + THUMB_W, y + h, 2, Draw.alpha(s.accent, 0.18f));
					}
					Draw.outline(g, ix, y, ix + THUMB_W, y + h, 2, hot ? s.accent : s.border);
					if (m.png != null) {
						shots.add(new Shot(ix, y, THUMB_W, h, m));
					}
					drawTime(g, s, m, mine, ix, y + h - LINE, THUMB_W, left, right);
					y -= 3;
				}
				if (!m.text.isEmpty()) {
					List<String> lines = Hints.wrap(g, m.text, wrap);
					int tw = 0;
					for (String line : lines) {
						tw = Math.max(tw, g.textWidth(line));
					}
					int bh = lines.size() * LINE + 5;
					int bw = tw + 10;
					int bx = mine ? right - bw : left;
					y -= bh;
					int fill = mine ? Draw.alpha(s.accent, 0.16f) : s == Style.D4 ? D4_CARD : Draw.alpha(s.button, 0.7f);
					Skin.outlined(g, bx, y, bx + bw, y + bh, 2, fill, mine ? Draw.alpha(s.accent, 0.5f) : s.border);
					for (int l = 0; l < lines.size(); l++) {
						g.text(lines.get(l), bx + 5, y + 3 + l * LINE, s.text, false);
					}
					drawTime(g, s, m, mine, bx, y + bh - LINE - 1, bw, left, right);
					y -= 3;
				}
				y -= 1;
			}
		} finally {
			g.endScissor();
		}
	}

	/** Local time HH:mm, with the date (yyyy-MM-dd) when it wasn't today; same on every version and locale. */
	static String stamp(long ms) {
		java.util.Calendar c = java.util.Calendar.getInstance();
		int day = c.get(java.util.Calendar.YEAR) * 1000 + c.get(java.util.Calendar.DAY_OF_YEAR);
		c.setTimeInMillis(ms);
		int then = c.get(java.util.Calendar.YEAR) * 1000 + c.get(java.util.Calendar.DAY_OF_YEAR);
		StringBuilder b = new StringBuilder();
		if (then != day) {
			b.append(c.get(java.util.Calendar.YEAR)).append('-').append(two(c.get(java.util.Calendar.MONTH) + 1)).append('-')
					.append(two(c.get(java.util.Calendar.DAY_OF_MONTH))).append(' ');
		}
		return b.append(two(c.get(java.util.Calendar.HOUR_OF_DAY))).append(':').append(two(c.get(java.util.Calendar.MINUTE))).toString();
	}

	private static String two(int n) {
		return n < 10 ? "0" + n : String.valueOf(n);
	}

	/** The message's time, small and muted beside its bubble (on the empty side), when there's room. */
	private static void drawTime(Gfx g, Style s, Social.Message m, boolean mine, int bx, int ty, int bw, int left, int right) {
		if (m.sentAt <= 0) {
			return;
		}
		String t = stamp(m.sentAt);
		int tw = g.textWidth(t);
		int tx = mine ? bx - tw - 4 : bx + bw + 4;
		if (tx < left || tx + tw > right) {
			return;
		}
		g.text(t, tx, ty, Draw.alpha(s.muted, 0.8f), false);
	}

	/** A clickable screenshot in the chat, in screen units. */
	private static final class Shot {
		final int x, y, w, h;
		final Social.Message msg;

		Shot(int x, int y, int w, int h, Social.Message msg) {
			this.x = x;
			this.y = y;
			this.w = w;
			this.h = h;
			this.msg = msg;
		}
	}

	/** The screenshot open full size (the whole page is covered), or null. */
	private static volatile Social.Message viewing;
	private static String viewingFrom = "";
	private final List<Shot> shots = new ArrayList<Shot>();

	private Shot shotAt(double mx, double my) {
		for (Shot sh : shots) {
			if (mx >= sh.x && mx < sh.x + sh.w && my >= sh.y && my < sh.y + sh.h) {
				return sh;
			}
		}
		return null;
	}

	/** Escape closes the full-size view first; false when none is open. */
	static boolean viewerOpen() {
		return viewing != null;
	}

	/** Forget an open full-size view (the tab was closed or rebuilt for another chat). */
	static void resetViewer() {
		viewing = null;
		viewingFrom = "";
	}

	static boolean closeViewer() {
		if (viewing == null) {
			return false;
		}
		viewing = null;
		return true;
	}

	/** The screenshot at full size over everything: click outside or Esc closes; Save and Open folder below. */
	private final class Viewer extends Widget {
		private int[] save = new int[4];
		private int[] folder = new int[4];
		private volatile String note;

		/** Over the whole screen while a screenshot is open; otherwise just the chat's screenshots take clicks. */
		@Override
		public boolean contains(double mx, double my) {
			return viewing != null || shotAt(mx, my) != null;
		}

		/** Drawn over the whole screen, not inside the chat box. */
		@Override
		public boolean onScreen() {
			return true;
		}

		@Override
		protected void draw(Gfx g, Style s, int mx, int my, float dt) {
			Social.Message m = viewing;
			if (m == null) {
				note = null;
				return;
			}
			int sw = g.width();
			int sh = g.height();
			g.fill(0, 0, sw, sh, 0xE0000000);
			int barH = 20;
			int availW = sw - 24;
			int availH = sh - 24 - barH;
			if (m.imageW > 0 && m.imageH > 0 && availW > 0 && availH > 0) {
				float f = Math.min(availW / (float) m.imageW, availH / (float) m.imageH);
				int iw = Math.max(1, Math.round(m.imageW * f));
				int ih = Math.max(1, Math.round(m.imageH * f));
				int ix = (sw - iw) / 2;
				int iy = 12 + (availH - ih) / 2;
				if (m.imageKey != null) {
					g.texture(m.imageKey, ix, iy, iw, ih, 0, 0, m.imageW, m.imageH, m.imageW, m.imageH);
				}
				Draw.outline(g, ix, iy, ix + iw, iy + ih, 2, s.border);
			}
			String a = Lang.t("social.shot_save");
			String b = Lang.t("social.shot_folder");
			String c = Lang.t("social.shot_close");
			int bw1 = g.textWidth(a) + 16;
			int bw2 = g.textWidth(b) + 16;
			int bw3 = g.textWidth(c) + 16;
			int total = bw1 + bw2 + bw3 + 8;
			int bx = (sw - total) / 2;
			int by = sh - barH - 4;
			save = button(g, s, a, bx, by, bw1, 16, mx, my);
			folder = button(g, s, b, bx + bw1 + 4, by, bw2, 16, mx, my);
			button(g, s, c, bx + bw1 + bw2 + 8, by, bw3, 16, mx, my);
			if (note != null) {
				Draw.centered(g, note, sw / 2, by - 11, s.text, true);
			}
		}

		private int[] button(Gfx g, Style s, String label, int x, int y, int w, int h, int mx, int my) {
			boolean over = mx >= x && mx < x + w && my >= y && my < y + h;
			Draw.round(g, x, y, x + w, y + h, 2, over ? Draw.alpha(s.accent, 0.5f) : Draw.alpha(s.button, 0.9f));
			Draw.outline(g, x, y, x + w, y + h, 2, over ? s.accent : s.border);
			Draw.centered(g, label, x + w / 2, y + 4, s.text, false);
			return new int[] {x, y, w, h};
		}

		private boolean in(int[] r, double mx, double my) {
			return mx >= r[0] && mx < r[0] + r[2] && my >= r[1] && my < r[1] + r[3];
		}

		@Override
		public boolean click(double mx, double my, int button) {
			Social.Message m = viewing;
			if (m == null) {
				Shot sh = shotAt(mx, my);
				if (sh != null) {
					viewing = sh.msg;
					viewingFrom = chatName == null ? "" : chatName;
				}
				return true;
			}
			Social social = ArcticClient.social();
			if (m != null && social != null && in(save, mx, my)) {
				note = "...";
				social.saveShotAsync(m, viewingFrom, f ->
						note = f != null ? Lang.t("social.shot_saved") + ": " + f.getName() : Lang.t("social.screenshot_not_sent"));
				return true;
			}
			if (m != null && social != null && in(folder, mx, my)) {
				final java.io.File dir = social.screenshotsDir();
				Thread t = new Thread(() -> com.arcticlauncher.client.feature.FolderOpener.open(dir), "arctic-open-folder");
				t.setDaemon(true);
				t.start();
				return true;
			}
			viewing = null;
			return true;
		}
	}

	private static int online(List<Social.Friend> friends) {
		int n = 0;
		for (Social.Friend f : friends) {
			if (f.online) {
				n++;
			}
		}
		return n;
	}

	/** A button that opens a list of choices: its label and a small arrow, drawn (the menu's font has no arrow). */
	private static final class DropButton extends Button {
		private final boolean open;

		DropButton(String label, boolean open, Runnable toggle) {
			// Room on the right for the arrow.
			super(label + "   ", toggle);
			this.open = open;
			selected(open);
		}

		@Override
		protected void draw(Gfx g, Style s, int mx, int my, float dt) {
			super.draw(g, s, mx, my, dt);
			int color = open ? s.onAccent : s.text;
			int ax = x + w - 12;
			int ay = y + h / 2 - 1;
			for (int i = 0; i < 3; i++) {
				g.fill(ax + i, ay + i, ax + 5 - i, ay + i + 1, color);
			}
		}
	}

	/** The Chat button, with a red count of messages not read yet. */
	private static final class ChatButton extends Button {
		private final int unread;

		ChatButton(Social.Friend f, Runnable open) {
			super(Lang.t("social.chat_2"), open);
			unread = f.unread;
			tip(unread > 0 ? Lang.t("social.unread_from", unread, f.name) : Lang.t("social.chat_tip", f.name));
		}

		@Override
		protected void draw(Gfx g, Style s, int mx, int my, float dt) {
			super.draw(g, s, mx, my, dt);
			if (unread <= 0) {
				return;
			}
			String n = unread > 9 ? "9+" : String.valueOf(unread);
			int bw = Math.max(9, g.textWidth(n) + 4);
			int bx = x + w - bw + 3;
			int by = y - 4;
			Draw.round(g, bx, by, bx + bw, by + 10, 3, UNREAD);
			Draw.centered(g, n, bx + bw / 2 + 1, by + 1, 0xFFFFFFFF, false);
		}
	}

	/** What the page shows (the menu rebuilds when it changes). */
	static String state() {
		Social social = ArcticClient.social();
		if (social == null) {
			return "";
		}
		StringBuilder b = new StringBuilder().append(chatWith).append(social.available()).append(social.loaded()).append(social.invites().size());
		VoiceLink voice = ArcticClient.voice();
		b.append(voiceOpen).append(voice != null && voice.active());
		Duel duel = ArcticClient.duel();
		b.append(duel != null && duel.hosting()).append(adding);
		if (voice != null) {
			for (VoiceLink.Member m : voice.members()) {
				b.append('|').append(m.uuid).append(m.muted);
			}
		}
		for (Social.Friend f : social.friends()) {
			b.append('|').append(f.id).append(f.online).append(f.inGame).append(f.server).append(f.unread).append(f.takesInvites);
		}
		for (Social.Person p : social.incoming()) {
			b.append("|i").append(p.id);
		}
		for (Social.Person p : social.outgoing()) {
			b.append("|o").append(p.id);
		}
		b.append('|').append(social.lastScreenshot());
		// The notice line comes and goes (the layout makes room for it).
		b.append('|').append(noticeText(social) != null);
		return b.toString();
	}
}
