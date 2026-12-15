package com.arcticlauncher.client.menu;

import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Style;

import com.arcticlauncher.client.Lang;
/** Friends as a page: who's online and where, requests, chat, screenshots, voice, duels. */
final class FriendsPage implements MenuTab {
	private final FriendsTab friends = new FriendsTab();
	private int x;
	private int top;
	private int w;

	@Override
	public String title() {
		return Lang.t("social.friends");
	}

	@Override
	public String hint() {
		return Lang.t("social.whos_online_and_where_chat_and_send");
	}

	@Override
	public void build(Host host, int x, int top, int w, int bottom) {
		this.x = x;
		this.top = top;
		this.w = w;
		friends.build(host, x, top, w, bottom);
	}

	@Override
	public void draw(Gfx g, Style s, int mx, int my) {
		friends.draw(g, s, x, top, w, mx, my);
	}

	@Override
	public void tick(Host host) {
		friends.tick(host);
	}

	/** Live search and answers to "Add friend" keep the text box typed in. */
	@Override
	public boolean rebuildWhileTyping() {
		return true;
	}

	@Override
	public String state() {
		return FriendsTab.state();
	}
}
