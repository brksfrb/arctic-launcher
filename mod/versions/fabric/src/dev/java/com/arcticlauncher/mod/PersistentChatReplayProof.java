package com.arcticlauncher.mod;

import com.arcticlauncher.client.ArcticClient;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.client.Minecraft;

/**
 * Offline dev scene (-Darctic.selftest=persistent-chat-replay): in-game checks of the saved-chat replay.
 * Modes (-Darctic.pcr.mode): seed, join, clear-during, clear-after, early. -Darctic.pcr.keep=true sets chatKeep.
 */
final class PersistentChatReplayProof {
	private static final ScheduledExecutorService TIMER = Executors.newScheduledThreadPool(2, r -> {
		Thread t = new Thread(r, "pcr-proof"); t.setDaemon(true); return t;
	});
	private static final String MODE = System.getProperty("arctic.pcr.mode", "join");
	private static final boolean KEEP = Boolean.getBoolean("arctic.pcr.keep");
	private static final String VERSION = System.getProperty("arctic.pcr.version", "26.3");
	private static final Path OUT = Paths.get(System.getProperty("arctic.pcr.out"));
	private static final Pattern SEED = Pattern.compile("seed (\\d+)");
	private static final List<String> RESULTS = new ArrayList<String>();
	private static boolean failed;
	private static List<Integer> expected = new ArrayList<Integer>();
	private static final CountDownLatch GATE = new CountDownLatch(1);

	private static void later(int millis, Runnable action) {
		TIMER.schedule(() -> Minecraft.getInstance().execute(() -> {
			try { action.run(); } catch (Throwable error) { fail(error); }
		}), millis, TimeUnit.MILLISECONDS);
	}

	static void start() {
		later(8000, () -> {
			try {
				com.arcticlauncher.client.config.ClientConfig c = ArcticClient.config();
				c.chatPersistent = true; c.chatKeep = KEEP; c.chatOff = false;
				expected = expectedSeeds();
				note("at scene start " + state());
				note("config chatKeep=" + KEEP + " mode=" + MODE + " saved-expected-seeds=" + expected.size()
						+ (expected.isEmpty() ? "" : " [" + expected.get(0) + ".." + expected.get(expected.size() - 1) + "]")
						+ " configDir=" + ArcticClient.platform().configDir());
				if (MODE.equals("early")) swapInGatedHistory();
				if (MODE.equals("clear-during")) clearDuring();
				WorldTest.createTestWorld(() -> later(3000, PersistentChatReplayProof::run));
			} catch (Throwable error) { fail(error); }
		});
	}

	private static void swapInGatedHistory() throws Exception {
		Class<?> type = Class.forName("com.arcticlauncher.client.feature.PersistentChat");
		Object fresh = type.getConstructor(File.class).newInstance(ArcticClient.platform().configDir());
		java.lang.reflect.Field hook = type.getDeclaredField("beforeRead");
		hook.setAccessible(true);
		hook.set(fresh, (Runnable) () -> { try { GATE.await(60, TimeUnit.SECONDS); } catch (InterruptedException ignored) { } });
		java.lang.reflect.Field field = ArcticClient.class.getDeclaredField("persistentChat");
		field.setAccessible(true);
		field.set(null, fresh);
		note("swapped in a fresh PersistentChat whose disk read is held at a gate");
	}

	/** Seed numbers in the newest START_PAGE records on disk, oldest first. */
	private static List<Integer> expectedSeeds() throws Exception {
		File dir = new File(ArcticClient.platform().configDir(), "chat-history");
		File[] files = dir.listFiles();
		List<String> records = new ArrayList<String>();
		if (files != null) {
			Arrays.sort(files);
			for (File f : files) {
				if (!f.getName().startsWith("chat-") || !f.getName().endsWith(".jsonl")) continue;
				for (String line : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) records.add(line);
			}
		}
		List<Integer> out = new ArrayList<Integer>();
		for (String line : records.subList(Math.max(0, records.size() - 300), records.size())) {
			Matcher m = SEED.matcher(line);
			if (m.find()) out.add(Integer.parseInt(m.group(1)));
		}
		return out;
	}

	private static int countIn(String glob, String needle) throws Exception {
		File[] files = new File(ArcticClient.platform().configDir(), "chat-history").listFiles();
		int n = 0;
		if (files != null) for (File f : files) {
			if (!f.getName().startsWith(glob)) continue;
			for (String line : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) if (line.contains(needle)) n++;
		}
		return n;
	}

	private static net.minecraft.client.gui.components.ChatComponent chat() {
		//#if MC >= 26.2
		return Minecraft.getInstance().gui.hud.getChat();
		//#else
		return Minecraft.getInstance().gui.getChat();
		//#endif
	}
	private static void add(String text) {
		//#if MC >= 26.1
		chat().addClientSystemMessage(Compat.literal(text));
		//#else
		chat().addMessage(Compat.literal(text));
		//#endif
	}
	private static void sentLine(String text) { chat().addRecentChat(text); }

