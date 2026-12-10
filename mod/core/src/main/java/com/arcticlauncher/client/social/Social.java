package com.arcticlauncher.client.social;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import javax.imageio.ImageIO;

import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.looks.Http;
import com.arcticlauncher.client.looks.Looks;
import com.arcticlauncher.client.notice.Notices;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import com.arcticlauncher.client.Lang;
/**
 * Friends, chat and screenshots in game. Checks for new messages every few
 * seconds and for friends and invites less often; shows pop-ups for
 * messages, invites and screenshots just taken; sends messages and
 * screenshots. Works with the Arctic sign-in the launcher gave the game.
 */
public final class Social {
	private static final long MESSAGES_EVERY_S = 5;
	/** Friends and invites every this many message checks. */
	private static final int FRIENDS_EVERY = 6;
	/** How often the screenshots folder is looked at: only its modified time, so it's cheap. */
	private static final long SCREENSHOTS_EVERY_MS = 150;
	/** Screenshots are sent at most this wide (the server takes 2 MB). */
	private static final int[] SEND_WIDTHS = {1280, 960, 720};
	private static final int MAX_UPLOAD = 2 * 1024 * 1024;
	private static final int THUMB_W = 320;

	public static final class Friend {
		public final String id;
		public final String name;
		public final boolean online;
		public final boolean inGame;
		public final String server;
		public final int unread;
		public final boolean takesInvites;
		/** A Minecraft account of theirs (no dashes) for their head, or null when they hide their accounts. */
		public final String uuid;
		/**
		 * When this client last saw them online (ms), 0 if never: the server sends no "last seen", so
		 * this is only what this PC noticed while the game ran.
		 */
		public volatile long lastSeen;

		/** The Minecraft names they play as (those they let friends see). */
		public final List<String> accounts;

		Friend(JsonObject o) {
			List<String> names = new ArrayList<String>();
			for (JsonElement e : arr(o, "accounts")) {
				if (e.isJsonObject() && !str(e.getAsJsonObject(), "name").isEmpty()) {
					names.add(str(e.getAsJsonObject(), "name"));
				}
			}
			accounts = Collections.unmodifiableList(names);
			id = str(o, "id");
			name = str(o, "name");
			online = bool(o, "online");
			inGame = bool(o, "in_game");
			server = o.has("server") && !o.get("server").isJsonNull() ? o.get("server").getAsString() : null;
			unread = o.has("unread") ? o.get("unread").getAsInt() : 0;
			takesInvites = bool(o, "takes_invites");
			uuid = accountOf(o);
		}

		Friend(String id, String name, boolean online, boolean inGame, String server, int unread, boolean takesInvites, String uuid) {
			this.id = id;
			this.name = name;
			this.online = online;
			this.inGame = inGame;
			this.server = server;
			this.unread = unread;
			this.takesInvites = takesInvites;
			this.uuid = uuid;
			this.accounts = Collections.emptyList();
		}

		/** The address of the server they play on, if it's one others can join. */
		public String joinable() {
			return server == null || server.isEmpty() || "Singleplayer".equals(server) ? null : server;
		}

		/** A Microsoft account first (offline accounts have no skin). */
		private static String accountOf(JsonObject o) {
			String first = null;
			for (JsonElement e : arr(o, "accounts")) {
				if (!e.isJsonObject()) {
					continue;
				}
				String u = str(e.getAsJsonObject(), "uuid").replace("-", "");
				if (u.length() != 32) {
					continue;
				}
				if (u.charAt(12) == '4') {
					return u;
				}
				if (first == null) {
					first = u;
				}
			}
			return first;
		}
	}

	/** Someone in a friend request (theirs to you, or yours to them). */
	public static final class Person {
		public final String id;
		public final String name;

		Person(String id, String name) {
			this.id = id;
			this.name = name;
		}
	}

	/** What happened to a friend request typed in the menu. */
	public interface Added {
		/** {@code ok}: sent (or, with {@code friends}, you're friends now); otherwise {@code message} says why not. */
		void done(boolean ok, boolean friends, String message);
	}

	public static final class Message {
		public final long id;
		public final String from;
		public final String text;
		/** Attachment id of a screenshot, or null. */
		public final String image;
		/** The screenshot's texture key once loaded, and its size. */
		public volatile String imageKey;
		public volatile int imageW;
		public volatile int imageH;
		/** The screenshot's PNG once loaded (for the full-size view and Save). */
		public volatile byte[] png;
		/** When it was sent, in milliseconds since 1970 (0 when unknown). */
		public final long sentAt;

