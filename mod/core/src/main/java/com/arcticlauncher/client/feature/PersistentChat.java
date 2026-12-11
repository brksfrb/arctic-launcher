package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.LocalClock;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import com.arcticlauncher.client.Lang;
/**
 * Instance-local chat archive with a byte quota.
 *
 * <p>Layout, inside {@code <instance>/chat-history/}: {@code chat-YYYY-MM.jsonl} (one JSON object per
 * received line: {@code t} epoch ms, {@code s} server, {@code m} formatted text) and {@code sent-YYYY-MM.jsonl}
 * ({@code t}, {@code m}). Files are only ever appended to, by one background thread, one whole line per write, so
 * a hard kill can at worst leave a torn last line, which readers skip and the next append fences off with a newline.
 * Busy months roll over into numbered segments. Old files are pruned to stay within the quota.
 * Only one page is loaded at startup. Older pages are read backwards on demand.
 */
public final class PersistentChat {
	/** Lines restored into the chat at startup (the rest is paged in when scrolling past the top). */
	public static final int START_PAGE = 300;
	/** Saved lines handed to the chat per frame while restoring, so a long start page never stalls a frame. */
	public static final int REPLAY_BATCH = 200;
	/** Sent messages restored into the up-arrow history at startup. */
	public static final int SENT_START_PAGE = 200;
	/**
	 * Most saved lines paged into the current chat view. They live in game memory (about 2 KB each once wrapped:
	 * a million overflowed an 1800 MB heap), so older lines stay on disk past this.
	 */
	public static final int MAX_LOADED = 100_000;
	/** Room for wrapped lines during replay, with headroom for other mods' limit modifiers. */
	public static final int MAX_HUD_LINES = 1 << 20;
	private static final int MAX_TEXT = 32768;
	private static final int MAX_LINE_BYTES = 1 << 20;
	private static final int MAX_LEGACY_BYTES = 16 * 1024 * 1024;
	private static final int ARCHIVE_BYTES = 128 * 1024 * 1024;
	private static final int SEGMENT_BYTES = 8 * 1024 * 1024;
	private static final int QUEUE_BYTES = 8 * 1024 * 1024;
	private static final int BURST_BYTES = 1024 * 1024;
	private static final int RECEIVED_BYTES_PER_SECOND = 128 * 1024;
	private static final Object DISK_LOCK = new Object();
	private static final Pattern ARCHIVE_NAME = Pattern.compile(
			"(chat|sent)-[0-9]{4}-[0-9]{2}(-legacy|_[0-9]{8})?\\.jsonl");
	private static final int CHUNK = 64 * 1024;
	private static final long SYNC_EVERY_MS = 1000;
	static final String LEGACY_NAME = "arctic-chat-history.json";
	private static final String LEGACY_MIGRATED = LEGACY_NAME + ".migrated";
	private static final String CHAT = "chat";
	private static final String SENT = "sent";
	private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

	private final File root;
	private final File legacy;
	private final File lockFile;
	long archiveBytes = ARCHIVE_BYTES;
	long segmentBytes = SEGMENT_BYTES;
	private final Writer writer = new Writer();
	private final Cursor chatCursor = new Cursor(CHAT);
	private final Cursor sentCursor = new Cursor(SENT);
	/** Set under {@link #readLock} (clear, end of a replay) and read by the background reader and the writers, hence volatile. */
	private volatile boolean restored;
	private volatile boolean restoring;
	private volatile long restoringTime;
	private String lastSent;
	private long restoreNanos = -1;
	private int loaded;
	int maxLoaded = MAX_LOADED;
	/** The day (formatted) of the oldest real line loaded so far, to put a date line between days. */
	private String oldestDay;

	/** A line read from disk. A separator (a date marker) has no time and no server. */
	public static final class Entry {
		public final long time;
		public final String server;
		public final String text;
		public final boolean separator;

		Entry(long time, String server, String text, boolean separator) {
			this.time = time;
			this.server = server;
			this.text = text;
			this.separator = separator;
		}
	}

	public interface View {
		/** time &lt;= 0: no time known (a separator): show no timestamp. */
		void message(String formatted, long time);

		/**
		 * A saved sent line for the up-arrow history. Called oldest first; {@code index} counts from 0 and is where
		 * the line goes from the OLD end of the history: sends made before the saved ones arrived are newer and must
		 * stay at the end ({@code history.add(index, text)}).
		 */
		void sent(String text, int index);
	}

