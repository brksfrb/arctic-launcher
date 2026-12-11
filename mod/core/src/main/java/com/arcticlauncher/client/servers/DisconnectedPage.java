package com.arcticlauncher.client.servers;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.account.AccountSwitcher;
import com.arcticlauncher.client.account.InvalidSession;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.notice.Notices;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.together.PlayTogether;
import com.arcticlauncher.client.together.TogetherLink;
import com.arcticlauncher.client.ui.Button;
import com.arcticlauncher.client.ui.Page;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import com.arcticlauncher.client.Lang;
/**
 * In place of the game's "Connection lost" screen: why, and a Reconnect button; with
 * auto-reconnect on (Arctic → Reconnect), it joins again after a countdown, a few times at most.
 */
public final class DisconnectedPage extends Page {
	/** Milliseconds the auto-reconnect countdown can be set to. */
	public static final int[] DELAYS = {100, 250, 500, 1000, 2000, 3000, 5000, 10000, 30000, 60000};
	/** Tries in a row auto-reconnect can be set to give up after (a server that keeps refusing). */
	public static final int[] TRIES = {1, 2, 3, 5, 10, 20, 50};
	/** Playing this long resets the count of tries. */
	private static final long PLAYED_MS = 60_000;
	private static final int BUTTON_W = 200;
	private static final int BUTTON_H = 20;
	private static final int GAP = 4;
	private static final int MAX_LINES = 8;
	/** Height of one line of text, and the space between the title, the reason, and the rest. */
	private static final int LINE_H = 10;
	private static final int SECTION_GAP = 6;
	/** Room above the buttons. */
	private static final int BUTTONS_GAP = 12;
	/** The page's top edge at least this far down (a very long reason on a small window). */
	private static final int MIN_TOP = 10;

	/** The last server played on (game thread), and the tries since. */
	private static volatile String lastServer;
	private static long inWorldSince;
	private static int tries;

	private final Platform platform = ArcticClient.platform();
	private final String title;
	private final String reason;
	private final boolean invalidSession;
	private final BooleanSupplier stillHere;
	private final String address = rememberCurrent(ArcticClient.platform());
	private final long shownAt = System.currentTimeMillis();
	private boolean cancelled;
	private boolean refreshingSession;
	private boolean refreshFailed;
	private String nativeHint;
	private int reconnectAttempt;
	/** Play Together: how the tunnel stood when last drawn, to relayout when it changes. */
	private Tunnel shownTunnel;
	private boolean tunnelNoticed;
	/** Lines the reason takes (known once drawn: the page lays itself out again if it changes). */
	private int reasonLines = 1;

	public DisconnectedPage(String title, String reason) {
		this(title, reason, null);
	}

	/** The native disconnect screen also uses this reconnect controller for its buttons. */
	public DisconnectedPage(String title, String reason, BooleanSupplier stillHere) {
		this.stillHere = stillHere;
		this.title = title == null || title.isEmpty() ? Lang.t("servers.connection_lost") : title;
		String shown = reason == null ? "" : reason;
		this.invalidSession = InvalidSession.matches(shown, tr(InvalidSession.TRANSLATION_KEY, "Invalid session"));
		String hint = invalidSession ? null : hint(shown);
		this.reason = hint == null ? shown : shown + "\n\n§r" + hint;
		if (address != null && PlayTogether.isTunnelAddress(address)) {
			TogetherLink link = ArcticClient.together();
			if (link != null && link.available()) {
				link.refresh();
			}
		}
	}

	/** How Play Together's tunnel stands for this page's address. */
	public enum Tunnel {
		/** Not the tunnel (or the launcher can't say): everything works as for any server. */
		NONE,
		/** The tunnel's address, the launcher not asked back yet: no retry until it has answered. */
		CHECKING,
		/** The launcher's joined session is on this very port. */
		ALIVE,
		/** The session is gone or moved to another port: retrying this address is pointless. */
		ENDED
	}

	/** How long to wait for the launcher before treating the address like any other server. */
	private static final long ASK_MS = 3000;

