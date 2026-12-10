package com.arcticlauncher.client.menu;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.social.Social;
import com.arcticlauncher.client.together.Duel;
import com.arcticlauncher.client.together.TogetherLink;
import com.arcticlauncher.client.ui.Page;
import com.arcticlauncher.client.ui.Popup;
import com.arcticlauncher.client.ui.Widget;
import com.arcticlauncher.client.voice.VoiceLink;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The Friends page in the Arctic menu, with the self-test's made-up friends:
 * at every window size the game allows (down to 320x240, with and without the
 * sidebar) nothing runs outside the menu's content area and no two controls
 * sit on top of each other.
 */
class FriendsPageLayoutTest {
	private static final int[][] SIZES = {
			{320, 240}, {360, 240}, {399, 240}, {400, 240}, {427, 240}, {480, 270}, {512, 288}, {640, 360},
			{640, 480}, {854, 480}, {960, 540}, {1280, 720}, {1920, 1080}, {320, 600}, {1920, 240},
	};
	private static final String[] VIEWS = {"online", "all", "requests", "kit", "more", "chat", "chatlog"};
	private final String[] names = {"platform", "config", "hud", "social", "voice", "duel"};
	private final Object[] previous = new Object[names.length];
	private String server;

	@BeforeEach
	void stub() throws Exception {
		for (int i = 0; i < names.length; i++) {
			previous[i] = field(ArcticClient.class, names[i]).get(null);
		}
		System.setProperty("arctic.selftest", "friends");
		Platform platform = (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class},
				(proxy, method, args) -> {
					switch (method.getName()) {
						case "hasFeatures":
						case "canDuel":
							return true;
						case "playerName":
							return "Player";
						case "server":
							return server;
						default:
							Class<?> type = method.getReturnType();
							if (type == boolean.class) return false;
							if (type == int.class) return 0;
							if (type == long.class) return 0L;
							if (type == float.class) return 0f;
							if (type == double.class) return 0d;
							return null;
					}
				});
		Social social = new Social(platform, null);
		social.start();
		field(ArcticClient.class, "platform").set(null, platform);
		ClientConfig config = new ClientConfig();
		field(ArcticClient.class, "config").set(null, config);
		field(ArcticClient.class, "hud").set(null, new com.arcticlauncher.client.hud.Hud(config));
		field(ArcticClient.class, "social").set(null, social);
		field(ArcticClient.class, "voice").set(null, new VoiceLink(platform, 0, null));
		field(ArcticClient.class, "duel").set(null, new Duel(platform, new TogetherLink(0, null), social));
	}

	@AfterEach
	void restore() throws Exception {
		System.clearProperty("arctic.selftest");
		FriendsTab.demo("online");
		for (int i = 0; i < names.length; i++) {
			field(ArcticClient.class, names[i]).set(null, previous[i]);
		}
	}

	@Test
	void everythingFitsAtEveryWindowSize() throws Exception {
		for (String where : new String[] {null, "mc.example.net"}) {
			server = where;
			for (String view : VIEWS) {
				for (int[] size : SIZES) {
					FriendsTab.demo(view);
					TabPage page = (TabPage) Menus.page("friends");
					page.init(size[0], size[1]);
					check(page, view + " at " + size[0] + "x" + size[1] + (where == null ? "" : " on a server"));
				}
			}
		}
	}

	@Test
	void aNarrowPageKeepsChatAndTheMenuOnEachRow() throws Exception {
		FriendsTab.demo("all");
		TabPage page = (TabPage) Menus.page("friends");
		page.init(427, 240);
		int rowButtons = 0;
		for (Widget w : content(page)) {
			if (w.clip != null) rowButtons++;
		}
		// Ten friends: Chat and "..." each, plus Join for the one on a server.
		assertTrue(rowButtons >= 20 && rowButtons <= 21, "row buttons: " + rowButtons);
	}

	private static void check(TabPage page, String what) throws Exception {
		int left = page.contentX();
		int right = left + page.contentW();
		int bottom = page.py + page.ph;
		List<Widget> content = content(page);
		assertFalse(content.isEmpty(), what);
		for (Widget w : content) {
			String name = what + ": " + w.getClass().getSimpleName() + " " + w.x + "," + w.y + " " + w.w + "x" + w.h;
			assertTrue(w.w >= 8 && w.h > 0, name + " has no size");
			assertTrue(w.x >= left && w.x + w.w <= right, name + " leaves the content area " + left + ".." + right);
			if (w.clip == null) {
				assertTrue(w.y >= page.py && w.y + w.h <= bottom - 4, name + " leaves the panel (bottom " + bottom + ")");
			}
		}
		for (int i = 0; i < content.size(); i++) {
			for (int j = i + 1; j < content.size(); j++) {
				Widget a = content.get(i);
				Widget b = content.get(j);
				// A list's rows scroll under what's fixed on the page: those are clipped apart, not laid out apart.
				if ((a.clip == null) != (b.clip == null)) continue;
				boolean apart = a.x + a.w <= b.x || b.x + b.w <= a.x || a.y + a.h <= b.y || b.y + b.h <= a.y;
				assertTrue(apart, what + ": " + a.getClass().getSimpleName() + " at " + a.x + "," + a.y + " " + a.w + "x" + a.h
						+ " overlaps " + b.getClass().getSimpleName() + " at " + b.x + "," + b.y + " " + b.w + "x" + b.h);
			}
		}
	}

	/** The page's own controls: not the sidebar, the scroll bar's grab area or an open menu. */
	@SuppressWarnings("unchecked")
	private static List<Widget> content(Page page) throws Exception {
		List<Widget> out = new ArrayList<>();
		for (Widget w : (List<Widget>) field(Page.class, "widgets").get(page)) {
			if (w.chrome || w instanceof Popup || w.getClass().getName().contains(".ui.Scroll")) continue;
			out.add(w);
		}
		return out;
	}

	private static Field field(Class<?> type, String name) throws Exception {
		Field field = type.getDeclaredField(name);
		field.setAccessible(true);
		return field;
	}
}