	public interface Hud {
		int arctic$historyLimit(int gameLimit);

		/** Wrap every visible line again from the stored messages (one of them changed). */
		void arctic$rewrap();
	}

	public PersistentChat(File instanceConfig) {
		root = new File(instanceConfig, "chat-history");
		legacy = new File(instanceConfig, LEGACY_NAME);
		lockFile = new File(instanceConfig, "arctic-chat-history.lock");
	}

	public static int historyLimit(int gameLimit, boolean loading, int history, int loadedLines) {
		if (loading) {
			return Math.max(gameLimit, MAX_HUD_LINES);
		}
		if (gameLimit != 100) {
			// Reserve room for restored lines without reducing the other mod's live message limit.
			return (int) Math.max(gameLimit, Math.min(MAX_HUD_LINES, (long) gameLimit + loadedLines));
		}
		return (int) Math.max(1L, Math.min(MAX_HUD_LINES, (long) history + loadedLines));
	}

	private boolean enabled() {
		return ArcticClient.config() != null && ArcticClient.config().chatPersistent;
	}

	/** What the start read found: the last sent lines and the last page of chat (with date lines). */
	private static final class Start {
		final List<String> sent;
		final List<Entry> messages;

		Start(List<String> sent, List<Entry> messages) {
			this.sent = sent;
			this.messages = messages;
		}
	}

	/** Held while the start page is read from disk (and by whatever else moves the cursors); never by the render thread's hot path. */
	private final Object readLock = new Object();
	/** The start pages, read ahead of {@link #restore} (null: not read yet). */
	private volatile Start start;
	/** Set once the cursors are open: lines saved from then on lie past them, so they are never replayed. */
	private volatile boolean cursorsOpen;
	private final java.util.concurrent.atomic.AtomicBoolean reading = new java.util.concurrent.atomic.AtomicBoolean();
	/** Lines still to hand to the chat, oldest first (null: the hand-over has not begun). */
	private volatile List<Entry> pending;
	private List<String> pendingSent;
	/** Lines that arrived before the cursors were open: appended once they are, so they lie past the cursors and are never replayed. */
	private final Object earlyLock = new Object();
	private final List<Early> early = new ArrayList<Early>();
	/** Bound on the queued early records, by size (a record's text is up to {@link #MAX_TEXT} chars). */
	static final int MAX_EARLY_BYTES = 8 * 1024 * 1024;
	int maxEarlyBytes = MAX_EARLY_BYTES;
	/** Test hook: runs at the start of the disk read. */
	volatile Runnable beforeRead;
	private long earlyBytes;
	private int earlyDropped;

	private static final class Early {
		final String kind;
		final long time;
		final JsonObject record;

		Early(String kind, long time, JsonObject record) {
			this.kind = kind;
			this.time = time;
			this.record = record;
		}
	}

	/** Save a record now, or queue it while the cursors are not open yet (the start read has not got that far). */
	private void submit(String kind, long time, JsonObject record) {
		synchronized (earlyLock) {
			if (!(restored || cursorsOpen)) {
				// Characters are two bytes in memory; the rest is the record's own overhead.
				long size = 2L * record.get("m").getAsString().length() + 128;
				if (earlyBytes + size <= maxEarlyBytes) {
					early.add(new Early(kind, time, record));
					earlyBytes += size;
				} else {
					if (earlyDropped++ == 0) {
						log("Chat history: too many lines arrived before the saved history was read; dropping new ones from the archive");
					}
				}
				return;
			}
		}
		writer.append(kind, time, record);
	}

	/** The cursors are open (or reading gave up): everything queued so far goes to disk, before any later line. */
	private void openCursors() {
		synchronized (earlyLock) {
			cursorsOpen = true;
			for (Early e : early) {
				writer.append(e.kind, e.time, e.record);
			}
			early.clear();
			earlyBytes = 0;
			if (earlyDropped > 0) {
				log("Chat history: " + earlyDropped + " lines were not archived (queue full while reading)");
				earlyDropped = 0;
			}
		}
	}

	/**
	 * Read the start pages from disk now, on a background thread (at startup): the first frame in a world
	 * then only hands them to the chat instead of also waiting on the disk. The same lines either way.
	 */
	public void readAhead() {
		beginRead();
	}