	public Tunnel tunnel() {
		if (address == null || !PlayTogether.isTunnelAddress(address)) {
			return Tunnel.NONE;
		}
		TogetherLink link = ArcticClient.together();
		if (link == null || !link.available()) {
			return Tunnel.NONE;
		}
		return tunnelState(link.repliedAt(), shownAt, System.currentTimeMillis(), link.stateName(), link.port(),
				PlayTogether.portOf(address));
	}

	/** The tunnel address's state, from what the launcher last answered (pure, for tests). */
	static Tunnel tunnelState(long repliedAt, long shownAt, long now, String state, int linkPort, int addressPort) {
		if (repliedAt < shownAt) {
			return now - shownAt > ASK_MS ? Tunnel.NONE : Tunnel.CHECKING;
		}
		return "joined".equals(state) && linkPort == addressPort ? Tunnel.ALIVE : Tunnel.ENDED;
	}

	/** The session's address on this PC now, or null when the launcher has no joined session. */
	private String rejoinAddress() {
		TogetherLink link = ArcticClient.together();
		if (tunnel() != Tunnel.ENDED || link == null || !"joined".equals(link.stateName()) || link.port() <= 0) {
			return null;
		}
		return "127.0.0.1:" + link.port();
	}

	/** The Play Together session this screen was about has ended. */
	public boolean sessionEnded() {
		return tunnel() == Tunnel.ENDED;
	}

	/** A joined session exists on another port: it can be joined from here. */
	public boolean canRejoin() {
		return rejoinAddress() != null;
	}

	/** Join the launcher's current Play Together session. */
	public void rejoin() {
		String now = rejoinAddress();
		if (now == null || refreshingSession) {
			return;
		}
		cancelled = true;
		tries = 0;
		platform.connectTo(now);
	}

	/** What the title says: the session ended, or the game's own. */
	public String titleText() {
		return sessionEnded() ? Lang.t("servers.play_together_ended") : title;
	}

	/** Said once on the game's own disconnect screen, which this page can't draw on. */
	public void noticeEnded() {
		if (!tunnelNoticed && sessionEnded()) {
			tunnelNoticed = true;
			Notices.post(Lang.t("servers.play_together_ended"), canRejoin()
					? Lang.t("servers.play_together_rejoin_hint") : Lang.t("servers.play_together_gone"));
		}
	}

	/** The address as shown: "Play Together: friend" for the tunnel, as it is otherwise. */
	private String shownAddress() {
		return address != null && PlayTogether.isTunnelAddress(address) ? PlayTogether.lastLabel() : address;
	}

	/**
	 * What a bare or technical reason usually means, in plain words and whose side it is on; null when the
	 * server gave a reason of its own (a ban, a whitelist, a full server: that text says it).
	 */
	static String hint(String reason) {
		String r = reason.trim().toLowerCase(java.util.Locale.ROOT);
		if (r.contains("timed out") || r.contains("readtimeout") || r.contains("timeout")) {
			return "The server didn't answer in time. It may be busy, restarting or far away, or your connection dropped. Try again in a minute.";
		}
		if (r.contains("connection refused")) {
			return "Nothing is listening at that address: the server is probably offline or restarting, or the address or port is wrong.";
		}
		if (r.contains("unknownhost") || r.contains("unknown host") || r.contains("no such host") || r.contains("can't resolve")) {
			return "That address doesn't exist. Check how it is spelled.";
		}
		if (r.contains("connection reset") || r.contains("broken pipe") || r.contains("connection was aborted")) {
			return "The connection was cut. It could be the server, or your network, firewall or VPN. Try again.";
		}
		if (r.isEmpty() || r.equals("disconnected")) {
			return "The server closed the connection without saying why. It may be offline, full or restarting, or it may not accept this game version or account. Try again in a minute, and check that it answers in the server list.";
		}
		return null;
	}

	/**
	 * The server the game is in or joining right now, kept as the one to come back to. Read again when
	 * the page opens too: a join that fails at once (an outdated client, say) ends before any tick has
	 * seen it, and Reconnect would otherwise go to the last server that worked.
	 */
	private static String rememberCurrent(Platform p) {
		String server = p.inWorld() ? p.server() : null;
		if (server == null) {
			// Still joining (or kicked on the way in): that's the server to come back to.
			String joining = p.connectingServer();
			if (joining != null && !joining.isEmpty()) {
				lastServer = joining;
			}
		} else if (!"Singleplayer".equals(server)) {
			lastServer = server;
		}
		return lastServer;
	}

