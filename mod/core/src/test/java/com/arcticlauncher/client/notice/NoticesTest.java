package com.arcticlauncher.client.notice;

import static org.junit.jupiter.api.Assertions.*;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class NoticesTest {
	@Test
	void f1HidesInGameNoticesWhileTheirDisplayTimersRun() throws Exception {
		Field platformField = field(ArcticClient.class, "platform");
		Field configField = field(ArcticClient.class, "config");
		Object previousPlatform = platformField.get(null);
		Object previousConfig = configField.get(null);
		boolean previousFancy = Draw.fancy;
		Object launcherNotice = field(ArcticClient.class, "LAUNCHER_NOTICE").get(null);
		Field pending = field(launcherNotice.getClass(), "pending");
		boolean previousPending = pending.getBoolean(launcherNotice);
		@SuppressWarnings("unchecked")
		List<Notices.Notice> queue = (List<Notices.Notice>) field(Notices.class, "QUEUE").get(null);
		List<Notices.Notice> previousQueue = new ArrayList<>(queue);
		AtomicBoolean f1 = new AtomicBoolean(true);
		AtomicBoolean copied = new AtomicBoolean();
		List<String> drawn = new ArrayList<>();
		try {
			platformField.set(null, Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class},
					(proxy, method, args) -> {
						switch (method.getName()) {
							case "inWorld": return true;
							case "hudHidden": return true; // F3 stays on throughout.
							case "guiHidden": return f1.get();
							case "toastsBottom": return 0;
							default: throw new AssertionError(method.getName());
						}
					}));
			configField.set(null, new ClientConfig());
			pending.setBoolean(launcherNotice, false);
			queue.clear();
			Notices.post("Screenshot saved", "shot.png", "look:shot", 160, 90, "Copy", () -> copied.set(true));
			Notices.Notice screenshot = queue.get(0);
			Gfx gfx = recordingGfx(drawn);

			ArcticClient.renderHud(gfx);
			assertTrue(ArcticClient.renderCrosshair(gfx));
			assertTrue(drawn.isEmpty());
			Notices.ageWhileHidden();
			long started = screenshot.shownAt;
			assertTrue(started > 0);

			// The title screen can still draw notifications while F1 is on.
			ArcticClient.renderTitleNotices(gfx);
			assertTrue(drawn.contains("look:shot"));
			int[] button = screenshot.button;
			Notices.ageWhileHidden();
			assertFalse(Notices.click(button[0], button[1]));
			assertFalse(copied.get());

			f1.set(false);
			drawn.clear();
			ArcticClient.renderHud(gfx);
			assertTrue(drawn.contains("Screenshot saved"));
			assertTrue(drawn.contains("look:shot"));
			assertEquals(started, screenshot.shownAt);
			assertTrue(Notices.click(screenshot.button[0], screenshot.button[1]));
			assertTrue(copied.get());

			screenshot.shownAt -= screenshot.showMs() + 1000;
			Notices.ageWhileHidden();
			assertTrue(queue.isEmpty());
		} finally {
			queue.clear();
			queue.addAll(previousQueue);
			pending.setBoolean(launcherNotice, previousPending);
			Draw.fancy = previousFancy;
			configField.set(null, previousConfig);
			platformField.set(null, previousPlatform);
		}
	}

	private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
		Field field = type.getDeclaredField(name);
		field.setAccessible(true);
		return field;
	}

	private static Gfx recordingGfx(List<String> drawn) {
		return (Gfx) Proxy.newProxyInstance(Gfx.class.getClassLoader(), new Class<?>[] {Gfx.class}, (proxy, method, args) -> {
			switch (method.getName()) {
				case "width": return 320;
				case "pixelScale": return 1f;
				case "textWidth": return ((String) args[0]).length() * 6;
				case "text":
				case "texture": drawn.add((String) args[0]); return null;
				default: return method.getReturnType() == boolean.class ? false : null;
			}
		});
	}
}