	private void beginRead() {
		if (start != null || restored || pending != null || !reading.compareAndSet(false, true)) {
			return;
		}
		Thread t = new Thread(new Runnable() {
			@Override
			public void run() {
				try {
					readStart();
				} catch (Throwable e) {
					log("Could not read chat history: " + e);
					giveUpReading();
				} finally {
					reading.set(false);
				}
			}
		}, "arctic-chat-history-read");
		t.setDaemon(true);
		t.start();
	}

	/** The read failed unexpectedly: save what was queued and hand over nothing, instead of retrying every frame. */
	private void giveUpReading() {
		synchronized (readLock) {
			openCursors();
			if (start == null && pending == null && !restored) {
				start = new Start(new ArrayList<String>(), new ArrayList<Entry>());
			}
		}
	}

	/** The disk half of {@link #restore}: the last sent lines and the last page of chat. */
	private void readStart() {
		synchronized (readLock) {
			Runnable hook = beforeRead;
			if (hook != null) {
				hook.run();
			}
			if (start != null || restored || pending != null || !enabled()) {
				return;
			}
			try {
				migrateLegacy();
			} catch (Exception e) {
				log("Could not migrate old chat history (left untouched): " + e);
			}
			List<String> sent = new ArrayList<String>();
			List<Entry> messages = new ArrayList<Entry>();
			try {
				writer.prune();
			} catch (IOException e) {
				log("Could not prune chat history: " + e);
			}
			try {
				chatCursor.open(root);
				sentCursor.open(root);
				openCursors();
				for (Entry e : sentCursor.older(SENT_START_PAGE)) {
					sent.add(e.text);
				}
				messages = withDays(chatCursor.older(START_PAGE));
			} catch (Exception e) {
				log("Could not read chat history: " + e);
			}
			// Even if reading failed: queued lines must still be saved.
			openCursors();
			start = new Start(sent, messages);
		}
	}

	/**
	 * Called once the chat HUD is usable, before new lines are added: hands everything over at once, reading
	 * the disk on the calling thread if needed. The game uses {@link #restoreStep} instead.
	 */
	public synchronized void restore(View view) {
		if (restored || !enabled()) {
			return;
		}
		readStart();
		while (restoreStep(view, Integer.MAX_VALUE)) {
			// Until everything is handed over.
		}
	}

	/**
	 * One slice of the restore, for the render thread: never reads the disk or waits for a read. While the
	 * start page is still being read (in the background) it does nothing. Then it hands over the sent lines
	 * and the newest {@link #REPLAY_BATCH} chat lines, and each further call the next older batch.
	 * Lines added to the chat meanwhile stay newer: each batch is older than everything before it, so the
	 * caller puts a batch at the old end of the chat (as it does for a page scrolled in from disk).
	 *
	 * @return true while more is left (call again next frame)
	 */
	public boolean restoreStep(View view) {
		return restoreStep(view, REPLAY_BATCH);
	}

	private synchronized boolean restoreStep(View view, int batchSize) {
		if (restored || !enabled()) {
			return false;
		}
		if (pending == null) {
			Start s = start;
			if (s == null) {
				beginRead();
				return true;
			}
			if (lastSent == null && !s.sent.isEmpty()) {
				lastSent = s.sent.get(s.sent.size() - 1);
			}
			loaded = s.messages.size();
			pendingSent = s.sent;
			List<Entry> list = new ArrayList<Entry>(s.messages);
			if (!list.isEmpty()) {
				list.add(new Entry(0, null, Lang.t("hud.8_previous_session"), true));
			}
			// pending before start is cleared: a read-ahead on another thread always sees one of them set.
			pending = list;
			start = null;
			restoreNanos = 0;
		}
		long began = System.nanoTime();
		restoring = true;
		try {
			int index = 0;
			for (String text : pendingSent) {
				view.sent(text, index++);
			}
			pendingSent = Collections.emptyList();
			int from = (int) Math.max(0L, (long) pending.size() - batchSize);
			List<Entry> batch = new ArrayList<Entry>(pending.subList(from, pending.size()));
			pending.subList(from, pending.size()).clear();
			for (Entry e : batch) {
				restoringTime = e.separator ? 0 : e.time;
				view.message(e.text, restoringTime);
			}
		} catch (RuntimeException e) {
			pending.clear();
			chatCursor.stop();
			sentCursor.stop();
			log("Could not restore saved chat into the HUD: " + e);
		} finally {
			restoringTime = 0;
			restoring = false;
			restoreNanos += System.nanoTime() - began;
		}
		if (pending.isEmpty()) {
			pending = null;
			pendingSent = null;
			restored = true;
			return false;
		}
		return true;
	}