	/**
	 * A join to {@code address} starts now. Reconnect must go to this one, even when the join fails
	 * before any tick saw it (the game forgets its target as soon as the connection drops, and the last
	 * server that worked would be offered instead).
	 */
	public static void joining(String address) {
		if (address == null || address.isEmpty()) {
			return;
		}
		if (!address.equalsIgnoreCase(lastServer)) {
			tries = 0;
		}
		lastServer = address;
	}

	/** Every tick: remember where you are, so a disconnect knows where to go back. */
	public static void tick(Platform p) {
		rememberCurrent(p);
		String server = p.inWorld() ? p.server() : null;
		if (server == null || "Singleplayer".equals(server)) {
			inWorldSince = 0;
			return;
		}
		lastServer = server;
		long now = System.currentTimeMillis();
		if (inWorldSince == 0) {
			inWorldSince = now;
		} else if (now - inWorldSince > PLAYED_MS) {
			tries = 0;
		}
	}

	private static String tr(String key, String english) {
		return ArcticClient.platform().translate(key, english);
	}

	public boolean autoOn() {
		ClientConfig c = ArcticClient.config();
		return c.autoReconnect && address != null && !cancelled && tries < maxTries()
				&& (tunnel() == Tunnel.NONE || tunnel() == Tunnel.ALIVE)
				&& allowsAutoReconnect(invalidSession, this::offlineSession);
	}

	static boolean allowsAutoReconnect(boolean invalidSession, BooleanSupplier offlineSession) {
		return !invalidSession || !offlineSession.getAsBoolean();
	}

	static String sessionHint(boolean invalidSession, boolean offlineSession, boolean refreshFailed) {
		if (!invalidSession) {
			return null;
		}
		if (offlineSession) {
			return Lang.t("servers.invalid_session_offline");
		}
		return refreshFailed ? Lang.t("servers.invalid_session_refresh_failed") : null;
	}

	private boolean offlineSession() {
		AccountSwitcher accounts = ArcticClient.accounts();
		return accounts == null ? platform.offlineSession() : accounts.offlineSession();
	}

	private static int maxTries() {
		return Math.max(1, ArcticClient.config().reconnectTries);
	}

	/** "1.5 s", "250 ms": a wait or countdown. */
	public static String duration(long millis) {
		if (millis < 1000) {
			return millis + " ms";
		}
		return millis % 1000 == 0 ? (millis / 1000) + " s" : String.format(java.util.Locale.ROOT, "%.1f s", millis / 1000.0);
	}

	public boolean canReconnect() { return address != null; }
	public void cancelReconnect() { cancelled = true; }
	/** Whole seconds left, rounded up (0 once it's time). */
	public long secondsLeft() { return Math.max(0, (millisLeft() + 999) / 1000); }
	/** What the countdown says on a button: "Reconnect 4s", or milliseconds under a second. */
	public String countdown() { return millisLeft() < 1000 ? millisLeft() + "ms" : secondsLeft() + "s"; }
	public void tickReconnect() {
		if (invalidSession && stillHere != null) {
			String hint = sessionHint(true, offlineSession(), refreshFailed);
			if (hint != null && !hint.equals(nativeHint)) {
				Notices.post(title, hint);
			}
			nativeHint = hint;
		}
		noticeEnded();
		if (autoOn() && millisLeft() == 0) {
			reconnect(true);
		}
	}

	private long millisLeft() {
		return Math.max(0, deadline() - System.currentTimeMillis());
	}

	private long deadline() {
		return shownAt + ArcticClient.config().reconnectDelayMillis();
	}

	@Override
	public boolean ownBackground() {
		return true;
	}

	@Override
	public void removed() {
		// Covered by another menu (the menu key) or left: never count down to a rejoin behind it.
		cancelled = true;
		reconnectAttempt++;
		refreshingSession = false;
		super.removed();
	}

	/**
	 * Escape is "Back to Server List". Closing would reopen this very screen (its parent is the game's
	 * disconnect screen), fresh, with the auto-reconnect countdown running again: Escape then kept
	 * rejoining the server that had just kicked you.
	 */
	@Override
	protected Page escapeTo() {
		cancelled = true;
		return new ServersPage();
	}