	/** Texts of every line in the chat (newest first), found by reflection since the runtime names differ. */
	private static List<String> messages() throws Exception {
		Object chat = chat();
		for (java.lang.reflect.Field field : chat.getClass().getDeclaredFields()) {
			if (!List.class.isAssignableFrom(field.getType())) continue;
			field.setAccessible(true);
			List<?> list = (List<?>) field.get(chat);
			List<String> out = new ArrayList<String>();
			for (Object line : list) {
				for (java.lang.reflect.Method method : line.getClass().getMethods()) {
					if (method.getParameterTypes().length == 0 && net.minecraft.network.chat.Component.class.isAssignableFrom(method.getReturnType())) {
						out.add(((net.minecraft.network.chat.Component) method.invoke(line)).getString());
					}
				}
			}
			if (!out.isEmpty()) return out;
		}
		return new ArrayList<String>();
	}

	private static Map<Integer, Integer> seeds() throws Exception {
		Map<Integer, Integer> counts = new TreeMap<Integer, Integer>();
		for (String m : messages()) {
			Matcher x = SEED.matcher(m);
			if (x.find()) { int k = Integer.parseInt(x.group(1)); counts.merge(k, 1, Integer::sum); }
		}
		return counts;
	}

	private static int count(String needle) throws Exception {
		int n = 0;
		for (String m : messages()) if (m.contains(needle)) n++;
		return n;
	}

	private static String state() {
		try {
			Object h = ArcticClient.persistentChat();
			StringBuilder b = new StringBuilder("history[");
			for (String n : new String[] {"restored", "cursorsOpen", "reading", "start", "pending", "loaded", "restoreNanos"}) {
				java.lang.reflect.Field f = h.getClass().getDeclaredField(n);
				f.setAccessible(true);
				Object v = f.get(h);
				if (v instanceof java.util.concurrent.atomic.AtomicBoolean) v = ((java.util.concurrent.atomic.AtomicBoolean) v).get();
				else if (v instanceof List) v = "list" + ((List<?>) v).size();
				else if (n.equals("start") && v != null) v = "set";
				b.append(n).append('=').append(v).append(' ');
			}
			return b.append(']').toString();
		} catch (Throwable e) { return "state? " + e; }
	}

	private static void note(String text) { RESULTS.add("INFO " + text); }

	private static void check(String name, boolean ok, String detail) {
		RESULTS.add((ok ? "PASS " : "FAIL ") + name + ": " + detail);
		if (!ok) failed = true;
	}

	private static String summary(Map<Integer, Integer> s) {
		if (s.isEmpty()) return "none";
		int dup = 0;
		for (int v : s.values()) if (v > 1) dup++;
		return s.size() + " distinct seed lines [" + ((TreeMap<Integer, Integer>) s).firstKey() + ".." + ((TreeMap<Integer, Integer>) s).lastKey() + "], " + dup + " duplicated";
	}

	/** Every expected seed line is in the chat exactly once, and the previous-session divider is there once. */
	private static void restoredOnce(String label) throws Exception {
		Map<Integer, Integer> s = seeds();
		boolean all = true, once = true;
		for (int e : expected) { Integer c = s.get(e); if (c == null) all = false; else if (c != 1) once = false; }
		for (int v : s.values()) if (v != 1) once = false;
		check(label + " saved lines present", all && !expected.isEmpty(), summary(s) + " (expected " + expected.size() + ")");
		check(label + " each shown once", once, summary(s));
		check(label + " previous-session divider", count("previous session") == 1, "count=" + count("previous session"));
	}

	private static void pageUp(String label, int expectedNewest) throws Exception {
		for (int i = 0; i < 400; i++) chat().scrollChat(20);
		Map<Integer, Integer> s = seeds();
		boolean once = true;
		for (int v : s.values()) if (v != 1) once = false;
		check(label + " scroll-up pages saved lines", !s.isEmpty() && s.containsKey(expectedNewest), summary(s) + " newest wanted " + expectedNewest);
		check(label + " paged lines shown once", once, summary(s));
	}

	private static void run() {
		try {
			switch (MODE) {
				case "seed": seed(); break;
				case "join": join(); break;
				case "clear-during": break;
				case "clear-after": clearAfter(); break;
				case "early": early(); break;
				default: throw new IllegalStateException(MODE);
			}
		} catch (Throwable error) { fail(error); }
	}

	private static void seed() throws Exception {
		for (int i = 0; i < 700; i++) add("seed " + i);
		for (int i = 1; i <= 3; i++) sentLine("/seed-sent-" + i);
		later(1500, () -> { ArcticClient.persistentChat().flush(); note("seeded 700 lines + 3 sends"); finish(); });
	}

	private static void join() throws Exception {
		note("at check " + state() + " chat lines=" + messages().size());
		restoredOnce("join:");
		pageUp("join:", expected.get(0) - 1);
		finish();
	}