	/** How long {@link #restore} took (reading the start page and handing it over), in ms; -1 before it ran. */
	public synchronized long restoreMillis() {
		return restoreNanos < 0 ? -1 : restoreNanos / 1_000_000;
	}

	/** Hand lines read from disk to the chat without archiving them again (they are marked as restoring meanwhile). */
	public synchronized void replay(List<Entry> lines, View view) {
		restoring = true;
		try {
			for (Entry e : lines) {
				restoringTime = e.separator ? 0 : e.time;
				view.message(e.text, restoringTime);
			}
		} finally {
			restoringTime = 0;
			restoring = false;
		}
	}

	public boolean restoring() {
		return restoring;
	}

	/** While restoring: when the line being re-added was originally received (epoch ms; 0 = unknown). */
	public long restoringTime() {
		return restoringTime;
	}

	/** Are there lines older than what has been loaded? */
	public synchronized boolean hasOlder() {
		return restored && loaded < maxLoaded && chatCursor.more();
	}

	/**
	 * The next page of older lines, oldest first (with a date line where the day changes); empty when
	 * there is nothing older. Reads from disk on the calling thread: one page only.
	 */
	public synchronized List<Entry> olderMessages(int max) {
		if (!restored || !enabled() || max <= 0) {
			return Collections.emptyList();
		}
		try {
			int room = Math.min(max, maxLoaded - loaded);
			if (room <= 0) {
				return Collections.emptyList();
			}
			List<Entry> page = withDays(chatCursor.older(room));
			loaded += page.size();
			if (loaded >= maxLoaded && chatCursor.more()) {
				page.add(0, new Entry(0, null, Lang.t("hud.8_earlier_chat_is_saved_in_chat_history_not"), true));
			}
			return page;
		} catch (Exception e) {
			log("Could not read older chat history: " + e);
			chatCursor.stop();
			return Collections.emptyList();
		}
	}

	public synchronized boolean hasOlderSent() {
		return restored && sentCursor.more();
	}

	/** The next page of older sent messages, oldest first. */
	public synchronized List<String> olderSent(int max) {
		List<String> out = new ArrayList<String>();
		if (!restored || !enabled() || max <= 0) {
			return out;
		}
		try {
			for (Entry e : sentCursor.older(max)) {
				out.add(e.text);
			}
		} catch (Exception e) {
			log("Could not read older sent history: " + e);
			sentCursor.stop();
		}
		return out;
	}

	/**
	 * After a game clear, restart chat and sent paging at the newest saved entries, including this session.
	 * Saved chat returns to the HUD on demand when the player scrolls up.
	 *
	 * <p>A clear before the replay has begun (the game clears chat at startup and on joining, before the
	 * first frame with the HUD) changes nothing: the chat was empty and the saved lines are still to come.
	 * A clear while the replay is under way ends it: what is left must not return into the cleared chat.
	 */
	public synchronized void resetAfterGameClear() {
		if (!restored && pending != null && enabled()) {
			// Drop what is left of the replay and end it; waits only for a page read in flight.
			synchronized (readLock) {
				start = null;
				pending = null;
				pendingSent = null;
				restored = true;
			}
			openCursors();
			writer.drain();
			chatCursor.open(root);
			sentCursor.open(root);
			oldestDay = null;
			loaded = 0;
		} else if (restored) {
			writer.drain();
			chatCursor.open(root);
			sentCursor.open(root);
			oldestDay = null;
			loaded = 0;
		}
	}