	/** Reconnect, or Rejoin: not for an ended Play Together session with nothing to rejoin. */
	private boolean hasMainButton() {
		return address != null && (!sessionEnded() || canRejoin());
	}

	private int buttons() {
		// Reconnect (when there's an address), Back to Server List, and one row of smaller ones.
		return 2 + (hasMainButton() ? 1 : 0);
	}

	/**
	 * Where things go, as one column centered on the page: the title, the reason's lines, the
	 * address, the countdown, then the buttons. Returns the top of each: {title, reason, address,
	 * countdown, buttons}.
	 */
	private int[] layout() {
		int textH = LINE_H + SECTION_GAP + reasonLines * LINE_H;
		if (address != null) {
			textH += SECTION_GAP + LINE_H;
		}
		if (autoOn()) {
			textH += GAP + LINE_H;
		}
		int total = textH + BUTTONS_GAP + buttons() * (BUTTON_H + GAP) - GAP;
		int top = Math.max(MIN_TOP, (height - total) / 2);
		int reason = top + LINE_H + SECTION_GAP;
		int address = reason + reasonLines * LINE_H + SECTION_GAP;
		int countdown = this.address != null ? address + LINE_H + GAP : address - SECTION_GAP + GAP;
		return new int[] {top, reason, address, countdown, top + textH + BUTTONS_GAP};
	}

	@Override
	protected void build() {
		int left = width / 2 - BUTTON_W / 2;
		int y = layout()[4];
		if (hasMainButton()) {
			Button reconnect = sessionEnded()
					? new Button(Lang.t("servers.play_together_rejoin"), this::rejoin).primary()
					: new Button(Lang.t("servers.reconnect"), this::reconnect).primary();
			reconnect.enabled = !refreshingSession;
			add(reconnect).bounds(left, y, BUTTON_W, BUTTON_H);
			y += BUTTON_H + GAP;
		}
		// The game's own wording: "gui.toMenu" is its "Back to Server List".
		add(new Button(tr("gui.toMenu", Lang.t("servers.back_to_server_list")), () -> platform.openPage(new ServersPage()))).bounds(left, y, BUTTON_W, BUTTON_H);
		y += BUTTON_H + GAP;
		// The less common ones share a row, so the page isn't a wall of buttons.
		List<Button> small = new java.util.ArrayList<Button>();
		small.add(new Button(Lang.t("servers.title_screen"), () -> platform.openPage(ArcticClient.titleMenu())));
		if (autoOn()) {
			small.add(new Button(Lang.t("servers.stop_retrying"), () -> {
				cancelled = true;
				rebuild();
			}));
		}
		int gap = 6;
		int each = (BUTTON_W - gap * (small.size() - 1)) / small.size();
		for (int i = 0; i < small.size(); i++) {
			add(small.get(i)).bounds(left + i * (each + gap), y, each, BUTTON_H);
		}
	}

	public void reconnect() {
		reconnect(false);
	}

	private void reconnect(boolean automatic) {
		if (address == null || refreshingSession) {
			return;
		}
		if (sessionEnded()) {
			// The tunnel this address pointed at is gone: never retry it, only rejoin what's there now.
			if (!automatic) {
				rejoin();
			}
			return;
		}
		if (!invalidSession) {
			if (automatic) {
				cancelled = true;
			}
			joinServer();
			return;
		}
		cancelled = true;
		if (offlineSession()) {
			if (!automatic) {
				joinServer();
			}
			return;
		}
		AccountSwitcher accounts = ArcticClient.accounts();
		if (accounts == null) {
			refreshFailed = true;
			if (stillHere == null) {
				rebuild();
			}
			return;
		}
		refreshingSession = true;
		refreshFailed = false;
		if (stillHere == null) {
			rebuild();
		}
		int attempt = ++reconnectAttempt;
		accounts.renewSession(renewed -> {
			if (attempt != reconnectAttempt || (stillHere != null && !stillHere.getAsBoolean())) {
				return;
			}
			refreshingSession = false;
			refreshFailed = !renewed;
			if (renewed) {
				joinServer();
			} else if (stillHere == null) {
				rebuild();
			}
		});
	}

