package com.arcticlauncher.client.notice;

import static org.junit.jupiter.api.Assertions.*;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.Features;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.replay.ReplayBackend;
import com.arcticlauncher.client.replay.ReplayData;
import com.arcticlauncher.client.replay.ReplayViewer;
import com.arcticlauncher.client.replay.Replays;
import com.arcticlauncher.client.ui.Page;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NoticesTest {
	@TempDir Path dir;
	private boolean inWorld = true;
	private boolean f1;
	private boolean copied;
	private final List<String> drawn = new ArrayList<>();
	private final Gfx gfx = recordingGfx(drawn);
	private final Page page = new Page() {
		@Override protected void build() {}
		@Override public boolean ownBackground() { return false; }
	};
	private final Platform platform = (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(),
			new Class<?>[] {Platform.class}, (proxy, method, args) -> {
				switch (method.getName()) {
					case "inWorld": return inWorld;
					case "hudHidden": return true; // F3 stays on throughout.
					case "guiHidden": return f1;
					case "configDir": return dir.resolve("config").toFile();
					case "toastsBottom": return 0;
					default:
						if (method.getReturnType() == boolean.class) return false;
						if (method.getReturnType() == int.class) return 0;
						if (method.getReturnType() == float.class) return 0f;
						return null;
				}
			});

	private final List<Runnable> restore = new ArrayList<>();
	private List<Notices.Notice> queue;

	@BeforeEach
	void setUp() throws Exception {
		ClientConfig config = new ClientConfig();
		config.replayEnabled = false;
		set(ArcticClient.class, null, "platform", platform);
		set(ArcticClient.class, null, "config", config);
		set(ArcticClient.class, null, "features", new Features(platform, config));
		set(Replays.class, null, "platform", platform);
		set(Replays.class, null, "viewer", null);
		Object launcherNotice = field(ArcticClient.class, "LAUNCHER_NOTICE").get(null);
		set(launcherNotice.getClass(), launcherNotice, "pending", false);
		set(Draw.class, null, "fancy", Draw.fancy);
		set(Notices.class, null, "hidden", false);
		@SuppressWarnings("unchecked")
		List<Notices.Notice> notices = (List<Notices.Notice>) field(Notices.class, "QUEUE").get(null);
		queue = notices;
		List<Notices.Notice> previousQueue = new ArrayList<>(queue);
		restore.add(() -> {
			queue.clear();
			queue.addAll(previousQueue);
		});
		queue.clear();
		page.init(320, 240);
	}

	@AfterEach
	void tearDown() {
		for (int i = restore.size() - 1; i >= 0; i--) {
			restore.get(i).run();
		}
	}

	@Test
	void openingScreenWithF1RejectsOldClicksAndAgesNewNotices() {
		Notices.Notice screenshot = screenshot();
		ArcticClient.renderHud(gfx);
		assertTrue(drawn.contains("look:shot"));
		int[] button = screenshot.button;
		int[] card = screenshot.card;
		long started = screenshot.shownAt;

		f1 = true;
		// An ordinary screen opens, and input arrives before the next tick or render.
		assertFalse(Notices.click(button[0], button[1]));
		assertFalse(Notices.click(card[0], card[1]));
		assertFalse(copied);
		assertNull(screenshot.card);
		assertNull(screenshot.button);
		drawn.clear();
		ArcticClient.renderHud(gfx);
		assertTrue(drawn.isEmpty());

		Notices.post("Friend invite", "Join the world");
		Notices.Notice invite = queue.get(1);
		assertEquals(0, invite.shownAt);
		ArcticClient.tick(true);
		assertEquals(started, screenshot.shownAt);
		assertNull(screenshot.card);
		assertNull(screenshot.button);
		assertTrue(invite.shownAt > 0);

		expire(screenshot);
		expire(invite);
		ArcticClient.tick(true);
		f1 = false;
		drawn.clear();
		ArcticClient.renderHud(gfx);
		assertTrue(queue.isEmpty());
		assertTrue(drawn.isEmpty());
	}

	@Test
	void arcticPageFollowsF1AndPreservesNormalClicks() {
		Notices.Notice screenshot = screenshot();
		f1 = true;
		ArcticClient.tick(false);
		long started = screenshot.shownAt;
		assertTrue(started > 0);
		page.render(gfx, 0, 0);
		assertTrue(drawn.isEmpty());

		f1 = false;
		page.render(gfx, 0, 0);
		assertTrue(drawn.contains("look:shot"));
		assertEquals(started, screenshot.shownAt);
		// Main keeps the last drawn hit boxes until the next render.
		expire(screenshot);
		assertTrue(Notices.click(screenshot.button[0], screenshot.button[1]));
		assertTrue(copied);
		assertTrue(Notices.click(screenshot.card[0], screenshot.card[1]));
	}

	@Test
	void loadingAndTitleNoticesFollowCurrentWorldState() {
		Notices.Notice screenshot = screenshot();
		ArcticClient.renderHud(gfx);
		assertNotNull(screenshot.card);
		assertNotNull(screenshot.button);
		drawn.clear();

		f1 = true;
		Notices.render(gfx, ArcticClient.style()); // Loading screen while still in a world.
		assertTrue(drawn.isEmpty());
		assertNull(screenshot.card);
		assertNull(screenshot.button);

		inWorld = false;
		Notices.post("Menu notice", "Ready");
		Notices.Notice menu = queue.get(1);
		Notices.Notice delayed = screenshot();
		ArcticClient.tick(true);
		assertEquals(0, menu.shownAt);

		ArcticClient.renderTitleNotices(gfx);
		assertTrue(drawn.contains("Menu notice"));
		assertTrue(Notices.click(menu.card[0], menu.card[1]));
		assertNotNull(delayed.card); // A screenshot posted after leaving can appear here.
	}

	@Test
	void waitingNoticesStartOnlyWhenASlotOpensWithF1() {
		for (int i = 0; i < 5; i++) {
			Notices.post("Notice " + i, "");
		}
		Notices.Notice fourth = queue.get(3);
		Notices.Notice fifth = queue.get(4);
		f1 = true;
		ArcticClient.tick(true);
		assertTrue(queue.get(2).shownAt > 0);
		assertEquals(0, fourth.shownAt);
		assertEquals(0, fifth.shownAt);

		expire(queue.get(0));
		ArcticClient.tick(true);
		assertTrue(fourth.shownAt > 0);
		assertEquals(0, fifth.shownAt);

		f1 = false;
		page.render(gfx, 0, 0);
		assertTrue(drawn.contains("Notice 3"));
		assertFalse(drawn.contains("Notice 4"));
	}

	@Test
	void arcticPageHidesNoticesDuringAReplayWorldTransition() throws Exception {
		Path file = dir.resolve("test.mcpr");
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file))) {
			zip.putNextEntry(new ZipEntry("metaData.json"));
			zip.write("{\"duration\":1000}".getBytes(StandardCharsets.UTF_8));
			zip.closeEntry();
			zip.putNextEntry(new ZipEntry("recording.tmcpr"));
			zip.closeEntry();
		}
		inWorld = false;
		Notices.post("Menu notice", "Ready");
		f1 = true;
		ReplayBackend backend = (ReplayBackend) Proxy.newProxyInstance(ReplayBackend.class.getClassLoader(),
				new Class<?>[] {ReplayBackend.class}, (proxy, method, args) ->
						method.getReturnType() == boolean.class ? false : null);
		Constructor<ReplayViewer> constructor = ReplayViewer.class.getDeclaredConstructor(ReplayData.class,
				ReplayBackend.class, Platform.class, List.class, Runnable.class);
		constructor.setAccessible(true);
		try (ReplayData data = ReplayData.open(file.toFile(), dir.resolve("cache").toFile())) {
			field(Replays.class, "viewer").set(null,
					constructor.newInstance(data, backend, platform, Collections.emptyList(), (Runnable) () -> {}));
			screenshot();
			page.render(gfx, 0, 0);
			assertTrue(drawn.isEmpty());
		}
	}

	private Notices.Notice screenshot() {
		Notices.post("Screenshot saved", "shot.png", "look:shot", 160, 90, "Copy", () -> copied = true);
		return queue.get(queue.size() - 1);
	}

	private static void expire(Notices.Notice notice) {
		notice.shownAt -= notice.showMs() + 1000;
	}

	private void set(Class<?> type, Object target, String name, Object value) throws ReflectiveOperationException {
		Field field = field(type, name);
		Object previous = field.get(target);
		field.set(target, value);
		restore.add(() -> {
			try {
				field.set(target, previous);
			} catch (IllegalAccessException e) {
				throw new AssertionError(e);
			}
		});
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