	/** Delete all saved chat and sent history. Returns the number of files removed. */
	public synchronized int clear() {
		synchronized (readLock) {
			// Not while the start page is being read; what was read (or half handed over) is dropped.
			chatCursor.stop();
			sentCursor.stop();
			oldestDay = null;
			start = null;
			pending = null;
			pendingSent = null;
			// The replay is over: nothing saved before the clear may come back, and later lines are saved at once.
			// Set before the lock is released: a read that was waiting for it then sees restored and opens no cursors.
			restored = true;
		}
		lastSent = null;
		synchronized (earlyLock) {
			early.clear();
			earlyBytes = 0;
			earlyDropped = 0;
		}
		writer.drain();
		int removed = 0;
		File[] files = root.listFiles();
		if (files != null) {
			for (File f : files) {
				if (f.isFile() && f.getName().endsWith(".jsonl") && f.delete()) {
					removed++;
				}
			}
		}
		for (String name : new String[] {LEGACY_NAME, LEGACY_MIGRATED}) {
			File old = new File(legacy.getParentFile(), name);
			if (old.isFile() && old.delete()) {
				removed++;
			}
		}
		return removed;
	}

	/** Number of saved files (for the settings page). */
	public synchronized boolean hasSaved() {
		File[] files = root.listFiles();
		return files != null && files.length > 0 || legacy.isFile();
	}

	public void message(String formatted) {
		if (!ready(formatted)) {
			return;
		}
		String server = ArcticClient.platform() == null ? null : ArcticClient.platform().server();
		JsonObject o = new JsonObject();
		long now = System.currentTimeMillis();
		o.addProperty("t", now);
		if (server != null) {
			o.addProperty("s", ChatLog.cap(server));
		}
		o.addProperty("m", cap(formatted));
		submit(CHAT, now, o);
	}

	public void sent(String text) {
		if (!ready(text)) {
			return;
		}
		synchronized (this) {
			if (text.equals(lastSent)) {
				return;
			}
			lastSent = text;
		}
		JsonObject o = new JsonObject();
		long now = System.currentTimeMillis();
		o.addProperty("t", now);
		o.addProperty("m", cap(text));
		submit(SENT, now, o);
	}

	/** Block until everything queued so far is on disk. */
	public void flush() {
		writer.drain();
	}

	private synchronized boolean ready(String text) {
		return enabled() && !restoring && text != null;
	}

	private static String cap(String text) {
		return text.length() <= MAX_TEXT ? text : text.substring(0, Character.isHighSurrogate(text.charAt(MAX_TEXT - 1)) ? MAX_TEXT - 1 : MAX_TEXT);
	}

	private static void log(String message) {
		try {
			ArcticClient.platform().log(true, message);
		} catch (RuntimeException ignored) {
			// No platform (tests).
		}
	}

	// ---- days -----------------------------------------------------------------------------------

	private static String day(long time) {
		SimpleDateFormat f = LocalClock.formatter("yyyy-MM-dd", java.util.Locale.ENGLISH);
		return f.format(new Date(time));
	}

	private static Entry dayLine(String day) {
		return new Entry(0, null, "§8──── " + day + " ────", true);
	}

	/** Put a date line before the first line of each day; the oldest day's line waits for the next page. */
	private List<Entry> withDays(List<Entry> page) {
		List<Entry> out = new ArrayList<Entry>(page.size() + 4);
		String previous = null;
		for (Entry e : page) {
			String d = day(e.time);
			if (previous != null && !d.equals(previous)) {
				out.add(dayLine(d));
			}
			out.add(e);
			previous = d;
		}
		if (!page.isEmpty()) {
			String newest = day(page.get(page.size() - 1).time);
			if (oldestDay != null && !oldestDay.equals(newest)) {
				out.add(dayLine(oldestDay));
			}
			oldestDay = day(page.get(0).time);
			if (!chatCursor.more()) {
				out.add(0, dayLine(oldestDay));
			}
		}
		return out;
	}

	// ---- migration ------------------------------------------------------------------------------