	/** One more try in a row (the count auto-reconnect gives up by). */
	static void countTry() {
		tries++;
	}

	/** Tries in a row so far. */
	static int tries() {
		return tries;
	}

	private void joinServer() {
		countTry();
		File gameDir = platform.configDir().getAbsoluteFile().getParentFile();
		Servers servers = new Servers(platform, gameDir);
		List<Servers.Entry> saved = servers.load();
		for (int i = 0; i < saved.size(); i++) {
			if (saved.get(i).address.equalsIgnoreCase(address)) {
				servers.join(i);
				return;
			}
		}
		platform.connectTo(address);
	}

	@Override
	protected void drawBehind(Gfx g, Style s, int mx, int my) {
		Tunnel tunnelNow = tunnel();
		if (tunnelNow != shownTunnel) {
			// The launcher answered: buttons, title and countdown change with it.
			shownTunnel = tunnelNow;
			noticeEnded();
			rebuild();
		}
		String sessionHint = invalidSession ? sessionHint(true, offlineSession(), refreshFailed) : null;
		String shown = sessionHint == null ? reason : sessionHint + "\n\n§r" + reason;
		if (tunnelNow == Tunnel.ENDED) {
			shown = Lang.t(canRejoin() ? "servers.play_together_rejoin_hint" : "servers.play_together_gone");
		}
		List<String> lines = wrap(g, shown, Math.min(width - 40, 360));
		if (lines.size() != reasonLines) {
			// The buttons go below however many lines the reason turned out to be.
			reasonLines = lines.size();
			rebuild();
		}
		int[] at = layout();
		Draw.centered(g, titleText(), width / 2, at[0], s.text, true);
		int y = at[1];
		for (String line : lines) {
			Draw.centered(g, line, width / 2, y, 0xFFAAAAAA, false);
			y += LINE_H;
		}
		if (address != null) {
			Draw.centered(g, shownAddress(), width / 2, at[2], s.muted, false);
		}
		if (autoOn()) {
			long left = deadline() - System.currentTimeMillis();
			if (left <= 0) {
				reconnect(true);
				return;
			}
			String text = Lang.t("servers.reconnecting_in") + (left < 1000 ? left + " ms" : (left + 999) / 1000 + " s") + "…";
			if (tries > 0) {
				text += Lang.t("servers.try_of", tries + 1, maxTries());
			}
			Draw.centered(g, text, width / 2, at[3], s.accent, false);
		}
	}

	/** The § codes in force at the end of {@code text}: its last color, and any formatting after it. */
	static String activeCodes(String text) {
		String color = "";
		StringBuilder format = new StringBuilder();
		for (int i = 0; i + 1 < text.length(); i++) {
			if (text.charAt(i) != '§') {
				continue;
			}
			char code = Character.toLowerCase(text.charAt(++i));
			if (code == 'r') {
				color = "";
				format.setLength(0);
			} else if ((code >= '0' && code <= '9') || (code >= 'a' && code <= 'f')) {
				color = "§" + code;
				format.setLength(0);
			} else if (code == 'k' || code == 'l' || code == 'm' || code == 'n' || code == 'o') {
				format.append('§').append(code);
			}
		}
		return color + format;
	}

	/** {@code text} broken into lines that fit {@code maxWidth} (at most {@link #MAX_LINES}). */
	private static List<String> wrap(Gfx g, String text, int maxWidth) {
		List<String> out = new ArrayList<String>();
		// The color and formatting a line ends with starts the next one (a § code colors what follows it).
		String active = "";
		for (String paragraph : text.split("\n")) {
			StringBuilder line = new StringBuilder(active);
			for (String word : paragraph.split(" ")) {
				String next = line.length() == active.length() ? active + word : line + " " + word;
				if (g.textWidth(next) > maxWidth && line.length() > active.length()) {
					out.add(line.toString());
					active = activeCodes(line.toString());
					line = new StringBuilder(active + word);
				} else {
					line = new StringBuilder(next);
				}
			}
			out.add(line.toString());
			active = activeCodes(line.toString());
		}
		return out.size() > MAX_LINES ? out.subList(0, MAX_LINES) : out;
	}
}
