package com.arcticlauncher.client.menu;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ProxyConfig;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Button;
import com.arcticlauncher.client.ui.TextField;
import com.arcticlauncher.client.ui.Toggle;

import com.arcticlauncher.client.Lang;
/**
 * The Proxy page (a SOCKS5 or HTTP proxy for server connections and Arctic's
 * own requests; the launcher sets the default, changes here win until the
 * launcher's setting changes again). Two pages of the Client category.
 */
final class AccountTab {
	/** Whether this is the proxy form (its own page under Client) rather than the account list. */
	private final boolean proxy;

	AccountTab(boolean proxy) {
		this.proxy = proxy;
	}

	private static final int FIELD_H = 18;
	private static final int GAP = 6;
	private static final int PORT_W = 44;
	private static final int MAX_HOST = 253;
	private static final int MAX_LOGIN = 255;
	private static final int MAX_PORT_DIGITS = 5;
	private static final int ROW = 24;
	private static final int WARN = 0xFFF87171;

	/** The form being edited; saved with the Save button. */
	private ProxyConfig draft;
	private String note = "";
	private boolean noteIsProblem;
	private int notesY;

	void build(final Host host, int x, int top, int w, int bottom) {
		buildProxy(host, x, top, w);
	}

	private void buildProxy(final Host host, int x, int top, int w) {
		if (draft == null) {
			draft = ArcticClient.config().proxy.copy();
		}
		int y = top;
		host.add(new Toggle(Lang.t("social.use_a_proxy"), Lang.t("social.servers_and_arctic_connect_through_it"), new Toggle.Binding() {
			@Override
			public boolean get() {
				return draft.enabled;
			}

			@Override
			public void set(boolean on) {
				draft.enabled = on;
				note = "";
			}
		})).bounds(x, y, w, ROW);
		y += ROW + 6;
		int typeW = (w - GAP) / 2;
		host.add(new Button("SOCKS5", new Runnable() { // i18n-ignore: a protocol name
			@Override
			public void run() {
				draft.type = "socks5";
				note = "";
				host.rebuild();
			}
		}).selected(!draft.isHttp())).bounds(x, y, typeW, 20);
		host.add(new Button(Lang.t("social.http"), new Runnable() {
			@Override
			public void run() {
				draft.type = "http";
				note = "";
				host.rebuild();
			}
		}).selected(draft.isHttp())).bounds(x + typeW + GAP, y, w - typeW - GAP, 20);
		y += 20 + GAP;
		int hostW = w - PORT_W - GAP;
		final TextField address = new TextField(Lang.t("social.address_like_127_0_0_1"), MAX_HOST, TextField.ANY).text(draft.host);
		final TextField port = new TextField(Lang.t("social.port"), MAX_PORT_DIGITS, TextField.DIGITS)
				.text(draft.port > 0 ? String.valueOf(draft.port) : "");
		final TextField user = new TextField(Lang.t("social.user_name_optional"), MAX_LOGIN, TextField.ANY).text(draft.username);
		final TextField pass = new TextField(Lang.t("social.password_optional"), MAX_LOGIN, TextField.ANY).password().text(draft.password);
		Runnable sync = new Runnable() {
			@Override
			public void run() {
				draft.host = address.text().trim();
				draft.port = parsePort(port.text());
				draft.username = user.text();
				draft.password = pass.text();
				note = "";
			}
		};
		address.onChange(sync);
		port.onChange(sync);
		user.onChange(sync);
		pass.onChange(sync);
		host.add(address).bounds(x, y, hostW, FIELD_H);
		host.add(port).bounds(x + hostW + GAP, y, PORT_W, FIELD_H);
		y += FIELD_H + GAP;
		int half = (w - GAP) / 2;
		host.add(user).bounds(x, y, half, FIELD_H);
		host.add(pass).bounds(x + half + GAP, y, w - half - GAP, FIELD_H);
		y += FIELD_H + GAP + 2;
		host.add(new Button(Lang.t("social.save"), new Runnable() {
			@Override
			public void run() {
				save();
				host.rebuild();
			}
		}).primary()).bounds(x, y, 70, 20);
		host.add(new Button(Lang.t("social.undo"), new Runnable() {
			@Override
			public void run() {
				draft = ArcticClient.config().proxy.copy();
				note = "";
				host.rebuild();
			}
		})).bounds(x + 76, y, 60, 20);
		notesY = y + 26;
	}

	private static int parsePort(String s) {
		try {
			return s.isEmpty() ? 0 : Integer.parseInt(s);
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	private void save() {
		String problem = draft.enabled ? draft.problem() : null;
		if (problem == null && draft.username.isEmpty() && !draft.password.isEmpty()) {
			problem = Lang.t("social.a_password_needs_a_user_name_too");
		}
		if (problem != null) {
			note = problem + ".";
			noteIsProblem = true;
			return;
		}
		boolean wasOn = ArcticClient.config().proxy.usable();
		ArcticClient.config().proxy = draft.copy();
		ArcticClient.saveConfig();
		ArcticClient.proxyChanged();
		noteIsProblem = false;
		if (draft.enabled) {
			note = Lang.t("social.saved_new_connections_go_through_the_proxy");
		} else {
			note = wasOn ? Lang.t("social.proxy_off_restart_minecraft_to_reach_servers") : Lang.t("social.saved");
		}
	}

	void draw(Gfx g, Style s, int x, int w) {
		int y = notesY;
		if (!note.isEmpty()) {
			g.text(Draw.fit(g, note, w, x, y), x, y, noteIsProblem ? WARN : s.accent, false);
			y += 12;
		}
		g.text(Draw.fit(g, Lang.t("social.some_servers_block_proxies_and_vpns"), w, x, y), x, y, s.muted, false);
		g.text(Draw.fit(g, Lang.t("social.minecrafts_own_login_services_switch_at_the"), w, x, y + 11), x, y + 11, s.muted, false);
	}
}