	/** Convert the old single-file archive (the last 300 lines) into the log, keeping every line. */
	private void migrateLegacy() throws IOException {
		if (!legacy.isFile()) {
			return;
		}
		File messages = new File(root, CHAT + "-0000-00-legacy.jsonl");
		File sent = new File(root, SENT + "-0000-00-legacy.jsonl");
		if (!messages.exists() && !sent.exists()) {
			if (legacy.length() > MAX_LEGACY_BYTES) {
				throw new IOException("old chat archive too large");
			}
			JsonObject data;
			try {
				JsonElement parsed = new JsonParser().parse(new String(Files.readAllBytes(legacy.toPath()), StandardCharsets.UTF_8));
				data = parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
			} catch (RuntimeException e) {
				throw new IOException("old chat archive unreadable: " + e.getMessage());
			}
			if (data == null) {
				throw new IOException("old chat archive unreadable");
			}
			// The old file kept no times: the file's own modification time stands in, marked as an estimate.
			long estimate = legacy.lastModified();
			Files.createDirectories(root.toPath());
			// Sent first: if only the message file exists a crashed run is not mistaken for a finished one.
			writeLegacy(sent, data.get("sent"), estimate, false);
			writeLegacy(messages, data.get("messages"), estimate, true);
		}
		File done = new File(legacy.getParentFile(), LEGACY_MIGRATED);
		Files.move(legacy.toPath(), done.toPath(), StandardCopyOption.REPLACE_EXISTING);
	}

	private static void writeLegacy(File target, JsonElement list, long estimate, boolean chat) throws IOException {
		StringBuilder out = new StringBuilder();
		if (list != null && list.isJsonArray()) {
			for (JsonElement item : list.getAsJsonArray()) {
				if (!item.isJsonPrimitive()) {
					continue;
				}
				JsonObject o = new JsonObject();
				o.addProperty("t", estimate);
				o.addProperty("e", 1);
				o.addProperty("m", item.getAsString());
				out.append(GSON.toJson(o)).append('\n');
			}
		}
		File temporary = new File(target.getParentFile(), target.getName() + ".tmp");
		try (FileChannel channel = FileChannel.open(temporary.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE,
				StandardOpenOption.TRUNCATE_EXISTING)) {
			ByteBuffer bytes = ByteBuffer.wrap(out.toString().getBytes(StandardCharsets.UTF_8));
			while (bytes.hasRemaining()) {
				channel.write(bytes);
			}
			channel.force(true);
		}
		try {
			Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
		} catch (java.nio.file.AtomicMoveNotSupportedException e) {
			Files.move(temporary.toPath(), target.toPath());
		}
	}

	// ---- reading ---------------------------------------------------------------------------------

	/** A position in one kind of log, moving backwards from the end as of {@link #open}. */
	private static final class Cursor {
		private final String kind;
		private File[] files = new File[0];
		/** Index of the file being read, and the byte offset below which nothing has been returned yet. */
		private int index = -1;
		private long position;
		private boolean opened;

		Cursor(String kind) {
			this.kind = kind;
		}

		void open(File root) {
			opened = true;
			final String prefix = kind + "-";
			File[] found = root.listFiles();
			List<File> list = new ArrayList<File>();
			if (found != null) {
				for (File f : found) {
					String n = f.getName();
					if (f.isFile() && n.startsWith(prefix) && n.endsWith(".jsonl")) {
						list.add(f);
					}
				}
			}
			Collections.sort(list);
			files = list.toArray(new File[0]);
			index = files.length - 1;
			position = index >= 0 ? files[index].length() : 0;
		}

		boolean more() {
			return opened && index >= 0 && (position > 0 || index > 0);
		}

		void stop() {
			index = -1;
		}

		/** Up to max valid entries older than the position, oldest first. */
		List<Entry> older(int max) throws IOException {
			ArrayList<Entry> out = new ArrayList<Entry>();
			while (out.size() < max && index >= 0) {
				if (position <= 0) {
					index--;
					if (index >= 0) {
						position = files[index].length();
					}
					continue;
				}
				try {
					position = readBackward(files[index], position, max - out.size(), out);
				} catch (FileNotFoundException e) {
					// The writer may have pruned this segment since the cursor was opened.
					if (files[index].exists()) throw e;
					position = 0;
				}
			}
			// Collected newest-first: callers get oldest first.
			Collections.reverse(out);
			return out;
		}
	}

