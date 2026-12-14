package com.arcticlauncher.client.notice;

import static org.junit.jupiter.api.Assertions.*;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.Features;
import com.arcticlauncher.client.feature.ScreenshotFiles;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.looks.Looks;
import com.arcticlauncher.client.replay.ReplayBackend;
import com.arcticlauncher.client.replay.ReplayData;
import com.arcticlauncher.client.replay.ReplayViewer;
import com.arcticlauncher.client.replay.Replays;
import com.arcticlauncher.client.social.Social;
import com.arcticlauncher.client.ui.Page;
import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NoticesTest {
	@TempDir Path dir;
	private Thread gameThread;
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
					case "inWorld":
						assertSame(gameThread, Thread.currentThread());
						return inWorld;
					case "hudHidden": return true; // F3 stays on throughout.
					case "guiHidden":
						assertSame(gameThread, Thread.currentThread());
						return f1;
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
		gameThread = Thread.currentThread();
		ClientConfig config = new ClientConfig();
		config.replayEnabled = false;
		set(ArcticClient.class, null, "platform", platform);
		set(ArcticClient.class, null, "gameThread", gameThread);
		set(ArcticClient.class, null, "gameContext", false);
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
	void arcticPageFollowsF1AndRejectsExpiredClicks() {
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
		assertTrue(Notices.click(screenshot.button[0], screenshot.button[1]));
		assertTrue(copied);
		expire(screenshot);
		assertFalse(Notices.click(screenshot.card[0], screenshot.card[1]));

		Notices.Notice next = screenshot();
		page.render(gfx, 0, 0);
		expire(next);
		copied = false;
		assertFalse(Notices.click(next.button[0], next.button[1]));
		assertFalse(copied);
	}

	@Test
	void titleScreenKeepsMenuNoticesVisibleAfterLeavingTheWorldWithF1() {
		Notices.Notice screenshot = screenshot();
		f1 = true;
		inWorld = false;
		Notices.post("Menu notice", "Ready");
		Notices.Notice menu = queue.get(1);
		ArcticClient.tick(true);
		assertTrue(screenshot.shownAt > 0);
		assertEquals(0, menu.shownAt);

		ArcticClient.renderTitleNotices(gfx);
		assertFalse(drawn.contains("look:shot"));
		assertTrue(drawn.contains("Menu notice"));
		assertTrue(Notices.click(menu.card[0], menu.card[1]));
	}

	@Test
	void screenshotSavedAndWatchedAfterDisconnectStillFollowsF1() throws Exception {
		Social social = new Social(platform, new Looks(platform, ArcticClient.config(), ArcticClient.DEFAULT_SERVER, null));
		set(ArcticClient.class, null, "social", social);
		set(Social.class, social, "screenshotsSeen", 0L);
		f1 = true;
		Consumer<String> callback = ScreenshotFiles.captureCallback(message -> {}, dir.toFile());
		assertTrue(ScreenshotFiles.fromGame(callback));
		Files.createDirectory(social.screenshotsDir().toPath());
		File file = new File(social.screenshotsDir(), "delayed.png");

		inWorld = false;
		ArcticClient.tick(true);
		Notices.post("Menu notice", "Ready");
		Method watch = Social.class.getDeclaredMethod("watchScreenshots");
		watch.setAccessible(true);
		FutureTask<Void> saved = new FutureTask<>(() -> {
			ScreenshotFiles.write(file, temp -> ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", temp),
					ScreenshotFiles.fromGame(callback));
			watch.invoke(social);
			return null;
		});
		new Thread(saved, "screenshot-test-worker").start();
		saved.get(5, TimeUnit.SECONDS);

		assertEquals(file, social.lastScreenshot());
		assertEquals(2, queue.size());
		Notices.Notice screenshot = queue.get(1);
		assertNotNull(screenshot.image);
		Notices.render(gfx, ArcticClient.style()); // Loading or a stock screen.
		ArcticClient.renderTitleNotices(gfx);
		assertFalse(drawn.contains(screenshot.image));
		assertNull(screenshot.card);
		assertNull(screenshot.button);
		assertTrue(drawn.contains("Menu notice"));

		f1 = false;
		ArcticClient.renderTitleNotices(gfx);
		assertTrue(drawn.contains(screenshot.image));
		int[] card = screenshot.card;
		f1 = true;
		assertFalse(Notices.click(card[0], card[1]));
	}

	@Test
	void aBriefF1ToggleLeavesWaitingNoticeTimersUntouched() {
		for (int i = 0; i < 5; i++) {
			Notices.post("Notice " + i, "");
		}
		f1 = true;
		ArcticClient.tick(false);
		page.render(gfx, 0, 0);
		assertTrue(drawn.isEmpty());
		long started = queue.get(0).shownAt;
		assertTrue(started > 0);
		assertEquals(started, queue.get(2).shownAt);
		assertEquals(0, queue.get(3).shownAt);
		assertEquals(0, queue.get(4).shownAt);

		f1 = false;
		page.render(gfx, 0, 0);
		assertFalse(drawn.contains("Notice 3"));
		expire(queue.get(0));
		expire(queue.get(1));
		expire(queue.get(2));
		page.render(gfx, 0, 0);
		assertEquals(2, queue.size());
		assertTrue(drawn.contains("Notice 3"));
		assertTrue(drawn.contains("Notice 4"));
	}

	@Test
	void workerPostsUseTheClientThreadsPublishedContext() throws Exception {
		ArcticClient.tick(false);
		FutureTask<Void> posted = new FutureTask<>(() -> {
			Notices.post("Friend invite", "Join the world");
			return null;
		});
		new Thread(posted, "notice-test-worker").start();
		posted.get(5, TimeUnit.SECONDS);

		inWorld = false;
		f1 = true;
		ArcticClient.renderTitleNotices(gfx);
		assertEquals(1, queue.size());
		assertTrue(drawn.isEmpty());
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
