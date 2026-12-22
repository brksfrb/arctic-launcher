package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.*;
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PersistentChatTest {
	@TempDir Path dir;
	private Field configField;
	private Field platformField;
	private Object oldConfig;
	private Object oldPlatform;
	private ClientConfig config;
	private final List<String> warnings = new ArrayList<String>();

	@BeforeEach void setup() throws Exception {
		// The chat's own markers ("previous session", ...) are Arctic text: English, as in the game.
		com.arcticlauncher.client.Lang.init(null, "en");
		configField = ArcticClient.class.getDeclaredField("config");
		platformField = ArcticClient.class.getDeclaredField("platform");
		configField.setAccessible(true);
		platformField.setAccessible(true);
		oldConfig = configField.get(null);
		oldPlatform = platformField.get(null);
		config = new ClientConfig();
		configField.set(null, config);
		platformField.set(null, Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[]{Platform.class},
				(proxy, method, args) -> {
					if (method.getName().equals("log") && Boolean.TRUE.equals(args[0])) {
						warnings.add((String) args[1]);
					}
					return null;
				}));
	}

	@AfterEach void teardown() throws Exception {
		configField.set(null, oldConfig);
		platformField.set(null, oldPlatform);
	}

	private static final class View implements PersistentChat.View {
		final List<String> messages = new ArrayList<String>();
		final List<Long> times = new ArrayList<Long>();
		final List<String> sent = new ArrayList<String>();
		public void message(String text, long time) { messages.add(text); times.add(time); }
		public void sent(String text, int index) { sent.add(index, text); }
	}

	private PersistentChat open() { return new PersistentChat(dir.toFile()); }

	private static List<String> real(List<String> lines) {
		List<String> out = new ArrayList<String>();
		for (String l : lines) { if (!l.startsWith("§8")) out.add(l); }
		return out;
	}

	private static List<String> texts(List<PersistentChat.Entry> entries) {
		List<String> out = new ArrayList<String>();
		for (PersistentChat.Entry e : entries) { if (!e.separator) out.add(e.text); }
		return out;
	}

	private java.io.File[] logs() { return dir.resolve("chat-history").toFile().listFiles(); }

	@Test void hudLimitSaturatesWithTheVanillaBase() {
		int duringReplay = PersistentChat.historyLimit(100, true, 10_000, 300);
		assertEquals(PersistentChat.MAX_HUD_LINES, duringReplay);
		int overflow = PersistentChat.historyLimit(100, false, Integer.MAX_VALUE, Integer.MAX_VALUE);
		assertEquals(PersistentChat.MAX_HUD_LINES, overflow);
		assertEquals(1, PersistentChat.historyLimit(100, false, Integer.MIN_VALUE, -1));
		assertEquals(10_300, PersistentChat.historyLimit(100, false, 10_000, 300));
	}

	@Test void hudLimitUsesTheOtherModsBaseAndReservesRoomForPaging() {
		assertEquals(16_384, PersistentChat.historyLimit(16_384, false, 200, 0));
		assertEquals(16_684, PersistentChat.historyLimit(16_384, false, 200, 300));
		assertEquals(PersistentChat.MAX_HUD_LINES, PersistentChat.historyLimit(16_384, true, 200, 300));

		assertEquals(65_836, PersistentChat.historyLimit(65_536, false, 200, 300));
		assertEquals(Integer.MAX_VALUE, PersistentChat.historyLimit(Integer.MAX_VALUE, true, 200, 300));
	}

	@Test void hudFailureStopsRestoreWithoutRetryingOrDisablingArchiving() {
		PersistentChat first = open();
		first.restore(new View());
		for (int i = 0; i <= PersistentChat.START_PAGE; i++) {
			first.message("old " + i);
		}
		first.flush();

		PersistentChat next = open();
		next.restore(new PersistentChat.View() {
			public void message(String text, long time) { throw new NoSuchElementException(); }
			public void sent(String text, int index) {}
		});
		assertFalse(next.restoring());
		assertEquals(0L, next.restoringTime());
		assertFalse(next.hasOlder());
		View retry = new View();
		next.restore(retry);
		assertTrue(retry.messages.isEmpty());
		assertEquals(1, warnings.size());

		next.message("new session");
		next.flush();
		View restart = new View();
		open().restore(restart);
		assertTrue(restart.messages.contains("new session"));
	}

	@Test void localizedChatMetadataSurvivesRestartAndPaging() {
		PersistentChat first = open();
		first.restore(new View());
		String line = "Steve te murmure « hola »";
		int start = line.indexOf("hola");
		first.message("§7" + line, new ChatTranslate.Source("Steve", start, start + 4));
		first.message("À Steve: hola", ChatTranslate.Source.OUTGOING);
		first.message("old format");
		first.message("§7Steve vous chuchote : §ahola");
		first.flush();
		PersistentChat next = open();
		List<ChatTranslate.Source> sources = new ArrayList<>();
		PersistentChat.View view = new PersistentChat.View() {
			public void message(String text, long time) {
				if (time > 0) sources.add(next.restoringSource());
			}
			public void sent(String text, int index) {}
		};
		next.restore(view);
		assertEquals(4, sources.size());
		assertEquals("Steve", sources.get(0).sender);
		assertEquals("hola", line.substring(sources.get(0).start, sources.get(0).end));
		assertFalse(ChatTranslate.fromOther(line, sources.get(0), "Steve"));
		assertSame(ChatTranslate.Source.OUTGOING, sources.get(1));
		assertNull(sources.get(2));
		assertEquals("Steve", sources.get(3).sender);
		assertEquals("hola", "Steve vous chuchote : hola".substring(sources.get(3).start, sources.get(3).end));
		assertNull(next.restoringSource());
		next.replay(java.util.Arrays.asList(new PersistentChat.Entry(1, null, line, false, sources.get(0)),
				new PersistentChat.Entry(2, null, "Vous chuchotez à Steve : hola", false)), view);
		assertSame(sources.get(0), sources.get(4));
		assertSame(ChatTranslate.Source.OUTGOING, sources.get(5));
		assertNull(next.restoringSource());
	}

	@Test void restartRestoresMessagesWithTimesAndSentHistoryWithoutRearchiving() throws Exception {
		PersistentChat first = open();
		first.restore(new View());
		first.message("§aHello café 世界");
		first.sent("/say hello");
		first.sent("/say hello");
		first.flush();
		assertFalse(Files.exists(dir.resolve("arctic-chat-history.json")));
		long size = 0;
		for (java.io.File f : logs()) size += f.length();
		PersistentChat second = open();
		View view = new View();
		second.restore(view);
		assertEquals("§aHello café 世界", real(view.messages).get(0));
		assertTrue(view.times.get(view.messages.indexOf("§aHello café 世界")) > 1_000_000_000_000L);
		assertTrue(view.messages.get(view.messages.size() - 1).contains("previous session"));
		assertEquals(0L, (long) view.times.get(view.times.size() - 1));
		assertEquals(java.util.Arrays.asList("/say hello"), view.sent);
		second.restore(view);
		second.flush();
		long after = 0;
		for (java.io.File f : logs()) after += f.length();
		assertEquals(size, after);
		View other = new View();
		new PersistentChat(dir.resolve("other").toFile()).restore(other);
		assertTrue(other.messages.isEmpty());
	}

	@Test void disabledDoesNotReadRestoreOrWriteAndCanBeEnabledLater() throws Exception {
		PersistentChat history = open();
		history.restore(new View());
		history.message("saved");
		history.flush();
		config.chatPersistent = false;
		history.message("not saved");
		history.sent("not saved");
		history.flush();
		PersistentChat restart = open();
		View view = new View();
		restart.restore(view);
		assertTrue(view.messages.isEmpty());
		config.chatPersistent = true;
		restart.restore(view);
		assertEquals("saved", real(view.messages).get(0));
		assertEquals(0, view.sent.size());
	}

	@Test void keepsEverythingAndPagesOlderLinesBackwardsFromDisk() throws Exception {
		PersistentChat history = open();
		history.restore(new View());
		int total = PersistentChat.START_PAGE * 3 + 17;
		for (int i = 0; i < total; i++) {
			history.message("line " + i);
			history.sent("sent " + i);
		}
		history.flush();
		PersistentChat next = open();
		View view = new View();
		next.restore(view);
		assertEquals(PersistentChat.START_PAGE, real(view.messages).size());
		assertEquals("line " + (total - PersistentChat.START_PAGE), real(view.messages).get(0));
		assertEquals("line " + (total - 1), real(view.messages).get(PersistentChat.START_PAGE - 1));
		assertEquals(PersistentChat.SENT_START_PAGE, view.sent.size());
		assertEquals("sent " + (total - 1), view.sent.get(view.sent.size() - 1));
		assertTrue(next.hasOlder());
		int expectedFirst = total - PersistentChat.START_PAGE;
		List<String> all = new ArrayList<String>();
		while (next.hasOlder()) {
			List<String> page = texts(next.olderMessages(PersistentChat.START_PAGE));
			assertFalse(page.isEmpty());
			all.addAll(0, page);
		}
		assertEquals(expectedFirst, all.size());
		for (int i = 0; i < all.size(); i++) assertEquals("line " + i, all.get(i));
		assertTrue(next.olderMessages(10).isEmpty());
		List<String> sentAll = new ArrayList<String>();
		while (next.hasOlderSent()) sentAll.addAll(0, next.olderSent(50));
		assertEquals(total - PersistentChat.SENT_START_PAGE, sentAll.size());
		assertEquals("sent 0", sentAll.get(0));
	}

	@Test void sentHistoryDedupesConsecutiveOnlyAcrossRestartsToo() throws Exception {
		PersistentChat a = open();
		a.restore(new View());
		for (String s : new String[] {"a", "a", "b", "a", "a"}) a.sent(s);
		a.flush();
		PersistentChat b = open();
		View v = new View();
		b.restore(v);
		assertEquals(java.util.Arrays.asList("a", "b", "a"), v.sent);
		b.sent("a");
		b.sent("c");
		b.flush();
		View w = new View();
		open().restore(w);
		assertEquals(java.util.Arrays.asList("a", "b", "a", "c"), w.sent);
	}

	@Test void tornLastLineFromAHardKillIsSkippedAndFencedOff() throws Exception {
		PersistentChat a = open();
		a.restore(new View());
		a.message("one");
		a.message("two");
		a.flush();
		java.io.File file = logs()[0];
		Files.write(file.toPath(), "{\"t\":1731000000000,\"m\":\"tor".getBytes(java.nio.charset.StandardCharsets.UTF_8),
				java.nio.file.StandardOpenOption.APPEND);
		PersistentChat b = open();
		View v = new View();
		b.restore(v);
		assertEquals(java.util.Arrays.asList("one", "two"), real(v.messages).subList(0, 2));
		b.message("three");
		b.flush();
		View w = new View();
		open().restore(w);
		assertEquals(java.util.Arrays.asList("one", "two", "three"), real(w.messages).subList(0, 3));
		assertEquals(3, real(w.messages).size());
	}

	@Test void damagedFilesDoNotBreakChat() throws Exception {
		Files.createDirectories(dir.resolve("chat-history"));
		Files.write(dir.resolve("chat-history").resolve("chat-2026-01.jsonl"), "{broken\n\u0000\u0000\nnot json\n[1]\n{\"m\":5}\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
		PersistentChat damaged = open();
		View view = new View();
		damaged.restore(view);
		assertTrue(real(view.messages).isEmpty());
		damaged.message("new session");
		damaged.flush();
		View recovered = new View();
		open().restore(recovered);
		assertEquals("new session", real(recovered.messages).get(0));
	}

	@Test void migratesTheOldTrimmedArchiveLosslessly() throws Exception {
		StringBuilder json = new StringBuilder("{\"messages\":[");
		List<String> messages = new ArrayList<String>();
		for (int i = 0; i < 300; i++) {
			String m = i % 3 == 0 ? "§a§#ff8800line \"" + i + "\" café 世界\nnext" : "line " + i;
			messages.add(m);
			json.append(i > 0 ? "," : "").append(new com.google.gson.Gson().toJson(m));
		}
		json.append("],\"sent\":[\"/a\",\"/b\",\"/a\"]}");
		Files.write(dir.resolve("arctic-chat-history.json"), json.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
		PersistentChat first = open();
		View view = new View();
		first.restore(view);
		assertFalse(Files.exists(dir.resolve("arctic-chat-history.json")));
		assertTrue(Files.exists(dir.resolve("arctic-chat-history.json.migrated")));
		assertEquals(messages, real(view.messages));
		assertEquals(java.util.Arrays.asList("/a", "/b", "/a"), view.sent);
		// A new session after the migration stays after the old lines.
		first.message("fresh");
		first.flush();
		View again = new View();
		open().restore(again);
		List<String> expected = new ArrayList<String>(messages);
		expected.add("fresh");
		assertEquals(expected.subList(expected.size() - PersistentChat.START_PAGE, expected.size()), real(again.messages));
	}

	@Test void interruptedMigrationIsFinishedWithoutDuplicates() throws Exception {
		Files.write(dir.resolve("arctic-chat-history.json"), "{\"messages\":[\"x\",\"y\"],\"sent\":[]}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
		open().restore(new View());
		// Crash after the log was written but before the old file was moved aside.
		Files.copy(dir.resolve("arctic-chat-history.json.migrated"), dir.resolve("arctic-chat-history.json"));
		Files.delete(dir.resolve("arctic-chat-history.json.migrated"));
		View view = new View();
		open().restore(view);
		assertEquals(java.util.Arrays.asList("x", "y"), real(view.messages));
		assertFalse(Files.exists(dir.resolve("arctic-chat-history.json")));
	}

	@Test void unreadableOldArchiveIsLeftUntouched() throws Exception {
		Files.write(dir.resolve("arctic-chat-history.json"), "{broken".getBytes(java.nio.charset.StandardCharsets.UTF_8));
		View view = new View();
		open().restore(view);
		assertTrue(view.messages.isEmpty());
		assertTrue(Files.exists(dir.resolve("arctic-chat-history.json")));
	}

	@Test void clearRemovesEverythingAndLaterChatIsSavedAgain() throws Exception {
		PersistentChat a = open();
		a.restore(new View());
		a.message("old");
		a.sent("/old");
		a.flush();
		assertTrue(a.hasSaved());
		assertTrue(a.clear() >= 2);
		assertFalse(a.hasSaved());
		a.message("after");
		a.sent("/old");
		a.flush();
		View v = new View();
		open().restore(v);
		assertEquals(java.util.Arrays.asList("after"), real(v.messages));
		assertEquals(java.util.Arrays.asList("/old"), v.sent);
	}

	@Test void gameClearPagesFromNewestSavedChatAndSentHistory() throws Exception {
		Path logDir = Files.createDirectories(dir.resolve("chat-history"));
		Path previous = logDir.resolve("chat-2023-11.jsonl");
		Files.write(previous, ("{\"t\":1700000000000,\"m\":\"older\"}\n"
				+ "{\"t\":1700000001000,\"m\":\"newer\"}\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
		PersistentChat h = open();
		h.restore(new View());
		assertFalse(h.hasOlder());
		h.message("first this session");
		h.message("second this session");
		h.sent("/this-session");

		h.resetAfterGameClear();

		assertTrue(Files.exists(previous));
		assertEquals(3, logs().length);
		assertTrue(h.hasOlder());
		assertEquals(java.util.Arrays.asList("first this session", "second this session"), texts(h.olderMessages(2)));
		assertTrue(h.hasOlder());
		assertEquals(java.util.Arrays.asList("older", "newer"), texts(h.olderMessages(2)));
		assertFalse(h.hasOlder());
		assertTrue(h.hasOlderSent());
		assertEquals(java.util.Collections.singletonList("/this-session"), h.olderSent(1));
		assertEquals(3, h.clear());
		assertFalse(h.hasSaved());
		assertFalse(h.hasOlder());
		assertFalse(h.hasOlderSent());
	}

	@Test void dateLinesSeparateDaysAcrossPagesAfterGameClear() throws Exception {
		Files.createDirectories(dir.resolve("chat-history"));
		StringBuilder out = new StringBuilder();
		long day = 24L * 3600 * 1000;
		long base = 1_700_000_000_000L;
		for (int i = 0; i < 6; i++) out.append("{\"t\":" + (base + i * day) + ",\"m\":\"d" + i + "\"}\n");
		Files.write(dir.resolve("chat-history").resolve("chat-2023-11.jsonl"), out.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
		PersistentChat h = open();
		View v = new View();
		h.restore(v);
		long dates = 0;
		for (String m : v.messages) if (m.startsWith("§8────") && m.matches("§8──── \\d{4}-\\d\\d-\\d\\d ────")) dates++;
		assertEquals(6, dates);
		assertEquals(0, h.olderMessages(10).size());
		h.resetAfterGameClear();
		assertTrue(h.hasOlder());
		List<PersistentChat.Entry> latest = h.olderMessages(2);
		assertEquals(java.util.Arrays.asList("d4", "d5"), texts(latest));
		List<PersistentChat.Entry> earlier = h.olderMessages(4);
		assertEquals(java.util.Arrays.asList("d0", "d1", "d2", "d3"), texts(earlier));
		assertFalse(h.hasOlder());
		View paged = new View();
		h.replay(earlier, paged);
		h.replay(latest, paged);
		assertEquals(v.messages.subList(0, v.messages.size() - 1), paged.messages);
	}

	@Test void millionLineLogStartsFastAndPagesToTheOldestLine() throws Exception {
		java.nio.file.Path logDir = Files.createDirectories(dir.resolve("chat-history"));
		long start = 1_700_000_000_000L;
		int lines = 1_000_000;
		int perFile = 250_000;
		for (int f = 0; f < lines / perFile; f++) {
			try (java.io.BufferedWriter w = Files.newBufferedWriter(logDir.resolve(String.format("chat-2023-%02d.jsonl", f + 1)))) {
				for (int i = 0; i < perFile; i++) {
					int n = f * perFile + i;
					w.write("{\"t\":" + (start + n * 1000L) + ",\"s\":\"mc.example.net\",\"m\":\"§7line " + n + " some chat text to be realistic\"}\n");
				}
			}
		}
		long begin = System.nanoTime();
		PersistentChat h = open();
		h.maxLoaded = Integer.MAX_VALUE; // reading only: the game-memory limit is tested separately
		View v = new View();
		h.restore(v);
		long millis = (System.nanoTime() - begin) / 1_000_000;
		assertEquals("§7line " + (lines - 1) + " some chat text to be realistic", real(v.messages).get(real(v.messages).size() - 1));
		assertTrue(millis < 1000, "startup took " + millis + " ms");
		int count = real(v.messages).size();
		begin = System.nanoTime();
		while (h.hasOlder()) {
			List<String> page = texts(h.olderMessages(500));
			count += page.size();
		}
		assertEquals(lines, count);
		System.out.println("PersistentChat 1M: start " + millis + " ms, page all " + (System.nanoTime() - begin) / 1_000_000 + " ms");
	}

	@Test void pagingStopsAtTheLoadLimitWithAMarker() throws Exception {
		PersistentChat a = open();
		a.restore(new View());
		for (int i = 0; i < 1000; i++) a.message("line " + i);
		a.flush();
		PersistentChat b = open();
		b.maxLoaded = 450;
		b.restore(new View());
		List<PersistentChat.Entry> page = b.olderMessages(300);
		assertFalse(b.hasOlder());
		assertTrue(page.get(0).separator && page.get(0).text.contains("not loaded"));
		assertTrue(b.olderMessages(300).isEmpty());
		assertTrue(texts(page).size() <= 150);
	}
	@Test void readingAheadRestoresTheSameLines() throws Exception {
		PersistentChat first = open();
		first.restore(new View());
		for (int i = 0; i < 40; i++) first.message("line " + i);
		first.sent("/one");
		first.sent("/two");
		first.flush();
		View direct = new View();
		open().restore(direct);
		PersistentChat ahead = open();
		ahead.readAhead();
		// The read runs on its own thread; restore waits for it (or reads itself if it hasn't started).
		View early = new View();
		ahead.restore(early);
		assertEquals(direct.messages, early.messages);
		assertEquals(direct.sent, early.sent);
		assertEquals(40, real(early.messages).size());
		// Read ahead, but off by the time the chat is shown: nothing restored.
		config.chatPersistent = false;
		PersistentChat off = open();
		off.readAhead();
		View none = new View();
		off.restore(none);
		assertTrue(none.messages.isEmpty());
	}
	@Test void restoreStepHandsOverInBatchesNewestFirstWithoutWaitingForTheRead() throws Exception {
		PersistentChat first = open();
		first.restore(new View());
		int total = PersistentChat.START_PAGE + 50;
		for (int i = 0; i < total; i++) first.message("line " + i);
		first.sent("/one");
		first.flush();
		View direct = new View();
		open().restore(direct);

		PersistentChat next = open();
		View view = new View();
		int steps = 0;
		long deadline = System.currentTimeMillis() + 10_000;
		boolean more = true;
		while (more) {
			int before = view.messages.size();
			more = next.restoreStep(view);
			assertTrue(view.messages.size() - before <= PersistentChat.REPLAY_BATCH);
			if (view.messages.size() > before) steps++;
			assertTrue(System.currentTimeMillis() < deadline);
		}
		// START_PAGE lines + the session divider, in batches.
		assertEquals(2, steps);
		assertFalse(next.restoreStep(view));
		// Batches arrive newest first: the first one ends with the session divider.
		List<String> batches = view.messages;
		assertEquals(direct.sent, view.sent);
		assertEquals(direct.messages.size(), batches.size());
		List<String> rebuilt = new java.util.ArrayList<String>(batches.subList(PersistentChat.REPLAY_BATCH, batches.size()));
		rebuilt.addAll(batches.subList(0, PersistentChat.REPLAY_BATCH));
		assertEquals(direct.messages, rebuilt);
		assertFalse(next.restoring());
		assertTrue(next.hasOlder());
	}

	@Test void restoreStepDoesNotBlockWhileTheStartPageIsStillBeingRead() throws Exception {
		PersistentChat first = open();
		first.restore(new View());
		first.message("old");
		first.flush();
		PersistentChat next = open();
		java.lang.reflect.Field f = PersistentChat.class.getDeclaredField("readLock");
		f.setAccessible(true);
		Object lock = f.get(next);
		View view = new View();
		final boolean[] more = new boolean[1];
		Thread holder = new Thread(() -> {
			synchronized (lock) {
				// The start read holds this lock; the render thread's calls must not wait for it.
				try {
					Thread t = new Thread(() -> {
						more[0] = next.restoreStep(view);
						next.message("while reading");
						next.restoring();
						next.restoringTime();
					});
					t.start();
					t.join(5000);
					assertFalse(t.isAlive());
				} catch (InterruptedException e) {
					throw new RuntimeException(e);
				}
			}
		});
		holder.start();
		holder.join(10_000);
		assertTrue(more[0]);
		assertTrue(view.messages.isEmpty());
		// Once the read finishes the next frame hands the lines over.
		long deadline = System.currentTimeMillis() + 10_000;
		while (next.restoreStep(view) && System.currentTimeMillis() < deadline) Thread.sleep(5);
		assertTrue(real(view.messages).contains("old"));
		assertFalse(real(view.messages).contains("while reading"));
	}

	private PersistentChat withSavedLines(int count) throws Exception {
		PersistentChat first = open();
		first.restore(new View());
		for (int i = 0; i < count; i++) first.message("old " + i);
		first.sent("/old-sent");
		first.flush();
		return open();
	}

	private static void awaitStart(PersistentChat h) throws Exception {
		java.lang.reflect.Field f = PersistentChat.class.getDeclaredField("start");
		f.setAccessible(true);
		long deadline = System.currentTimeMillis() + 10_000;
		while (f.get(h) == null && System.currentTimeMillis() < deadline) Thread.sleep(5);
		assertNotNull(f.get(h));
	}

	@Test void linesArrivingBeforeTheCursorsOpenAreSavedAndNotReplayed() throws Exception {
		PersistentChat next = withSavedLines(3);
		// Nothing has been read yet: the cursors are not open.
		next.message("early chat");
		next.sent("/early-sent");
		next.restoreStep(new View());
		awaitStart(next);
		View view = new View();
		while (next.restoreStep(view)) { /* until done */ }
		assertFalse(real(view.messages).contains("early chat"));
		assertFalse(view.sent.contains("/early-sent"));
		next.flush();
		View after = new View();
		open().restore(after);
		assertEquals(java.util.Arrays.asList("old 0", "old 1", "old 2", "early chat"), real(after.messages));
		assertEquals(java.util.Arrays.asList("/old-sent", "/early-sent"), after.sent);
	}

	@Test void clearDropsLinesQueuedBeforeTheCursorsOpened() throws Exception {
		PersistentChat dropped = withSavedLines(1);
		dropped.message("before clear");
		assertTrue(dropped.clear() > 0);
		dropped.restore(new View());
		dropped.flush();
		View none = new View();
		open().restore(none);
		assertFalse(real(none.messages).contains("before clear"));
	}

	@Test void aClearDuringReplayStopsItAndNothingOldReturns() throws Exception {
		PersistentChat next = withSavedLines(PersistentChat.START_PAGE + 50);
		View view = new View();
		
		long deadline = System.currentTimeMillis() + 10_000;
		while (view.messages.isEmpty() && System.currentTimeMillis() < deadline) {
			next.restoreStep(view);
			Thread.sleep(5);
		}
		int handed = view.messages.size();
		assertTrue(handed > 0 && handed <= PersistentChat.REPLAY_BATCH);
		next.resetAfterGameClear();
		assertFalse(next.restoreStep(view));
		assertEquals(handed, view.messages.size());
		// Saved chat is still on disk and pages in on demand, from the newest line.
		assertTrue(next.hasOlder());
		assertEquals("old " + (PersistentChat.START_PAGE + 49), texts(next.olderMessages(1)).get(0));
		// New lines are still saved.
		next.message("after clear");
		next.flush();
		View again = new View();
		open().restore(again);
		assertTrue(real(again.messages).contains("after clear"));
	}

	@Test void aClearBeforeTheReplayBeginsLeavesTheReplayAlone() throws Exception {
		// The game clears chat at startup and on joining, before the first frame with the HUD: the saved
		// lines must still come back afterwards.
		PersistentChat next = withSavedLines(5);
		next.resetAfterGameClear();
		next.readAhead();
		awaitStart(next);
		next.resetAfterGameClear();
		View view = new View();
		long deadline = System.currentTimeMillis() + 10_000;
		while (next.restoreStep(view) && System.currentTimeMillis() < deadline) Thread.sleep(5);
		assertEquals(5, real(view.messages).size());
		assertEquals(java.util.Arrays.asList("/old-sent"), view.sent);
	}

	@Test void aSecondReadAheadMidReplayDoesNotDuplicateLines() throws Exception {
		PersistentChat next = withSavedLines(PersistentChat.START_PAGE + 50);
		View view = new View();
		long deadline = System.currentTimeMillis() + 10_000;
		while (view.messages.isEmpty() && System.currentTimeMillis() < deadline) {
			next.restoreStep(view);
			Thread.sleep(5);
		}
		// Mid-replay: more is pending.
		next.readAhead();
		Thread.sleep(200);
		java.lang.reflect.Field f = PersistentChat.class.getDeclaredField("start");
		f.setAccessible(true);
		assertNull(f.get(next));
		while (next.restoreStep(view)) { /* until done */ }
		View direct = new View();
		open().restore(direct);
		assertEquals(direct.messages.size(), view.messages.size());
		assertEquals(direct.sent, view.sent);
	}

	@Test void sendsMadeBeforeTheReadFinishesStayNewerThanSavedOnes() throws Exception {
		PersistentChat next = withSavedLines(2);
		View view = new View();
		// The player sends before the background read is done; the game adds it to the up-arrow history at once.
		next.sent("/live");
		view.sent.add("/live");
		long deadline = System.currentTimeMillis() + 10_000;
		while (next.restoreStep(view) && System.currentTimeMillis() < deadline) Thread.sleep(5);
		assertEquals(java.util.Arrays.asList("/old-sent", "/live"), view.sent);
	}

	@Test void severalSavedSendsKeepTheirOrderBelowALiveOne() throws Exception {
		PersistentChat first = open();
		first.restore(new View());
		first.sent("/a");
		first.sent("/b");
		first.sent("/c");
		first.flush();
		PersistentChat next = open();
		View view = new View();
		view.sent.add("/live");
		long deadline = System.currentTimeMillis() + 10_000;
		while (next.restoreStep(view) && System.currentTimeMillis() < deadline) Thread.sleep(5);
		assertEquals(java.util.Arrays.asList("/a", "/b", "/c", "/live"), view.sent);
	}

	@Test void aClearMidReplayEndsItAndLaterLinesAreNotReplayed() throws Exception {
		PersistentChat next = withSavedLines(PersistentChat.START_PAGE + 50);
		View view = new View();
		long deadline = System.currentTimeMillis() + 10_000;
		while (view.messages.isEmpty() && System.currentTimeMillis() < deadline) {
			next.restoreStep(view);
			Thread.sleep(5);
		}
		int handed = view.messages.size();
		assertTrue(next.clear() > 0);
		next.message("after clear");
		assertFalse(next.restoreStep(view));
		assertEquals(handed, view.messages.size());
		next.flush();
		View again = new View();
		open().restore(again);
		assertEquals(java.util.Arrays.asList("after clear"), real(again.messages));
	}

	@Test void earlyQueueIsBoundedByBytesAndWarnsOnce() throws Exception {
		PersistentChat next = withSavedLines(1);
		next.maxEarlyBytes = 4 * 1024;
		char[] fill = new char[1000]; java.util.Arrays.fill(fill, (char) 120); String big = new String(fill);
		for (int i = 0; i < 10; i++) next.message(big + i);
		View view = new View();
		long deadline = System.currentTimeMillis() + 10_000;
		while (next.restoreStep(view) && System.currentTimeMillis() < deadline) Thread.sleep(5);
		next.flush();
		View after = new View();
		open().restore(after);
		int kept = real(after.messages).size() - 1;
		assertTrue(kept > 0 && kept < 10, "kept " + kept);
		long warns = warnings.stream().filter(w -> w.contains("too many lines")).count();
		assertEquals(1, warns);
		assertTrue(warnings.stream().anyMatch(w -> w.contains("were not archived")));
	}

	@Test void concurrentReadAheadsStartOneRead() throws Exception {
		PersistentChat next = withSavedLines(1);
		java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
		CountDownLatchHolder gate = new CountDownLatchHolder();
		next.beforeRead = () -> {
			reads.incrementAndGet();
			try { gate.latch.await(5, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException e) { }
		};
		for (int i = 0; i < 5; i++) next.readAhead();
		Thread.sleep(100);
		gate.latch.countDown();
		awaitStart(next);
		next.readAhead();
		Thread.sleep(100);
		assertEquals(1, reads.get());
	}

	@Test void aClearThatLandsBeforeABackgroundReadChecksItsGuardLeavesTheReadWithNothingToDo() throws Exception {
		PersistentChat next = withSavedLines(3);
		java.util.concurrent.atomic.AtomicBoolean cleared = new java.util.concurrent.atomic.AtomicBoolean();
		// The read holds the read lock when the hook runs; the clear (same thread) lands before the read's own guard.
		next.beforeRead = () -> { if (cleared.compareAndSet(false, true)) next.clear(); };
		next.readAhead();
		Thread.sleep(300);
		assertTrue(cleared.get());
		Field start = PersistentChat.class.getDeclaredField("start");
		start.setAccessible(true);
		assertNull(start.get(next), "the read must not hand over lines cleared meanwhile");
		Field restored = PersistentChat.class.getDeclaredField("restored");
		assertTrue(java.lang.reflect.Modifier.isVolatile(restored.getModifiers()));
		View v = new View();
		next.restore(v);
		assertEquals(new ArrayList<String>(), real(v.messages));
		assertFalse(next.hasSaved());
	}

	private static final class CountDownLatchHolder {
		final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
	}

	@Test void aFailingReadGivesUpInsteadOfRetryingEveryFrame() throws Exception {
		PersistentChat next = withSavedLines(2);
		java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
		next.beforeRead = () -> {
			reads.incrementAndGet();
			throw new IllegalStateException("boom");
		};
		next.message("queued while failing");
		View view = new View();
		long deadline = System.currentTimeMillis() + 10_000;
		int frames = 0;
		while (next.restoreStep(view) && System.currentTimeMillis() < deadline) { frames++; Thread.sleep(2); }
		assertEquals(1, reads.get());
		assertTrue(view.messages.isEmpty());
		assertTrue(warnings.stream().anyMatch(w -> w.contains("boom")));
		next.flush();
		View after = new View();
		next.beforeRead = null;
		open().restore(after);
		assertTrue(real(after.messages).contains("queued while failing"));
	}
}
