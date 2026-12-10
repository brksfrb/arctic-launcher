package com.arcticlauncher.client.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Style;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Going from one Arctic menu page to the next never draws a blank (fully see-through) frame. */
class PageHandoffTest {
	private Object previousPlatform, previousConfig;
	private float opacity = 1f;
	private float chromeOpacity = -1f;
	private float contentOpacity = -1f;

	@BeforeEach
	void stub() throws Exception {
		previousPlatform = field(ArcticClient.class, "platform").get(null);
		previousConfig = field(ArcticClient.class, "config").get(null);
		ClientConfig config = new ClientConfig();
		config.style = Style.ARCTIC.id;
		field(ArcticClient.class, "config").set(null, config);
		field(ArcticClient.class, "platform").set(null, Proxy.newProxyInstance(Platform.class.getClassLoader(),
				new Class<?>[] {Platform.class}, (proxy, method, args) -> zero(method.getReturnType())));
	}

	@AfterEach
	void restore() throws Exception {
		field(ArcticClient.class, "platform").set(null, previousPlatform);
		field(ArcticClient.class, "config").set(null, previousConfig);
	}

	private final class MenuPage extends Page {
		@Override protected boolean arcticMenuChrome() { return true; }
		@Override protected void build() {}
		@Override protected void drawChrome(Gfx g, Style s) { chromeOpacity = opacity; }
		@Override protected void drawBehind(Gfx g, Style s, int mx, int my) { contentOpacity = opacity; }
	}

	private Gfx gfx() {
		return (Gfx) Proxy.newProxyInstance(Gfx.class.getClassLoader(), new Class<?>[] {Gfx.class}, (proxy, method, args) -> {
			if (method.getName().equals("opacity")) {
				float before = opacity;
				opacity = (Float) args[0];
				return before;
			}
			return zero(method.getReturnType());
		});
	}

	@Test
	void theNextPageKeepsTheFrameSolid() throws Exception {
		MenuPage list = new MenuPage();
		list.init(480, 270);
		list.render(gfx(), 0, 0);
		list.removed();

		MenuPage inner = new MenuPage();
		inner.init(480, 270);
		inner.render(gfx(), 0, 0);
		assertEquals(1f, chromeOpacity, 1e-4, "the frame and sidebar stay solid");
		assertTrue(contentOpacity >= 0.34f, "the new content is never drawn blank: " + contentOpacity);

		// Back to the list kept open: the same, no blank frame.
		inner.removed();
		list.init(480, 270);
		list.render(gfx(), 0, 0);
		assertEquals(1f, chromeOpacity, 1e-4);
		assertTrue(contentOpacity >= 0.34f, "the list comes back without a blank frame: " + contentOpacity);
	}

	@Test
	void openingTheMenuFromTheGameStillFadesIn() throws Exception {
		field(Page.class, "handoffAt").set(null, 0L);
		MenuPage page = new MenuPage();
		page.init(480, 270);
		page.render(gfx(), 0, 0);
		assertTrue(chromeOpacity < 0.1f && contentOpacity < 0.1f, "a fresh menu eases in from clear");
	}

	private static Object zero(Class<?> type) {
		if (type == boolean.class) return false;
		if (type == int.class) return 0;
		if (type == long.class) return 0L;
		if (type == float.class) return 0f;
		if (type == double.class) return 0d;
		if (type == String.class) return "";
		return null;
	}

	private static Field field(Class<?> owner, String name) throws Exception {
		Field field = owner.getDeclaredField(name);
		field.setAccessible(true);
		return field;
	}
}