		Message(JsonObject o) {
			long t = 0;
			try {
				t = o.has("sent") && o.get("sent").isJsonPrimitive() ? o.get("sent").getAsLong() : 0;
			} catch (RuntimeException e) {
				// Not a number: no time shown.
			}
			sentAt = t > 0 && t < 100000000000L ? t * 1000L : t;
			id = o.get("id").getAsLong();
			from = str(o, "from");
			text = str(o, "text");
			image = o.has("image") && !o.get("image").isJsonNull() ? o.get("image").getAsString() : null;
		}
	}

	private final Platform platform;
	private final Looks looks;
	private final Gson gson = new Gson();
	private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "arctic-social");
		t.setDaemon(true);
		return t;
	});

	private volatile List<Friend> friends = Collections.emptyList();
	private volatile List<Person> incoming = Collections.emptyList();
	private volatile List<Person> outgoing = Collections.emptyList();
	/** Friends' list has been answered at least once (so "no friends" is true, not just "not loaded"). */
	private volatile boolean loaded;
	/** When each friend was last seen online by this PC (profile id → ms), kept in the config folder. */
	private final Map<String, Long> seen = new java.util.concurrent.ConcurrentHashMap<String, Long>();
	private boolean seenLoaded;
	/** Mock friends for the screenshot self-test ({@code -Darctic.selftest=friends}); never talks to the server. */
	private final boolean demo = demoMode();
	private final FriendHeads heads;
	private final Set<String> dismissedInvites = new HashSet<String>();
	private final Map<String, String> sentInvites = new HashMap<String, String>();
	private final Map<String, Long> inviteSentAt = new HashMap<String, Long>();
	private final Set<String> seenInvites = new HashSet<String>();
	private final List<JsonObject> invites = new ArrayList<JsonObject>();
	private final Map<String, List<Message>> chats = new HashMap<String, List<Message>>();
	/** Newest message id seen; -1 until the first check. */
	private volatile long lastId = -1;
	private int checks;
	/** The chat open in the menu (its messages don't pop up). */
	private volatile String openChat;
	private volatile String status = "";
	private volatile boolean available = true;

	private long screenshotsSeen = System.currentTimeMillis();
	private volatile File lastScreenshot;

	/** The Friends page's screenshot self-test is running (voice and duels show without the launcher too). */
	public static boolean demoMode() {
		return "friends".equals(System.getProperty("arctic.selftest"));
	}

	public Social(Platform platform, Looks looks) {
		this.platform = platform;
		this.looks = looks;
		this.heads = new FriendHeads(looks);
	}

	/**
	 * Screenshots are watched from the start (copying them needs no sign-in). Friends wait for the
	 * Arctic sign-in, which may finish only after the client has started (signing in through Mojang
	 * runs in the background): until then each poll just finds no token.
	 */
	public void start() {
		if (demo) {
			SocialDemo.fill(this);
			return;
		}
		available = looks.token() != null;
		worker.scheduleWithFixedDelay(this::poll, 2, MESSAGES_EVERY_S, TimeUnit.SECONDS);
		worker.scheduleWithFixedDelay(this::watchScreenshots, 1000, SCREENSHOTS_EVERY_MS, TimeUnit.MILLISECONDS);
	}

	// ---- What the menu shows ----------------------------------------------

	public boolean available() {
		return available;
	}

	public List<Friend> friends() {
		return friends;
	}

	/** Friend requests sent to you. */
	public List<Person> incoming() {
		return incoming;
	}

	/** Your friend requests not answered yet. */
	public List<Person> outgoing() {
		return outgoing;
	}

	public boolean loaded() {
		return loaded;
	}

	/** Every client tick (the self-test opens the page by itself). */
	public void tick() {
		if (demo) {
			SocialDemo.tick();
		}
	}

	public FriendHeads heads() {
		return heads;
	}

	/** Friends in the order the page shows them: in a game, then online, then the most recently seen, then by name. */
	public static List<Friend> sorted(List<Friend> list) {
		List<Friend> out = new ArrayList<Friend>(list);
		Collections.sort(out, (a, b) -> {
			int ra = a.inGame ? 0 : a.online ? 1 : 2;
			int rb = b.inGame ? 0 : b.online ? 1 : 2;
			if (ra != rb) {
				return ra - rb;
			}
			if (ra == 2 && a.lastSeen != b.lastSeen) {
				return Long.compare(b.lastSeen, a.lastSeen);
			}
			return a.name.compareToIgnoreCase(b.name);
		});
		return out;
	}

	public synchronized List<JsonObject> invites() {
		return new ArrayList<JsonObject>(invites);
	}

	public synchronized List<Message> chat(String friend) {
		List<Message> list = chats.get(friend);
		return list == null ? Collections.<Message>emptyList() : new ArrayList<Message>(list);
	}

	public String status() {
		return status;
	}

	public File lastScreenshot() {
		return lastScreenshot;
	}

	/** The menu opened (or closed, with null) the chat with a friend. */
	public void openChat(final String friend) {
		openChat = friend;
		if (friend == null || demo) {
			return;
		}
		worker.execute(() -> {
			try {
				String json = Http.getText(base() + "/v1/messages?with=" + friend, token());
				List<Message> list = new ArrayList<Message>();
				for (JsonElement e : arr(gson.fromJson(json, JsonObject.class), "messages")) {
					Message m = new Message(e.getAsJsonObject());
					list.add(m);
					loadImage(m);
				}
				synchronized (this) {
					chats.put(friend, list);
				}
				markRead(friend);
			} catch (Exception e) {
				status = Lang.t("social.chat_couldnt_be_loaded") + e.getMessage();
			}
		});
	}

	// ---- Actions ----------------------------------------------------------

	public void send(final String friend, final String text) {
		if (demo) {
			return;
		}
		worker.execute(() -> {
			try {
				JsonObject body = new JsonObject();
				body.addProperty("to", friend);
				body.addProperty("text", text);
				added(friend, new Message(gson.fromJson(Http.send("POST", base() + "/v1/messages", token(), body.toString()), JsonObject.class)));
				status = "";
			} catch (Exception e) {
				status = Lang.t("social.not_sent") + e.getMessage();
			}
		});
	}

	/** Shrink a screenshot, upload it and send it. */
	public void sendScreenshot(final String friend, final File file) {
		if (demo) {
			return;
		}
		status = Lang.t("social.sending_the_screenshot");
		worker.execute(() -> {
			try {
				byte[] png = shrink(file);
				String up = Http.postBytes(base() + "/v1/attachments", token(), png, "image/png");
				String id = gson.fromJson(up, JsonObject.class).get("id").getAsString();
				JsonObject body = new JsonObject();
				body.addProperty("to", friend);
				body.addProperty("text", "");
				body.addProperty("image", id);
				Message m = new Message(gson.fromJson(Http.send("POST", base() + "/v1/messages", token(), body.toString()), JsonObject.class));
				loadImage(m);
				added(friend, m);
				status = Lang.t("social.screenshot_sent");
			} catch (Exception e) {
				status = Lang.t("social.screenshot_not_sent") + e.getMessage();
			}
		});
	}

	/** Invite a friend to the server you're on. */
	public void invite(final Friend friend, final String server) {
		inviteTo(friend.id, friend.name, "server", server);
	}

	/** Invite a friend: kind "server" (an address) or "together" (a play-together code). */
	public void inviteTo(final String friendId, final String friendName, final String kind, final String target) {
		if (demo) {
			status = Lang.t("social.invited") + friendName + ".";
			return;
		}
		final String destination = kind + ":" + target;
		synchronized (this) {
			Long sent = inviteSentAt.get(friendId);
			if (destination.equals(sentInvites.get(friendId)) && sent != null
					&& System.currentTimeMillis() - sent < 10000) {
				return;
			}
			sentInvites.put(friendId, destination);
			inviteSentAt.put(friendId, System.currentTimeMillis());
		}
		worker.execute(() -> {
			try {
				JsonObject body = new JsonObject();
				body.addProperty("to", friendId);
				body.addProperty("kind", kind);
				body.addProperty("target", target);
				Http.send("POST", base() + "/v1/invites", token(), body.toString());
				status = Lang.t("social.invited") + friendName + ".";
			} catch (Exception e) {
				synchronized (this) {
					if (destination.equals(sentInvites.get(friendId))) {
						sentInvites.remove(friendId);
						inviteSentAt.remove(friendId);
					}
				}
				status = Lang.t("social.invite_send_failed");
			}
		});
	}

	/** Signed in to Arctic, so friends can be asked and removed from the game. */
	public boolean signedIn() {
		return looks.token() != null;
	}

	/** Your friend who plays as this Minecraft name (or whose Arctic name it is), or null. */
	public Friend friendNamed(String name) {
		return friendNamed(friends, name);
	}

	static Friend friendNamed(List<Friend> friends, String name) {
		if (name == null || name.isEmpty()) {
			return null;
		}
		for (Friend f : friends) {
			for (String account : f.accounts) {
				if (account.equalsIgnoreCase(name)) {
					return f;
				}
			}
		}
		for (Friend f : friends) {
			if (f.name.equalsIgnoreCase(name)) {
				return f;
			}
		}
		return null;
	}

	/** Ask a player to be your friend from the player menu. */
	public void request(final String name) {
		request(name, (ok, friends, message) -> {
			if (ok) {
				Notices.post(friends ? Lang.t("social.you_and_are_friends_now", name) : Lang.t("social.friend_request_sent"),
						friends ? "" : Lang.t("social.will_see_it_in_arctic_launcher", name));
			} else {
				Notices.post(Lang.t("social.friend_request_not_sent"), message);
			}
		});
	}

	/** Send a friend request by friend code or Minecraft name; {@code then} runs on the worker thread. */
	public void request(final String name, final Added then) {
		if (demo) {
			then.done(false, false, Lang.t("social.add_not_found"));
			return;
		}
		worker.execute(() -> {
			boolean now;
			String shown;
			try {
				JsonObject body = new JsonObject();
				body.addProperty("name", name.trim());
				JsonObject o = gson.fromJson(Http.send("POST", base() + "/v1/friends", token(), body.toString()), JsonObject.class);
				now = o != null && bool(o, "friends");
				shown = str(o, "name");
			} catch (Http.Failed e) {
				then.done(false, false, requestError(e));
				return;
			} catch (Exception e) {
				then.done(false, false, Lang.t("social.add_no_connection"));
				return;
			}
			then.done(true, now, shown.isEmpty() ? name.trim() : shown);
			refreshFriends();
		});
	}

	/** The server's answer to a friend request, in the player's language. */
	private static String requestError(Http.Failed e) {
		switch (e.status) {
			case 404:
				return Lang.t("social.add_not_found");
			case 409:
				return Lang.t("social.add_already");
			case 429:
				return Lang.t("social.add_too_many");
			case 400:
				return e.getMessage() != null && e.getMessage().contains("you") ? Lang.t("social.add_yourself") : Lang.t("social.add_bad_name");
			default:
				return Lang.t("social.add_failed", String.valueOf(e.status));
		}
	}

	/** Accept a friend request. */
	public void accept(final String profile) {
		change("POST", "/v1/friends/" + profile + "/accept", profile, true, null);
	}

	/** Decline a request, cancel yours, or unfriend. */
	public void remove(final String profile) {
		change("DELETE", "/v1/friends/" + profile, profile, false, null);
	}

	/** Stop being friends from the player menu. */
	public void unfriend(final Friend friend) {
		change("DELETE", "/v1/friends/" + friend.id, friend.id, false, friend.name);
	}

	private void change(final String method, final String path, final String profile, final boolean accepted, final String removedName) {
		// Shown at once; the next answer from the server puts it right if it went wrong.
		final Person was = find(incoming, profile);
		incoming = without(incoming, profile);
		outgoing = without(outgoing, profile);
		if (accepted && was != null) {
			List<Friend> list = new ArrayList<Friend>(friends);
			list.add(new Friend(was.id, was.name, false, false, null, 0, false, null));
			friends = list;
		} else if (!accepted) {
			List<Friend> list = new ArrayList<Friend>(friends);
			list.removeIf(f -> f.id.equals(profile));
			friends = list;
		}
		if (demo) {
			return;
		}
		worker.execute(() -> {
			boolean updated = false;
			try {
				Http.send(method, base() + path, token(), null);
				updated = true;
				if (removedName != null) {
					Notices.post(Lang.t("social.friend_removed"), removedName);
				}
				pollFriends();
			} catch (Exception e) {
				status = Lang.t("social.change_failed") + e.getMessage();
				if (!updated && removedName != null) {
					Notices.post(Lang.t("social.friend_not_removed"), String.valueOf(e.getMessage()));
				}
				refreshFriends();
			}
		});
	}

	private static Person find(List<Person> list, String id) {
		for (Person p : list) {
			if (p.id.equals(id)) {
				return p;
			}
		}
		return null;
	}

	private static List<Person> without(List<Person> list, String id) {
		List<Person> out = new ArrayList<Person>(list);
		out.removeIf(p -> p.id.equals(id));
		return out;
	}

	/** Ask for friends and requests again now (the page was opened). */
	public void refresh() {
		if (demo || looks.token() == null) {
			return;
		}
		worker.execute(this::refreshFriends);
	}

	private void refreshFriends() {
		try {
			pollFriends();
		} catch (Exception e) {
			platform.log(false, "Arctic friends: " + e);
		}
	}

	/** Join a friend's server (or an invite's); false if this version can't. */
	public boolean join(String server) {
		return platform.connectTo(server);
	}

	/** One action for the notice and Friends tab. A vanished invite cannot be joined. */
	public void joinInvite(JsonObject invite) {
		com.arcticlauncher.client.together.Duel together = com.arcticlauncher.client.ArcticClient.duel();
		joinInvite(invite, code -> together != null && together.join(code), this::join);
	}

	boolean joinInvite(JsonObject invite, java.util.function.Predicate<String> together,
			java.util.function.Predicate<String> server) {
		InviteTarget target = InviteTarget.parse(invite);
		String id = target == null ? "" : str(invite, "id");
		boolean current;
		synchronized (this) {
			current = invites.stream().anyMatch(o -> id.equals(str(o, "id")));
		}
		if (!current || target == null) {
			Notices.post(Lang.t("social.invite_unavailable"), Lang.t("social.ask_for_another_invite"));
			return false;
		}
		if (!target.join(together, server)) {
			Notices.post(Lang.t("social.couldnt_join_invite"), Lang.t("social.try_join_in_launcher"));
			return false;
		}
		dismissInvite(id);
		return true;
	}

	public void dismissInvite(final String id) {
		synchronized (this) {
			dismissedInvites.add(id);
			invites.removeIf(o -> id.equals(str(o, "id")));
		}
		if (demo) {
			return;
		}
		worker.execute(() -> {
			try {
				Http.send("DELETE", base() + "/v1/invites/" + id, token(), null);
			} catch (Exception ignored) {
				// It expires on its own.
			}
		});
	}

	// ---- Background ---------------------------------------------------------

	private void poll() {
		if (looks.token() == null) {
			available = false;
			return;
		}
		try {
			pollMessages();
			if (checks++ % FRIENDS_EVERY == 0) {
				pollFriends();
			}
			available = true;
		} catch (Exception e) {
			platform.log(false, "Arctic friends: " + e);
		}
	}

	private void pollMessages() throws Exception {
		String json = Http.getText(base() + "/v1/messages/new?after=" + lastId, token());
		JsonArray list = arr(gson.fromJson(json, JsonObject.class), "messages");
		boolean first = lastId < 0;
		for (JsonElement e : list) {
			Message m = new Message(e.getAsJsonObject());
			lastId = Math.max(lastId, m.id);
			if (first) {
				continue;
			}
			loadImage(m);
			added(m.from, m);
			if (m.from.equals(openChat)) {
				markRead(m.from);
			} else {
				Notices.post(nameOf(m.from), m.image != null ? Lang.t("social.sent_a_screenshot") : m.text);
			}
		}
		if (first && lastId < 0) {
			lastId = 0;
		}
	}

	private void pollFriends() throws Exception {
		updateFriends(gson.fromJson(Http.getText(base() + "/v1/friends", token()), JsonObject.class));
	}

	void updateFriends(JsonObject o) {
		List<Friend> list = new ArrayList<Friend>();
		for (JsonElement e : arr(o, "friends")) {
			list.add(new Friend(e.getAsJsonObject()));
		}
		setFriends(list, people(o, "incoming"), people(o, "outgoing"));
		List<JsonObject> fresh = new ArrayList<JsonObject>();
		synchronized (this) {
			invites.clear();
			Set<String> currentIds = new HashSet<String>();
			for (JsonElement e : arr(o, "invites")) {
				if (!e.isJsonObject() || InviteTarget.parse(e.getAsJsonObject()) == null) {
					continue;
				}
				JsonObject inv = e.getAsJsonObject();
				String id = str(inv, "id");
				currentIds.add(id);
				if (dismissedInvites.contains(id)) {
					continue;
				}
				invites.add(inv);
				if (seenInvites.add(id)) {
					fresh.add(inv);
				}
			}
			seenInvites.retainAll(currentIds);
			dismissedInvites.retainAll(currentIds);
		}
		for (final JsonObject inv : fresh) {
			String from = str(inv.getAsJsonObject("from"), "name");
			String what = "together".equals(str(inv, "kind")) ? Lang.t("social.their_world") : str(inv, "target");
			Notices.post(Lang.t("social.invited_you_to", from, what), Lang.t("social.click_join_invite"),
					null, 0, 0, Lang.t("social.join"), () -> joinInvite(inv));
		}
	}

	private static List<Person> people(JsonObject o, String key) {
		List<Person> out = new ArrayList<Person>();
		for (JsonElement e : arr(o, key)) {
			if (e.isJsonObject()) {
				out.add(new Person(str(e.getAsJsonObject(), "id"), str(e.getAsJsonObject(), "name")));
			}
		}
		return out;
	}

	/** A new answer: note who's online now (for "last seen") and show it. */
	void setFriends(List<Friend> list, List<Person> in, List<Person> out) {
		loadSeen();
		long now = System.currentTimeMillis();
		boolean changed = false;
		for (Friend f : list) {
			if (f.online) {
				seen.put(f.id, now);
				changed = true;
			}
			Long at = seen.get(f.id);
			f.lastSeen = at == null ? 0 : at;
		}
		friends = list;
		incoming = in;
		outgoing = out;
		loaded = true;
		if (changed && !demo && platform != null) {
			saveSeen();
		}
	}

	private File seenFile() {
		return new File(platform.configDir(), "friends-seen.json");
	}

	private void loadSeen() {
		if (seenLoaded || demo || platform == null) {
			return;
		}
		seenLoaded = true;
		try {
			File f = seenFile();
			if (!f.isFile()) {
				return;
			}
			JsonObject o = gson.fromJson(new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8), JsonObject.class);
			for (Map.Entry<String, JsonElement> e : o.entrySet()) {
				seen.put(e.getKey(), e.getValue().getAsLong());
			}
		} catch (Exception e) {
			platform.log(false, "friends last seen: " + e);
		}
	}

	private void saveSeen() {
		try {
			JsonObject o = new JsonObject();
			for (Map.Entry<String, Long> e : seen.entrySet()) {
				o.addProperty(e.getKey(), e.getValue());
			}
			File f = seenFile();
			File tmp = new File(f.getPath() + ".tmp");
			java.nio.file.Files.write(tmp.toPath(), o.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
			java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
		} catch (Exception e) {
			platform.log(false, "friends last seen: " + e);
		}
	}

	/** For the self-test's mock friends. */
	void demoState(List<JsonObject> invs) {
		available = true;
		synchronized (this) {
			invites.clear();
			invites.addAll(invs);
		}
	}

	boolean demo() {
		return demo;
	}

	/** Self-test: a made-up conversation with {@code friend}; each line is {who it's from, text}. */
	synchronized void demoChat(String friend, String[][] lines) {
		List<Message> list = new ArrayList<Message>();
		for (int i = 0; i < lines.length; i++) {
			JsonObject o = new JsonObject();
			o.addProperty("id", i + 1);
			o.addProperty("from", lines[i][0]);
			o.addProperty("text", lines[i][1]);
			if (lines[i].length > 2) {
				o.addProperty("sent", System.currentTimeMillis() / 1000 - Long.parseLong(lines[i][2]));
			}
			if (lines[i].length > 3) {
				o.addProperty("image", "demo-image-0000000" + i);
			}
			Message m = new Message(o);
			if (lines[i].length > 3) {
				try {
					byte[] png = java.nio.file.Files.readAllBytes(new File(lines[i][3]).toPath());
					int[] size = pngSize(png);
					String hash = "chat-demo" + i;
					looks.registerOwn(hash, png);
					m.png = png;
					m.imageW = size[0];
					m.imageH = size[1];
					m.imageKey = "look:" + hash; // i18n-ignore: a texture id
				} catch (Exception e) {
					platform.log(false, "demo chat screenshot: " + e);
				}
			}
			list.add(m);
		}
		chats.put(friend, list);
	}

	/** A new screenshot in the game folder: pop up with its picture. */
	/** The screenshots folder's modified time when it was last listed. */
	private long screenshotsDirSeen;

	private void watchScreenshots() {
		// World/visual self-tests take several screenshots per second. Their review
		// images must not contain the previous shot's thumbnail notification.
		if (System.getProperty("arctic.selftest") != null) {
			return;
		}
		File dir = new File(platform.configDir().getParentFile(), "screenshots");
		// Nothing was added since the last look: nothing to list.
		long changed = dir.lastModified();
		if (changed == screenshotsDirSeen) {
			return;
		}
		screenshotsDirSeen = changed;
		File[] files = dir.listFiles((d, n) -> n.toLowerCase(java.util.Locale.ROOT).endsWith(".png"));
		if (files == null) {
			return;
		}
		File newest = null;
		for (File f : files) {
			if (f.lastModified() > screenshotsSeen && (newest == null || f.lastModified() > newest.lastModified())) {
				newest = f;
			}
		}
		if (newest == null) {
			return;
		}
		screenshotsSeen = newest.lastModified();
		lastScreenshot = newest;
		try {
			// The game may still be writing it: ready once its size stops changing.
			long size = -1;
			for (int i = 0; i < 25; i++) {
				long now = newest.length();
				if (now > 0 && now == size) {
					break;
				}
				size = now;
				Thread.sleep(40);
			}
			BufferedImage img = ImageIO.read(newest);
			if (img == null) {
				return;
			}
			BufferedImage thumb = scaled(img, THUMB_W);
			String hash = "shot-" + Long.toHexString(newest.lastModified());
			looks.registerOwn(hash, png(thumb));
			final File shot = newest;
			final com.arcticlauncher.client.feature.ScreenshotCopy copier = com.arcticlauncher.client.ArcticClient.screenshotCopy();
			if (com.arcticlauncher.client.ArcticClient.config().copyScreenshots && copier != null) {
				// The pop-up is up at once; its button says "Copying" until the picture really is
				// on the clipboard, then "Copied" (or "Copy" to try again).
				Notices.post(Lang.t("social.screenshot_saved"), shot.getName(), "look:" + hash, thumb.getWidth(), thumb.getHeight(), Lang.t("social.copying"), null); // i18n-ignore: a texture id
				copier.copy(shot, ok -> Notices.relabel(Lang.t("social.copying"), ok ? Lang.t("social.copied") : Lang.t("social.failed")));
			} else {
				Notices.post(Lang.t("social.screenshot_saved"), shot.getName(), "look:" + hash, thumb.getWidth(), thumb.getHeight(), Lang.t("social.copy"), // i18n-ignore: a texture id
						copier == null ? null : () -> copier.copy(shot, ok -> Notices.relabel(Lang.t("social.copy"), ok ? Lang.t("social.copied") : Lang.t("social.failed"))));
			}
		} catch (Exception e) {
			Notices.post(Lang.t("social.screenshot_saved"), newest.getName());
		}
	}

	private synchronized void added(String friend, Message m) {
		List<Message> list = chats.get(friend);
		if (list != null && !list.stream().anyMatch(x -> x.id == m.id)) {
			list.add(m);
		}
	}

	private void markRead(String friend) {
		try {
			JsonObject body = new JsonObject();
			body.addProperty("with", friend);
			Http.send("POST", base() + "/v1/messages/read", token(), body.toString());
		} catch (Exception ignored) {
			// Read state catches up next time.
		}
	}

	/** Save a received screenshot into the game's screenshots folder (never overwrites); null if it isn't loaded or can't be written. */
	public File saveShot(Message m, String friendName) {
		byte[] png = m.png;
		if (png == null) {
			return null;
		}
		File dir = screenshotsDir();
		dir.mkdirs();
		String stamp = new java.text.SimpleDateFormat("yyyy-MM-dd_HH.mm.ss", java.util.Locale.ROOT).format(new java.util.Date());
		String who = friendName == null ? "" : friendName.replaceAll("[^A-Za-z0-9_]", "");
		if (who.isEmpty()) {
			who = "friend";
		}
		for (int i = 1; i < 100; i++) {
			File out = new File(dir, stamp + "_" + who + (i == 1 ? "" : "_" + i) + ".png");
			try {
				java.nio.file.Files.write(out.toPath(), png, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE);
				screenshotsSeen = Math.max(screenshotsSeen, out.lastModified());
				return out;
			} catch (java.nio.file.FileAlreadyExistsException e) {
				// Try the next name.
			} catch (java.io.IOException e) {
				platform.log(false, "save chat screenshot: " + e);
				return null;
			}
		}
		return null;
	}

	/** Save on the worker; {@code done} gets the file (or null) on the worker thread. */
	public void saveShotAsync(Message m, String friendName, java.util.function.Consumer<File> done) {
		worker.execute(() -> done.accept(saveShot(m, friendName)));
	}

	/** The screenshots folder. */
	public File screenshotsDir() {
		return new File(platform.configDir().getParentFile(), "screenshots");
	}

	/** Fetch a message's screenshot and register it as a texture. */
	private void loadImage(final Message m) {
		if (m.image == null || m.imageKey != null) {
			return;
		}
		worker.execute(() -> {
			try {
				byte[] png = Http.getBytes(base() + "/v1/attachments/" + m.image, token());
				int[] size = checkedPng(png);
				if (size == null) {
					platform.log(false, "chat screenshot: not a PNG, or too big");
					return;
				}
				String hash = "chat-" + m.image.substring(0, 16);
				looks.registerOwn(hash, png);
				m.png = png;
				m.imageW = size[0];
				m.imageH = size[1];
				m.imageKey = "look:" + hash; // i18n-ignore: a texture id
			} catch (Exception e) {
				platform.log(false, "chat screenshot: " + e);
			}
		});
	}

	private String nameOf(String profile) {
		for (Friend f : friends) {
			if (f.id.equals(profile)) {
				return f.name;
			}
		}
		return "A friend";
	}

	private String base() {
		return looks.baseUrl();
	}

	private String token() {
		return looks.token();
	}

	// ---- Pictures -----------------------------------------------------------

	static byte[] shrink(File file) throws Exception {
		BufferedImage img = ImageIO.read(file);
		if (img == null) {
			throw new java.io.IOException("not a picture");
		}
		for (int w : SEND_WIDTHS) {
			byte[] png = png(img.getWidth() > w ? scaled(img, w) : img);
			if (png.length <= MAX_UPLOAD) {
				return png;
			}
		}
		throw new java.io.IOException("too big to send");
	}

	private static BufferedImage scaled(BufferedImage img, int width) {
		int w = Math.min(width, img.getWidth());
		int h = Math.max(1, Math.round(img.getHeight() * w / (float) img.getWidth()));
		BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
		java.awt.Graphics2D g = out.createGraphics();
		g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
		g.drawImage(img, 0, 0, w, h, null);
		g.dispose();
		return out;
	}

	private static byte[] png(BufferedImage img) throws java.io.IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ImageIO.write(img, "png", out);
		return out.toByteArray();
	}

	/** Largest screenshot we take from a friend: bytes, pixels per side, total pixels. */
	static final int MAX_SHOT_BYTES = 8 << 20;
	static final int MAX_SHOT_SIDE = 8192;
	static final long MAX_SHOT_PIXELS = 16L << 20;

	/** {width, height} when this is a PNG within the size limits; null otherwise. */
	static int[] checkedPng(byte[] png) {
		if (png == null || png.length < 24 || png.length > MAX_SHOT_BYTES) {
			return null;
		}
		byte[] sig = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
		for (int i = 0; i < sig.length; i++) {
			if (png[i] != sig[i]) {
				return null;
			}
		}
		if (png[12] != 'I' || png[13] != 'H' || png[14] != 'D' || png[15] != 'R') {
			return null;
		}
		int w = ((png[16] & 0xFF) << 24) | ((png[17] & 0xFF) << 16) | ((png[18] & 0xFF) << 8) | (png[19] & 0xFF);
		int h = ((png[20] & 0xFF) << 24) | ((png[21] & 0xFF) << 16) | ((png[22] & 0xFF) << 8) | (png[23] & 0xFF);
		if (w <= 0 || h <= 0 || w > MAX_SHOT_SIDE || h > MAX_SHOT_SIDE || (long) w * h > MAX_SHOT_PIXELS) {
			return null;
		}
		return new int[] {w, h};
	}

	/** Width and height from a PNG's header. */
	static int[] pngSize(byte[] png) {
		if (png.length < 24) {
			return new int[] {1, 1};
		}
		int w = ((png[16] & 0xFF) << 24) | ((png[17] & 0xFF) << 16) | ((png[18] & 0xFF) << 8) | (png[19] & 0xFF);
		int h = ((png[20] & 0xFF) << 24) | ((png[21] & 0xFF) << 16) | ((png[22] & 0xFF) << 8) | (png[23] & 0xFF);
		return new int[] {Math.max(1, w), Math.max(1, h)};
	}

	// ---- JSON ---------------------------------------------------------------

	private static String str(JsonObject o, String key) {
		JsonElement e = o == null ? null : o.get(key);
		return e == null || e.isJsonNull() ? "" : e.getAsString();
	}

	private static boolean bool(JsonObject o, String key) {
		JsonElement e = o.get(key);
		return e != null && !e.isJsonNull() && e.getAsBoolean();
	}

	private static JsonArray arr(JsonObject o, String key) {
		JsonElement e = o == null ? null : o.get(key);
		return e != null && e.isJsonArray() ? e.getAsJsonArray() : new JsonArray();
	}
}