	private static void clearDuring() throws Exception {
		// Poll every ~3 ms from the timer: the client thread runs the check at the start of a frame, after the
		// previous frame's replay slice, so a partial chat means the replay is in progress.
		final boolean[] fired = {false};
		final long deadline = System.currentTimeMillis() + 60000;
		TIMER.scheduleAtFixedRate(() -> Minecraft.getInstance().execute(() -> {
			if (fired[0]) return;
			try {
				int n = seeds().size();
				if (n > 0 && n < expected.size()) {
					fired[0] = true;
					note("clearing mid-replay with " + n + " of " + expected.size() + " lines handed over");
					chat().clearMessages(false);
					later(4000, () -> { try { afterClear("clear-during:"); } catch (Throwable e) { fail(e); } });
				} else if (System.currentTimeMillis() > deadline) {
					fired[0] = true;
					check("clear-during: caught the replay mid-way", false, "chat went from " + n + " lines without a partial state");
					finish();
				}
			} catch (Throwable e) { fail(e); }
		}), 0, 3, TimeUnit.MILLISECONDS);
	}

	private static void clearAfter() throws Exception {
		restoredOnce("clear-after (before clear):");
		chat().clearMessages(false);
		later(4000, () -> { try { afterClear("clear-after:"); } catch (Throwable e) { fail(e); } });
	}

	private static void afterClear(String label) throws Exception {
		Map<Integer, Integer> s = seeds();
		if (KEEP) {
			// chatKeep cancels the clear: nothing changes, nothing is added again.
			boolean once = true;
			for (int v : s.values()) if (v != 1) once = false;
			check(label + " chatKeep: clear cancelled, no duplicate lines", once, summary(s));
			finish();
			return;
		}
		boolean noOld = s.isEmpty() && count("previous session") == 0;
		check(label + " cleared chat stays empty of old lines", noOld, summary(s) + ", dividers=" + count("previous session"));
		// New live lines still work and are saved.
		add("live after clear");
		pageUp(label, 699);
		check(label + " live line still there once", count("live after clear") == 1, "count=" + count("live after clear"));
		finish();
	}

	private static void early() throws Exception {
		int before = seeds().size();
		check("early: read still in flight, nothing replayed yet", before == 0, "seed lines in chat=" + before);
		add("EARLY-LIVE line");
		sentLine("/early-sent");
		note("injected a chat line and a sent line while the read is held");
		TIMER.schedule(() -> GATE.countDown(), 1500, TimeUnit.MILLISECONDS);
		later(5000, () -> { try { earlyVerify(); } catch (Throwable e) { fail(e); } });
	}

	private static void earlyVerify() throws Exception {
		restoredOnce("early:");
		check("early: live line shown once", count("EARLY-LIVE") == 1, "count=" + count("EARLY-LIVE"));
		List<String> all = messages();
		int live = -1, newestSeed = -1;
		for (int i = 0; i < all.size(); i++) {
			if (all.get(i).contains("EARLY-LIVE") && live < 0) live = i;
			if (all.get(i).contains("seed " + expected.get(expected.size() - 1)) && newestSeed < 0) newestSeed = i;
		}
		check("early: live line is newer than the replayed lines", live >= 0 && newestSeed > live, "index live=" + live + " newest saved=" + newestSeed + " (0 = newest)");
		List<String> recent = new ArrayList<String>(chat().getRecentChat());
		int pos = recent.lastIndexOf("/early-sent");
		check("early: up-arrow history keeps the live send newest", pos == recent.size() - 1 && recent.contains("/seed-sent-3") && recent.indexOf("/seed-sent-3") < pos,
				"history=" + recent.subList(Math.max(0, recent.size() - 6), recent.size()));
		check("early: live send once", Collections.frequency(recent, "/early-sent") == 1, "count=" + Collections.frequency(recent, "/early-sent"));
		ArcticClient.persistentChat().flush();
		int c = countIn("chat-", "EARLY-LIVE"), s = countIn("sent-", "/early-sent");
		check("early: live line and send saved once each on disk", c == 1 && s == 1, "chat records=" + c + ", sent records=" + s);
		finish();
	}

	private static void fail(Throwable error) {
		RESULTS.add("FAIL exception: " + error);
		for (StackTraceElement e : error.getStackTrace()) { RESULTS.add("  at " + e); if (RESULTS.size() > 60) break; }
		failed = true;
		finish();
	}

	private static void finish() {
		try {
			Files.createDirectories(OUT);
			String name = VERSION + "-" + MODE + "-keep" + KEEP + "-results.txt";
			Files.write(OUT.resolve(name), (String.join("\n", RESULTS) + "\n" + (failed ? "RESULT FAIL" : "RESULT PASS") + "\n").getBytes(StandardCharsets.UTF_8));
		} catch (Exception ignored) { }
		Runtime.getRuntime().halt(failed ? 1 : 0);
	}
}