	/**
	 * Read up to max valid records that end before {@code end}, appending them newest-first to out.
	 * Returns the start offset of the oldest record read (0 when the file start was reached).
	 */
	static long readBackward(File file, long end, int max, List<Entry> out) throws IOException {
		int found = 0;
		try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
			end = Math.min(end, in.length());
			long position = end;
			byte[] carry = new byte[0];
			while (position > 0) {
				int n = (int) Math.min(CHUNK, position);
				position -= n;
				byte[] data = new byte[n + carry.length];
				in.seek(position);
				in.readFully(data, 0, n);
				System.arraycopy(carry, 0, data, n, carry.length);
				int lineEnd = data.length;
				for (int i = data.length - 1; i >= 0; i--) {
					if (data[i] != '\n') {
						continue;
					}
					if (i + 1 < lineEnd && parseInto(data, i + 1, lineEnd, out)) {
						found++;
					}
					lineEnd = i;
					if (found >= max) {
						return position + i + 1;
					}
				}
				carry = Arrays.copyOf(data, lineEnd);
				if (carry.length > MAX_LINE_BYTES) {
					// Not a record we wrote: drop the run so a damaged file cannot exhaust memory.
					carry = new byte[0];
				}
			}
			if (carry.length > 0 && parseInto(carry, 0, carry.length, out)) {
				found++;
			}
			return 0;
		}
	}

	private static boolean parseInto(byte[] data, int from, int to, List<Entry> out) {
		if (to - from > MAX_LINE_BYTES || to - from < 2) {
			return false;
		}
		try {
			JsonElement element = new JsonParser().parse(new String(data, from, to - from, StandardCharsets.UTF_8));
			if (!element.isJsonObject()) {
				return false;
			}
			JsonObject o = element.getAsJsonObject();
			JsonElement m = o.get("m");
			if (m == null || !m.isJsonPrimitive() || !m.getAsJsonPrimitive().isString()) {
				return false;
			}
			JsonElement t = o.get("t");
			JsonElement s = o.get("s");
			out.add(new Entry(t != null && t.isJsonPrimitive() ? t.getAsLong() : 0, s != null && s.isJsonPrimitive() ? s.getAsString() : null,
					cap(m.getAsString()), false));
			return true;
		} catch (RuntimeException e) {
			// A torn or hand-edited line: skip it.
			return false;
		}
	}

	// ---- writing ---------------------------------------------------------------------------------

	/** One daemon thread appends whole lines; callers (the game thread) only enqueue. */
	private final class Writer {
		private final LinkedBlockingQueue<Object> queue = new LinkedBlockingQueue<Object>();
		private final Semaphore queuedBytes = new Semaphore(QUEUE_BYTES);
		private long lastReceived = System.nanoTime();
		private double receivedCredits = BURST_BYTES;
		private volatile Thread thread;
		private String openName;
		private FileChannel channel;
		private long lastSync;
		private boolean dirty;

		void append(String kind, long time, JsonObject record) {
			byte[] line = (GSON.toJson(record) + "\n").getBytes(StandardCharsets.UTF_8);
			Record item = new Record(kind + "-" + month(time), line);
			if (!queuedBytes.tryAcquire(item.cost())) return;
			if (CHAT.equals(kind) && !allowReceived(line.length)) {
				queuedBytes.release(item.cost());
				return;
			}
			queue.add(item);
			start();
		}

		private synchronized boolean allowReceived(int bytes) {
			long now = System.nanoTime();
			receivedCredits = Math.min(BURST_BYTES, receivedCredits
					+ (now - lastReceived) / 1_000_000_000.0 * RECEIVED_BYTES_PER_SECOND);
			lastReceived = now;
			if (receivedCredits < bytes) return false;
			receivedCredits -= bytes;
			return true;
		}

		/** Wait until every queued record was written and synced. */
		void drain() {
			drain(10);
		}

		void drain(int seconds) {
			if (thread == null) {
				return;
			}
			CountDownLatch done = new CountDownLatch(1);
			queue.add(done);
			try {
				done.await(seconds, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}

		private synchronized void start() {
			if (thread != null) {
				return;
			}
			thread = new Thread(new Runnable() {
				public void run() {
					loop();
				}
			}, "Arctic chat history");
			thread.setDaemon(true);
			thread.start();
			Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
				public void run() {
					drain(2);
				}
			}, "Arctic chat history flush"));
		}

		private void loop() {
			while (true) {
				try {
					Object item = dirty ? queue.poll(SYNC_EVERY_MS, TimeUnit.MILLISECONDS) : queue.take();
					if (item == null) {
						sync();
					} else if (item instanceof Record) {
						Record record = (Record) item;
						try {
							write(record);
						} finally {
							queuedBytes.release(record.cost());
						}
					} else {
						sync();
						((CountDownLatch) item).countDown();
					}
				} catch (InterruptedException e) {
					return;
				} catch (Throwable e) {
					log("Could not save chat history: " + e);
					closeChannel();
				}
			}
		}

		void prune() throws IOException {
			if (!root.isDirectory()) return;
			synchronized (DISK_LOCK) {
				try (FileChannel lock = openLock(); FileLock ignored = lock.lock()) {
					makeRoom(archiveFiles(), null, 0);
				}
			}
		}

		private FileChannel openLock() throws IOException {
			return FileChannel.open(lockFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
		}

		private File[] archiveFiles() {
			File[] files = root.listFiles(file -> ARCHIVE_NAME.matcher(file.getName()).matches()
					&& Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS));
			if (files == null) return new File[0];
			// Compare month and segment before record type, so the oldest segments are removed first.
			Arrays.sort(files, (a, b) -> a.getName().substring(5).compareTo(b.getName().substring(5)));
			return files;
		}

		private boolean makeRoom(File[] files, File target, long bytes) throws IOException {
			long total = bytes;
			for (File file : files) total += file.length();
			for (File file : files) {
				if (total <= archiveBytes) return true;
				if (file.equals(target)) continue;
				long size = file.length();
				if (file.getName().equals(openName)) closeChannel();
				if (Files.deleteIfExists(file.toPath())) total -= size;
			}
			return total <= archiveBytes;
		}

		private File destination(File[] files, Record record) {
			String name = record.month + ".jsonl";
			int segment = 0;
			for (int i = files.length - 1; i >= 0; i--) {
				String candidate = files[i].getName();
				if (candidate.startsWith(record.month + "_")) {
					name = candidate;
					segment = Integer.parseInt(candidate.substring(record.month.length() + 1, candidate.length() - 6));
					break;
				}
			}
			File file = new File(root, name);
			if (file.length() > 0 && file.length() + record.line.length + 1 > segmentBytes) {
				String next = String.format(java.util.Locale.ROOT, "%s_%08d.jsonl", record.month, segment + 1);
				file = new File(root, next);
			}
			return file;
		}

		private void write(Record record) throws IOException {
			Files.createDirectories(root.toPath());
			synchronized (DISK_LOCK) {
				try (FileChannel lock = openLock(); FileLock ignored = lock.lock()) {
					File[] files = archiveFiles();
					File file = destination(files, record);
					if (makeRoom(files, file, record.line.length + 1L)) appendTo(file, record.line);
				}
			}
		}

		private void appendTo(File file, byte[] line) throws IOException {
			if (channel == null || !file.getName().equals(openName) || !file.isFile()) {
				closeChannel();
				boolean fence = false;
				if (file.length() > 0) {
					try (RandomAccessFile probe = new RandomAccessFile(file, "r")) {
						probe.seek(file.length() - 1);
						// A hard kill can leave a torn last line: end it so the next record starts on its own line.
						fence = probe.read() != '\n';
					}
				}
				channel = FileChannel.open(file.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
				openName = file.getName();
				if (fence) {
					put(new byte[] {'\n'});
				}
			}
			put(line);
			dirty = true;
			if (System.currentTimeMillis() - lastSync >= SYNC_EVERY_MS) {
				sync();
			}
		}

		private void put(byte[] bytes) throws IOException {
			ByteBuffer buffer = ByteBuffer.wrap(bytes);
			while (buffer.hasRemaining()) {
				channel.write(buffer);
			}
		}

		private void sync() throws IOException {
			if (channel != null && dirty) {
				channel.force(false);
			}
			dirty = false;
			lastSync = System.currentTimeMillis();
		}

		private void closeChannel() {
			try {
				if (channel != null) {
					channel.close();
				}
			} catch (IOException ignored) {
				// Closing a channel that already failed.
			}
			channel = null;
			openName = null;
			dirty = false;
		}
	}

	private static final class Record {
		final String month;
		final byte[] line;

		Record(String month, byte[] line) {
			this.month = month;
			this.line = line;
		}

		int cost() {
			return line.length + 128;
		}
	}

	private static String month(long time) {
		SimpleDateFormat f = new SimpleDateFormat("yyyy-MM", java.util.Locale.ROOT);
		f.setTimeZone(TimeZone.getTimeZone(Lang.t("hud.utc")));
		return f.format(new Date(time));
	}
}
