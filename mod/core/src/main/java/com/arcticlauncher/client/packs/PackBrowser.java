package com.arcticlauncher.client.packs;

import java.io.File;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.looks.Http;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.reflect.TypeToken;

import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.notice.Notices;
/**
 * Resource packs from Modrinth, found and installed in game: the file goes
 * into the resource pack folder and is turned on at once (the game reloads
 * its resources; no restart). Which project each downloaded file came from
 * is remembered, so results show "Installed" across restarts.
 */
public final class PackBrowser {
	private static final String API = "https://api.modrinth.com/v2";
	private static final int PAGE = 20;
	private static final int MAX_SHOTS = 8;
	private static final int MAX_VERSIONS = 30;
	/** Packs bigger than this aren't downloaded in game. */
	private static final long MAX_PACK_BYTES = 300L * 1024 * 1024;
	public enum Kind {
		RESOURCE("resourcepack", "arctic-packs.json"), SHADER("shader", "arctic-shaders.json"), MOD("mod", "arctic-added-mods.json");
		final String projectType;
		final String indexFile;

		Kind(String projectType, String indexFile) {
			this.projectType = projectType;
			this.indexFile = indexFile;
		}
	}

	/** A snapshot, so changing the controls cannot change an in-flight search. */
	public static final class Filters {
		public final String sort;
		public final boolean thisVersion;
		public final String category;
		public final String detail;
		public static final Filters DEFAULT = new Filters("downloads", true, "", "");

		public Filters(String sort, boolean thisVersion, String category, String detail) {
			this.sort = sort;
			this.thisVersion = thisVersion;
			this.category = category;
			this.detail = detail;
		}

		String facets(Kind kind, String version) {
			return facets(kind, version, "");
		}

		/** {@code loader}: the mod loader mods must list (mods only; "" for none). */
		String facets(Kind kind, String version, String loader) {
			JsonArray all = new JsonArray();
			facet(all, "project_type:" + kind.projectType);
			if (kind == Kind.SHADER) {
				facet(all, "categories:iris");
			}
			if (kind == Kind.MOD && !loader.isEmpty()) {
				// One group: a project listed under any of the names this loader takes.
				JsonArray group = new JsonArray();
				for (String name : ModLoaders.accepted(loader)) {
					group.add(new JsonPrimitive("categories:" + name));
				}
				all.add(group);
			}
			if (thisVersion || kind == Kind.MOD) {
				facet(all, "versions:" + version);
			}
			if (!category.isEmpty()) {
				facet(all, "categories:" + category);
			}
			if (!detail.isEmpty()) {
				facet(all, "categories:" + detail);
			}
			return all.toString();
		}

		private static void facet(JsonArray all, String value) {
			JsonArray group = new JsonArray();
			group.add(new JsonPrimitive(value));
			all.add(group);
		}
	}

	/** One search result. */
	public static final class Pack {
		public final String id;
		public final String title;
		public final String author;
		public final String description;
		public final String iconUrl;
		public final int downloads;
		public final boolean compatible;

		Pack(JsonObject o, String version) {
			id = str(o, "project_id");
			title = str(o, "title");
			author = str(o, "author");
			description = str(o, "description");
			iconUrl = str(o, "icon_url");
			downloads = o.has("downloads") ? o.get("downloads").getAsInt() : 0;
			compatible = contains(o.getAsJsonArray("versions"), version);
		}
	}

	/** One downloadable version of a project. */
	public static final class Version {
		public final String name;
		public final String type;
		public final List<String> games;
		public final List<String> loaders;
		public final String fileName;
		public final boolean compatible;
		/** The whole version as Modrinth sent it (its files and what it needs). */
		private final JsonObject release;

		Version(JsonObject o, JsonObject file, String mc, Kind kind, String loader) {
			String number = str(o, "version_number");
			String title = str(o, "name");
			name = title.isEmpty() ? number : title;
			type = str(o, "version_type");
			games = strings(o.getAsJsonArray("game_versions"));
			loaders = strings(o.getAsJsonArray("loaders"));
			this.release = o;
			fileName = safeName(str(file, "filename"), kind);
			compatible = games.contains(mc) && (kind != Kind.SHADER || loaders.contains("iris"))
					&& (kind != Kind.MOD || ModLoaders.runsOn(loaders, loader));
		}
	}

	/** A picture from a project's gallery. */
	public static final class Shot {
		public final String url;
		public final String title;

		Shot(String url, String title) {
			this.url = url;
			this.title = title;
		}
	}

	/** A project's own page: text, pictures and versions. */
	public static final class Detail {
		public final String id;
		public final String body;
		public final String iconUrl;
		public final int downloads;
		public final List<String> categories;
		public final List<Shot> gallery;
		public final List<Version> versions;

		Detail(String id, JsonObject project, List<Version> versions) {
			this.id = id;
			body = str(project, "body");
			iconUrl = str(project, "icon_url");
			downloads = project.has("downloads") && !project.get("downloads").isJsonNull() ? project.get("downloads").getAsInt() : 0;
			categories = strings(project.getAsJsonArray("categories"));
			List<Shot> shots = new ArrayList<Shot>();
			if (project.has("gallery") && project.get("gallery").isJsonArray()) {
				for (JsonElement e : project.getAsJsonArray("gallery")) {
					String url = str(e.getAsJsonObject(), "url");
					if (ModrinthUrls.allowed(url) && shots.size() < MAX_SHOTS) {
						shots.add(new Shot(url, str(e.getAsJsonObject(), "title")));
					}
				}
			}
			gallery = Collections.unmodifiableList(shots);
			this.versions = Collections.unmodifiableList(versions);
		}
	}

	private final Platform platform;
	private final Kind kind;
	private final ShaderPacks shaders;
	private final File indexFile;
	/** Mods only: the loader this game runs ("fabric", "legacy-fabric", "forge", "neoforge"; "" unknown). */
	private final String loader;
	private final Net net;
	private final Gson gson = new Gson();
	private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "arctic-packs");
		t.setDaemon(true);
		return t;
	});

	private final ExecutorService detailWorker = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "arctic-pack-page");
		t.setDaemon(true);
		return t;
	});
	private volatile Detail detail;
	private volatile boolean detailLoading;
	private volatile String detailError;
	private volatile int detailSeq;
	private volatile List<Pack> results = Collections.emptyList();
	private volatile String status = "";
	private volatile String busy;
	private volatile boolean searching;
	private volatile boolean more;
	/** Bumped for every search, so an older answer arriving late is dropped. */
	private volatile int searchId;
	private String lastQuery;
	private Filters lastFilters = Filters.DEFAULT;
	private String lastSearch;
	/** Modrinth project → the file it was saved as. */
	private final Map<String, String> index = new ConcurrentHashMap<String, String>();

	/** Mods only: a jar in the mods folder, known by what is in it (its SHA-1), never by its name. */
	static final class Jar {
		final File path;
		final String sha1;
		/** Not set aside as {@code .jar.disabled}: the game loads it. */
		final boolean enabled;
		/** Its Modrinth version is for this game and loader. */
		final boolean fits;

		Jar(File path, String sha1, boolean enabled, boolean fits) {
			this.path = path;
			this.sha1 = sha1;
			this.enabled = enabled;
			this.fits = fits;
		}
	}

	/** Mods only: Modrinth project → its jar in the mods folder (the launcher's or the player's own), as last looked. */
	private volatile Map<String, Jar> present = Collections.emptyMap();
	/** Mods only: every jar in the mods folder itself as last looked, by lower-case file name. */
	private volatile Map<String, Jar> inFolder = Collections.emptyMap();
	/** SHA-1 → the project Modrinth says the file is ({@link #NOT_MODRINTH}: none) and whether it fits. Worker thread only. */
	private final Map<String, String[]> owners = new java.util.HashMap<String, String[]>();
	/** File name, size and time → SHA-1, for the looks that only label results. Worker thread only. */
	private final Map<String, String> hashed = new java.util.HashMap<String, String>();
	private static final String[] NOT_MODRINTH = new String[0];
	/** Hashes asked about in one request. */
	private static final int ASK_AT_ONCE = 300;
	/** A mod that needs more other mods than this isn't added in game. */
	static final int MAX_NEEDED = 24;
	/** Where the launcher keeps the whole Fabric API while a cut-down one is in the mods folder (slim_api.rs). */
	private static final String API_STASH = "mods-full-api";

	/** Puts a finished download in place; tests stand in to fail or to race. */
	interface Placer {
		void place(java.nio.file.Path partial, java.nio.file.Path target) throws IOException;
	}

	Placer placer = PackBrowser::placeNew;

	/** The network, so tests can stand in for Modrinth. */
	interface Net {
		String get(String url) throws IOException;

		String post(String url, String json) throws IOException;

		/** Save {@code url} to {@code file}; returns the SHA-1 (hex) of what arrived. */
		String download(String url, File file, long maxBytes) throws IOException;
	}

	private static final Net HTTP = new Net() {
		@Override
		public String get(String url) throws IOException {
			return Http.getText(url, null);
		}

		@Override
		public String post(String url, String json) throws IOException {
			return Http.send("POST", url, null, json);
		}

		@Override
		public String download(String url, File file, long maxBytes) throws IOException {
			return Http.downloadTo(url, file, maxBytes);
		}
	};

	/** A mod this one can't run without has no file for this game and loader. */
	static final class MissingDependency extends IOException {
		private static final long serialVersionUID = 1L;
		final String project;

		MissingDependency(String project) {
			super("a mod it needs has no file for this game");
			this.project = project;
		}
	}

	/** The mod can't be added as the mods folder is; {@code key} is the message that says why. */
	static final class Refused extends IOException {
		private static final long serialVersionUID = 1L;
		final String key;
		/** A project id (looked up for its title) or, with {@code project} false, a file name. */
		final String subject;
		final boolean project;

		Refused(String key, String subject, boolean project) {
			super(key);
			this.key = key;
			this.subject = subject;
			this.project = project;
		}
	}

	/** The project has no file for this game version and loader. */
	static final class NoCompatibleFile extends IOException {
		private static final long serialVersionUID = 1L;

		NoCompatibleFile(String message) {
			super(message);
		}
	}

	public PackBrowser(Platform platform, File configDir) {
		this(platform, configDir, Kind.RESOURCE, null);
	}

	public PackBrowser(Platform platform, File configDir, Kind kind, ShaderPacks shaders) {
		this(platform, configDir, kind, shaders, kind == Kind.MOD ? ModLoaders.current(platform.minecraftVersion()) : "", HTTP);
	}

	PackBrowser(Platform platform, File configDir, Kind kind, ShaderPacks shaders, String loader, Net net) {
		this.platform = platform;
		this.kind = kind;
		this.shaders = shaders;
		this.indexFile = new File(configDir, kind.indexFile);
		this.loader = loader;
		this.net = net;
		loadIndex();
	}

	public File folder() {
		if (kind == Kind.MOD) {
			File config = platform.configDir();
			File game = config == null ? null : config.getAbsoluteFile().getParentFile();
			return game == null ? null : new File(game, "mods");
		}
		return kind == Kind.SHADER ? shaders.folder() : platform.resourcePackDir();
	}

	/** Mods only: the loader searched for, "" if this game's loader isn't known. */
	public String loader() {
		return loader;
	}

	/** Mods only: whether this instance takes mods of the player's at all. */
	public boolean modsAllowed() {
		return !loader.isEmpty() && !"off".equals(System.getProperty("arctic.userMods"));
	}

	public List<Pack> results() {
		return results;
	}

	public String status() {
		return status;
	}

	/** The project being installed, or null. */
	public String busy() {
		return busy;
	}

	public boolean searching() {
		return searching;
	}

	/** More results can be loaded for this search. */
	public boolean hasMore() {
		return more;
	}

	/** The file a project was installed as, if it's still in the folder. */
	public String installedFile(String projectId) {
		String name = index.get(projectId);
		File dir = folder();
		if (kind == Kind.MOD) {
			// Only what the last look through the folder found by its contents: a file name proves nothing.
			Jar jar = present.get(projectId);
			return jar != null && jar.path.isFile() ? jar.path.getName() : null;
		}
		return name != null && name.equals(safeName(name, kind)) && dir != null && new File(dir, name).isFile() ? name : null;
	}

	/** Search, replacing the results (empty = the most downloaded packs for this version). */
	public void search(String query) {
		search(query, Filters.DEFAULT);
	}

	public void search(String query, Filters filters) {
		String q = query == null ? "" : query.trim();
		String key = q + '\n' + filters.sort + '\n' + filters.facets(kind, platform.minecraftVersion(), loader);
		if (key.equals(lastSearch)) {
			return;
		}
		lastSearch = key;
		lastQuery = q;
		lastFilters = filters;
		run(q, filters, 0);
	}

	public void retry() {
		if (!searching && lastQuery != null) {
			run(lastQuery, lastFilters, 0);
		}
	}

	/** The next page of the same search, added below. */
	public void loadMore() {
		if (!searching && more && lastQuery != null) {
			run(lastQuery, lastFilters, results.size());
		}
	}

	private void run(final String query, final Filters filters, final int offset) {
		final int id = ++searchId;
		searching = true;
		status = "";
		if (offset == 0) {
			results = Collections.emptyList();
			more = false;
		}
		worker.execute(() -> {
			try {
				if (kind == Kind.MOD) {
					try {
						scanMods(false);
					} catch (IOException | RuntimeException e) {
						// Only costs "Installed" labels here; adding a mod looks again and insists.
					}
				}
				List<Pack> found = find(query, offset, filters);
				if (id != searchId) {
					return;
				}
				List<Pack> all = offset == 0 ? new ArrayList<Pack>() : new ArrayList<Pack>(results);
				all.addAll(found);
				results = Collections.unmodifiableList(all);
				more = found.size() == PAGE;
				status = all.isEmpty() ? Lang.t(kind == Kind.MOD ? "looks.mods.none_match" : "looks.no_packs_match_these_filters_try_another") : "";
			} catch (IOException | RuntimeException e) {
				if (id == searchId) {
					status = Lang.t("looks.couldnt_reach_modrinth").replaceAll("[:\\s]+$", "");
				}
			} finally {
				if (id == searchId) {
					searching = false;
				}
			}
		});
	}

	/**
	 * Look through the mods folder: hash every jar (turned off ones too) and ask Modrinth which
	 * project and version each is, so mods the launcher or the player put there count as installed
	 * and are known to fit this game or not. Jars this page added are known by the hash it kept,
	 * should Modrinth no longer list them. Worker thread only.
	 *
	 * @param fresh hash every file again (before adding a mod) rather than trust name, size and time
	 * @throws IOException when a jar can't be read or Modrinth can't be asked: what was learned so
	 *         far is kept for the labels, but the folder isn't known well enough to add a mod
	 */
	private void scanMods(boolean fresh) throws IOException {
		File dir = folder();
		if (dir == null) {
			throw new IOException("no mods folder");
		}
		List<Jar> jars = new ArrayList<Jar>();
		Map<String, Jar> names = new java.util.HashMap<String, Jar>();
		hashJars(dir, fresh, jars, names);
		// The whole Fabric API waits here while the launcher's cut-down one is loaded: it is installed.
		hashJars(new File(dir.getAbsoluteFile().getParentFile(), API_STASH), fresh, jars, null);
		IOException failed = null;
		try {
			List<String> ask = new ArrayList<String>();
			for (Jar jar : jars) {
				if (!owners.containsKey(jar.sha1) && !ask.contains(jar.sha1)) {
					ask.add(jar.sha1);
				}
			}
			for (int from = 0; from < ask.size(); from += ASK_AT_ONCE) {
				askOwners(ask.subList(from, Math.min(ask.size(), from + ASK_AT_ONCE)));
			}
		} catch (IOException e) {
			failed = e;
		} catch (RuntimeException e) {
			failed = new IOException(e);
		}
		Map<String, Jar> found = new java.util.HashMap<String, Jar>();
		for (Jar jar : jars) {
			String[] owner = owners.get(jar.sha1);
			if (owner != null && owner != NOT_MODRINTH) {
				keepBest(found, owner[0], new Jar(jar.path, jar.sha1, jar.enabled, "y".equals(owner[1])));
				continue;
			}
			for (Map.Entry<String, String> e : index.entrySet()) {
				String[] kept = e.getValue().split("\\|", -1);
				if (kept.length == 4 && kept[1].equals(jar.sha1)) {
					boolean fits = kept[2].equals(platform.minecraftVersion()) && kept[3].equals(loader);
					keepBest(found, e.getKey(), new Jar(jar.path, jar.sha1, jar.enabled, fits));
				}
			}
		}
		inFolder = names;
		present = found;
		if (failed != null) {
			throw failed;
		}
	}

	/** Two jars of one project: the one the game can use is the one that counts. */
	private static void keepBest(Map<String, Jar> found, String project, Jar jar) {
		Jar other = found.get(project);
		if (other == null || (jar.enabled && jar.fits && !(other.enabled && other.fits))) {
			found.put(project, jar);
		}
	}

	private void hashJars(File dir, boolean fresh, List<Jar> jars, Map<String, Jar> names) throws IOException {
		File[] files = dir.listFiles();
		if (files == null) {
			if (dir.isDirectory()) {
				throw new IOException("the mods folder can't be read");
			}
			return;
		}
		for (File f : files) {
			String lower = f.getName().toLowerCase(java.util.Locale.ROOT);
			boolean off = lower.endsWith(".jar.disabled");
			if (!f.isFile() || !(off || lower.endsWith(".jar"))) {
				continue;
			}
			String key = f.getAbsolutePath() + '|' + f.length() + '|' + f.lastModified();
			String hash = fresh ? null : hashed.get(key);
			if (hash == null) {
				hash = sha1(f);
				hashed.put(key, hash);
			}
			Jar jar = new Jar(f, hash, !off, false);
			jars.add(jar);
			if (names != null) {
				names.put(lower, jar);
			}
		}
	}

	private void askOwners(List<String> hashes) throws IOException {
		JsonObject ask = new JsonObject();
		JsonArray list = new JsonArray();
		for (String hash : hashes) {
			list.add(new JsonPrimitive(hash));
		}
		ask.add("hashes", list);
		ask.addProperty("algorithm", "sha1");
		JsonObject answer = gson.fromJson(net.post(API + "/version_files", gson.toJson(ask)), JsonObject.class);
		if (answer == null) {
			throw new IOException("no answer from Modrinth");
		}
		Map<String, String[]> got = new java.util.HashMap<String, String[]>();
		for (Map.Entry<String, JsonElement> e : answer.entrySet()) {
			JsonObject version = e.getValue().getAsJsonObject();
			String project = str(version, "project_id");
			if (!project.isEmpty()) {
				got.put(e.getKey().toLowerCase(java.util.Locale.ROOT),
						new String[] {project, fits(version, platform.minecraftVersion(), kind, loader) ? "y" : "n"});
			}
		}
		for (String hash : hashes) {
			owners.put(hash, got.containsKey(hash) ? got.get(hash) : NOT_MODRINTH);
		}
	}

	private static String sha1(File f) throws IOException {
		try (java.io.InputStream in = Files.newInputStream(f.toPath())) {
			java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-1");
			byte[] buf = new byte[65536];
			for (int n; (n = in.read(buf)) > 0;) {
				digest.update(buf, 0, n);
			}
			StringBuilder hex = new StringBuilder();
			for (byte b : digest.digest()) {
				hex.append(String.format("%02x", b));
			}
			return hex.toString();
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IOException(e);
		}
	}

	private List<Pack> find(String query, int offset, Filters filters) throws IOException {
		String url = API + "/search?limit=" + PAGE + "&offset=" + offset + "&index=" + enc(filters.sort)
				+ "&query=" + enc(query) + "&facets=" + enc(filters.facets(kind, platform.minecraftVersion(), loader));
		JsonObject answer = gson.fromJson(net.get(url), JsonObject.class);
		List<Pack> out = new ArrayList<Pack>();
		for (JsonElement e : answer.getAsJsonArray("hits")) {
			out.add(new Pack(e.getAsJsonObject(), platform.minecraftVersion()));
		}
		return out;
	}

	// ---- A project's page --------------------------------------------------------------

	/** The page of the open project once it has arrived, else null. */
	public Detail detail() {
		return detail;
	}

	public boolean detailLoading() {
		return detailLoading;
	}

	/** Why the page couldn't be loaded, or null. */
	public String detailError() {
		return detailError;
	}

	/** Fetch a project's page in the background (text, gallery, versions). */
	public void openDetail(final Pack pack) {
		final int id = ++detailSeq;
		detail = null;
		detailError = null;
		detailLoading = true;
		detailWorker.execute(() -> {
			try {
				JsonObject project = gson.fromJson(net.get(API + "/project/" + enc(pack.id)), JsonObject.class);
				String loaders = kind == Kind.SHADER ? "?loaders=" + enc("[\"iris\"]") : "";
				JsonArray list = gson.fromJson(net.get(API + "/project/" + enc(pack.id) + "/version" + loaders), JsonArray.class);
				List<Version> versions = parseVersions(list, platform.minecraftVersion(), kind, loader);
				if (id == detailSeq) {
					detail = new Detail(pack.id, project, versions);
				}
			} catch (IOException | RuntimeException e) {
				if (id == detailSeq) {
					detailError = Lang.t("looks.couldnt_reach_modrinth").replaceAll("[:\\s]+$", "");
				}
			} finally {
				if (id == detailSeq) {
					detailLoading = false;
				}
			}
		});
	}

	public void closeDetail() {
		detailSeq++;
		detail = null;
		detailError = null;
		detailLoading = false;
	}

	/** The versions for this game first, then the others; at most {@link #MAX_VERSIONS}. */
	static List<Version> parseVersions(JsonArray list, String mc, Kind kind) {
		return parseVersions(list, mc, kind, "");
	}

	static List<Version> parseVersions(JsonArray list, String mc, Kind kind, String loader) {
		List<Version> fit = new ArrayList<Version>();
		List<Version> other = new ArrayList<Version>();
		if (list != null) {
			for (JsonElement e : list) {
				try {
					JsonObject o = e.getAsJsonObject();
					Version v = new Version(o, primaryFile(o.getAsJsonArray("files")), mc, kind, loader);
					(v.compatible ? fit : other).add(v);
				} catch (IOException | RuntimeException skip) {
					// A version without files can't be installed; leave it out.
				}
			}
		}
		fit.addAll(other);
		return fit.size() > MAX_VERSIONS ? new ArrayList<Version>(fit.subList(0, MAX_VERSIONS)) : fit;
	}

	/** The file a project's version was installed as, if it's still in the folder. */
	public boolean versionInstalled(String projectId, Version v) {
		String file = installedFile(projectId);
		return file != null && v.fileName.equals(file.endsWith(".disabled") ? file.substring(0, file.length() - ".disabled".length()) : file);
	}

	/**
	 * Whether this version's Install button does anything: it is for this game (and loader), nothing
	 * is being installed, and for mods the project isn't in the mods folder yet in any version
	 * (two jars of one mod stop the game from starting).
	 */
	public boolean canInstall(String projectId, Version v) {
		return busy == null && v.compatible && (kind != Kind.MOD || (modsAllowed() && installedFile(projectId) == null));
	}

	/** Download one chosen version and turn it on. */
	public void install(final Pack pack, final Version version) {
		if (busy != null || !version.compatible || (kind == Kind.MOD && !modsAllowed())) {
			return;
		}
		if (alreadyAdded(pack)) {
			return;
		}
		doInstall(pack, () -> version.release);
	}

	/** Download the newest file for this version and turn it on. */
	public void install(final Pack pack) {
		if (busy != null || !pack.compatible || (kind == Kind.MOD && !modsAllowed())) {
			return;
		}
		if (alreadyAdded(pack)) {
			return;
		}
		doInstall(pack, () -> newestRelease(pack.id));
	}

	/** Mods only: the project is in the mods folder already (any version); says so. */
	private boolean alreadyAdded(Pack pack) {
		if (kind != Kind.MOD || installedFile(pack.id) == null) {
			return false;
		}
		status = Lang.t("looks.mods.already_there", pack.title);
		return true;
	}

	/** The version to install, as Modrinth lists it. */
	private interface ReleaseSource {
		JsonObject get() throws IOException;
	}

	private void doInstall(final Pack pack, final ReleaseSource source) {
		busy = pack.id;
		status = Lang.t("looks.downloading") + pack.title + "…";
		worker.execute(() -> {
			try {
				if (kind == Kind.MOD) {
					installMod(pack, source.get());
				} else {
					installPack(pack, primaryFile(source.get().getAsJsonArray("files")));
				}
			} catch (MissingDependency e) {
				// Adding the mod alone would leave a game that doesn't start: add nothing, and say why.
				status = Lang.t("looks.mods.needs_missing", pack.title, title(e.project));
			} catch (Refused e) {
				status = Lang.t(e.key, pack.title, e.project ? title(e.subject) : e.subject);
			} catch (IOException | RuntimeException e) {
				status = Lang.t("looks.couldnt_install") + pack.title + ": " + e.getMessage();
			} finally {
				busy = null;
			}
		});
	}

	/** A resource or shader pack: one file, replaced if it is there. */
	private void installPack(final Pack pack, JsonObject file) throws IOException {
		if (!ModrinthUrls.allowed(str(file, "url"))) {
			throw new IOException("not a Modrinth download");
		}
		final String name = safeName(str(file, "filename"), kind);
		File dir = folder();
		if (dir == null || name.isEmpty()) {
			throw new IOException("no pack folder");
		}
		dir.mkdirs();
		File target = new File(dir, name);
		File partial = fetch(file, dir);
		try {
			Files.move(partial.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
		} finally {
			partial.delete();
		}
		index.put(pack.id, name);
		saveIndex();
		if (kind == Kind.SHADER) {
			status = Lang.t("looks.pack_installed", pack.title) + (shaders.available() ? Lang.t("looks.select_turn_on_to_use_it") : Lang.t(shaders.needsIrisKey()));
			if (!shaders.available() && shaders.irisExists()) {
				// Iris is added at the next start: say so where it can't be missed.
				Notices.post(pack.title, Lang.t(ShaderPacks.READY_RESTART));
			}
		} else {
			platform.runOnGameThread(() -> platform.enableResourcePack(name));
			status = pack.title + Lang.t("looks.is_on_the_game_is_loading_it");
		}
	}

	/** Download a Modrinth file next to where it will go and check it; the caller moves or deletes it. */
	private File fetch(JsonObject file, File dir) throws IOException {
		if (!ModrinthUrls.allowed(str(file, "url"))) {
			throw new IOException("not a Modrinth download");
		}
		JsonObject hashes = file.has("hashes") && file.get("hashes").isJsonObject() ? file.getAsJsonObject("hashes") : new JsonObject();
		String expected = str(hashes, "sha1");
		if (!expected.matches("[0-9a-fA-F]{40}")) {
			throw new IOException("the file has no checksum");
		}
		File partial = File.createTempFile("arctic-pack-", ".part", dir);
		boolean ok = false;
		try {
			String got = net.download(str(file, "url"), partial, MAX_PACK_BYTES);
			if (!expected.equalsIgnoreCase(got)) {
				throw new IOException("the download was damaged, try again");
			}
			ok = true;
			return partial;
		} finally {
			if (!ok) {
				partial.delete();
			}
		}
	}

	/**
	 * A mod, with every mod it can't run without. Nothing goes into the mods folder unless all of
	 * it arrived whole and every jar found its place (else what was placed is taken out again), no
	 * jar already there is replaced, and a project that is there (in any version) is left as it is.
	 * What is there is told by a look through the folder made now, and again once the downloads
	 * are in: by each jar's contents, never by its name.
	 */
	private void installMod(Pack pack, JsonObject release) throws IOException {
		File dir = folder();
		if (dir == null) {
			throw new IOException("no mods folder");
		}
		dir.mkdirs();
		look();
		if (present.containsKey(pack.id)) {
			status = Lang.t("looks.mods.already_there", pack.title);
			return;
		}
		InstallPlan plan = withRequired(pack.id, release);
		Map<String, JsonObject> files = toAdd(pack, plan);
		if (files == null) {
			status = Lang.t("looks.mods.already_there", pack.title);
			return;
		}
		Map<String, File> partials = new java.util.LinkedHashMap<String, File>();
		List<String> added = new ArrayList<String>();
		Map<String, Jar> placed = new java.util.LinkedHashMap<String, Jar>();
		boolean done = false;
		try {
			for (Map.Entry<String, JsonObject> e : files.entrySet()) {
				partials.put(e.getKey(), fetch(e.getValue(), dir));
			}
			// The folder may have changed while that ran.
			files = toAdd(pack, plan);
			if (files == null) {
				status = Lang.t("looks.mods.already_there", pack.title);
				return;
			}
			if (!partials.keySet().containsAll(files.keySet())) {
				// A dependency that was in the folder before the downloads is now missing.
				throw new Refused("looks.mods.cant_check", "", false);
			}
			// What it needs goes in first, so the mod is never there without it.
			List<String> order = new ArrayList<String>(files.keySet());
			order.remove(pack.id);
			order.add(pack.id);
			for (String project : order) {
				JsonObject file = files.get(project);
				File target = new File(dir, safeName(str(file, "filename"), kind));
				String expected = expectedSha1(file);
				try {
					placer.place(partials.get(project).toPath(), target.toPath());
					placed.put(project, new Jar(target, expected, true, true));
					if (!project.equals(pack.id)) {
						added.add(project);
					}
				} catch (java.nio.file.FileAlreadyExistsException e) {
					// Put there since the look: it stays, and only the very same file will do.
					if (!target.isFile() || !expected.equals(sha1(target))) {
						throw new Refused("looks.mods.name_taken", target.getName(), false);
					}
				}
			}
			done = true;
		} finally {
			if (!done) {
				// Part of it would be a mod without what it needs: take out what this put in.
				for (Jar jar : placed.values()) {
					removeOwn(jar);
				}
			}
			for (File partial : partials.values()) {
				partial.delete();
			}
		}
		Map<String, Jar> now = new java.util.HashMap<String, Jar>(present);
		Map<String, Jar> names = new java.util.HashMap<String, Jar>(inFolder);
		for (Map.Entry<String, Jar> e : placed.entrySet()) {
			Jar jar = e.getValue();
			owners.put(jar.sha1, new String[] {e.getKey(), "y"});
			now.put(e.getKey(), jar);
			names.put(jar.path.getName().toLowerCase(java.util.Locale.ROOT), jar);
			index.put(e.getKey(), jar.path.getName() + '|' + jar.sha1 + '|' + platform.minecraftVersion() + '|' + loader);
		}
		present = now;
		inFolder = names;
		saveIndex();
		if (!placed.containsKey(pack.id)) {
			status = Lang.t("looks.mods.already_there", pack.title);
			return;
		}
		status = added.isEmpty() ? Lang.t("looks.mods.added_restart", pack.title)
				: Lang.t("looks.mods.added_with_needed", pack.title, titles(added));
		Notices.post(pack.title, Lang.t("looks.mods.restart_notice"));
	}

	/** A fresh look through the mods folder; without one nothing is added (it could double a mod). */
	private void look() throws IOException {
		try {
			scanMods(true);
		} catch (IOException | RuntimeException e) {
			throw new Refused("looks.mods.cant_check", "", false);
		}
	}

	/**
	 * What of {@code plan} still has to go into the mods folder as it is right now, each with its
	 * file; null when the mod itself is there. A needed mod that is there and usable is left out.
	 *
	 * @throws Refused when a needed mod is there but off or for another game, or a different file
	 *         has the name one of them would get (most likely another build of that mod)
	 */
	private Map<String, JsonObject> toAdd(Pack pack, InstallPlan plan) throws IOException {
		look();
		for (String name : plan.external) {
			Jar jar = inFolder.get(name.toLowerCase(java.util.Locale.ROOT));
			if (jar == null || !jar.enabled) {
				throw new Refused("looks.mods.needs_outside", name, false);
			}
		}
		for (String project : plan.installed) {
			if (!have(project, plan)) {
				throw new Refused("looks.mods.cant_check", "", false);
			}
		}
		Map<String, JsonObject> out = new java.util.LinkedHashMap<String, JsonObject>();
		for (Map.Entry<String, JsonObject> e : plan.releases.entrySet()) {
			String project = e.getKey();
			boolean main = project.equals(pack.id);
			if (main ? present.containsKey(project) : have(project, plan)) {
				if (main) {
					return null;
				}
				continue;
			}
			JsonObject file = primaryFile(e.getValue().getAsJsonArray("files"));
			String name = safeName(str(file, "filename"), kind).toLowerCase(java.util.Locale.ROOT);
			Jar there = inFolder.get(name);
			if (there == null) {
				there = inFolder.get(name + ".disabled");
			}
			if (there == null) {
				out.put(project, file);
				continue;
			}
			if (!there.sha1.equals(expectedSha1(file))) {
				throw new Refused("looks.mods.name_taken", there.path.getName(), false);
			}
			// The very file, though Modrinth didn't say so: it is this project.
			if (main) {
				return null;
			}
			if (!there.enabled) {
				throw new Refused("looks.mods.needs_off", project, true);
			}
		}
		return out;
	}

	private static String expectedSha1(JsonObject file) throws IOException {
		JsonObject hashes = file.has("hashes") && file.get("hashes").isJsonObject() ? file.getAsJsonObject("hashes") : new JsonObject();
		String expected = str(hashes, "sha1").toLowerCase(java.util.Locale.ROOT);
		if (!expected.matches("[0-9a-f]{40}")) {
			throw new IOException("the file has no checksum");
		}
		return expected;
	}

	/** Take back a jar this installation placed, unless it has since become some other file. */
	private static void removeOwn(Jar jar) {
		try {
			if (jar.path.isFile() && jar.sha1.equals(sha1(jar.path))) {
				Files.deleteIfExists(jar.path.toPath());
			}
		} catch (IOException e) {
			// Can't be read, so can't be told to be ours: it stays.
		}
	}

	/**
	 * Put a finished download in place under {@code target} only if nothing is there: one step, so
	 * a file that appears between the look and the move is never replaced. (A plain move isn't
	 * that: it looks first, or replaces.) A hard link is; where the folder can't have links, the
	 * copy that refuses to open an existing file is.
	 */
	static void placeNew(java.nio.file.Path partial, java.nio.file.Path target) throws IOException {
		try {
			Files.createLink(target, partial);
			return;
		} catch (java.nio.file.FileAlreadyExistsException e) {
			throw e;
		} catch (IOException | UnsupportedOperationException | SecurityException e) {
			// No hard links here (FAT, some network folders): copy instead.
		}
		copyNew(partial, target);
	}

	/**
	 * Copy into a file that this call itself creates, or not at all. Only once the create has
	 * succeeded is {@code target} this call's to delete when the copy fails; before that, whatever
	 * is under that name is somebody else's.
	 */
	static void copyNew(java.nio.file.Path partial, java.nio.file.Path target) throws IOException {
		java.io.OutputStream out = Files.newOutputStream(target, java.nio.file.StandardOpenOption.CREATE_NEW,
				java.nio.file.StandardOpenOption.WRITE);
		try {
			try {
				Files.copy(partial, out);
			} finally {
				out.close();
			}
		} catch (IOException | RuntimeException e) {
			// Half a jar would stop the game from starting.
			Files.deleteIfExists(target);
			throw e;
		}
	}

	/** Keep requirements that need no download so both folder scans can validate them. */
	private static final class InstallPlan {
		final Map<String, JsonObject> releases = new java.util.LinkedHashMap<String, JsonObject>();
		final java.util.Set<String> installed = new java.util.LinkedHashSet<String>();
		final java.util.Set<String> external = new java.util.LinkedHashSet<String>();
		/** Project → required release's primary file hash, when the named version fits this game. */
		final Map<String, String> pins = new java.util.HashMap<String, String>();
	}

	/**
	 * {@code release} of {@code project} and, before a restart can load it, every mod it requires
	 * that isn't in the mods folder: each one's newest version for this game and loader (the one
	 * the mod names, when that fits), and what those require in turn. In the order found.
	 *
	 * @throws MissingDependency when a required mod has no version for this game and loader
	 * @throws Refused when a required mod is unusable or two requirements conflict
	 */
	private InstallPlan withRequired(String project, JsonObject release) throws IOException {
		InstallPlan plan = new InstallPlan();
		plan.releases.put(project, release);
		java.util.ArrayDeque<JsonObject> queue = new java.util.ArrayDeque<JsonObject>();
		queue.add(release);
		String mc = platform.minecraftVersion();
		while (!queue.isEmpty()) {
			JsonObject from = queue.poll();
			if (!from.has("dependencies") || !from.get("dependencies").isJsonArray()) {
				continue;
			}
			for (JsonElement entry : from.getAsJsonArray("dependencies")) {
				if (!entry.isJsonObject() || !"required".equals(str(entry.getAsJsonObject(), "dependency_type"))) {
					continue;
				}
				String needed = str(entry.getAsJsonObject(), "project_id");
				String versionId = str(entry.getAsJsonObject(), "version_id");
				if (needed.isEmpty() && versionId.isEmpty()) {
					// A file from outside Modrinth: nothing to fetch, so it has to be in the folder, turned on.
					String outside = plainName(str(entry.getAsJsonObject(), "file_name"));
					if (outside.isEmpty()) {
						throw new IOException("it needs a mod that isn't on Modrinth");
					}
					plan.external.add(outside);
					continue;
				}
				JsonObject chosen = null;
				if (!versionId.isEmpty()) {
					// An installed project can be a different release, even on the same game and loader.
					JsonObject named = gson.fromJson(net.get(API + "/version/" + enc(versionId)), JsonObject.class);
					String owner = named == null ? "" : str(named, "project_id");
					if (owner.isEmpty() || (!needed.isEmpty() && !needed.equals(owner))) {
						throw new IOException("couldn't look up a mod it needs");
					}
					needed = owner;
					// Like the launcher, ignore a stale pin for another game or loader.
					if (fits(named, mc, kind, loader)) {
						chosen = named;
						String hash = expectedSha1(primaryFile(named.getAsJsonArray("files")));
						String previous = plan.pins.put(needed, hash);
						JsonObject planned = plan.releases.get(needed);
						if ((previous != null && !previous.equals(hash)) || (planned != null
								&& !expectedSha1(primaryFile(planned.getAsJsonArray("files"))).equals(hash))) {
							throw new Refused("looks.mods.needs_version", needed, true);
						}
					}
				}
				if (plan.releases.containsKey(needed)) {
					continue;
				}
				if (have(needed, plan)) {
					plan.installed.add(needed);
					continue;
				}
				if (chosen == null) {
					try {
						chosen = newestRelease(needed);
					} catch (NoCompatibleFile e) {
						throw new MissingDependency(needed);
					}
				}
				if (plan.releases.size() > MAX_NEEDED) {
					throw new IOException("it needs too many other mods");
				}
				plan.releases.put(needed, chosen);
				queue.add(chosen);
			}
		}
		return plan;
	}

	/**
	 * Whether a needed project is in the mods folder ready to load. One that is there but turned
	 * off, for another game or loader, or different from a required release can't go
	 * beside a second copy. Stop the install and say why.
	 */
	private boolean have(String project, InstallPlan plan) throws Refused {
		Jar jar = present.get(project);
		if (jar == null) {
			return false;
		}
		if (!jar.enabled) {
			throw new Refused("looks.mods.needs_off", project, true);
		}
		if (!jar.fits) {
			throw new Refused("looks.mods.needs_unfit", project, true);
		}
		String pinned = plan.pins.get(project);
		if (pinned != null && !pinned.equals(jar.sha1)) {
			throw new Refused("looks.mods.needs_version", project, true);
		}
		return true;
	}

	/** A project's name for a message; its id when Modrinth can't be asked. */
	private String title(String project) {
		try {
			String title = str(gson.fromJson(net.get(API + "/project/" + enc(project)), JsonObject.class), "title");
			return title.isEmpty() ? project : title;
		} catch (IOException | RuntimeException e) {
			return project;
		}
	}

	private String titles(List<String> projects) {
		StringBuilder out = new StringBuilder();
		for (String project : projects) {
			out.append(out.length() == 0 ? "" : ", ").append(title(project));
		}
		return out.toString();
	}

	/** Installation always requires a file for the running game, even when browsing all versions. */
	private JsonObject newestRelease(String projectId) throws IOException {
		String versions = gson.toJson(new String[] {platform.minecraftVersion()});
		String loaders = kind == Kind.SHADER ? "&loaders=" + enc("[\"iris\"]")
				: kind == Kind.MOD ? "&loaders=" + enc(gson.toJson(ModLoaders.accepted(loader))) : "";
		JsonArray list = gson.fromJson(net.get(API + "/project/" + enc(projectId) + "/version?game_versions=" + enc(versions) + loaders),
				JsonArray.class);
		return compatibleRelease(list, platform.minecraftVersion(), kind, loader);
	}

	static JsonObject compatibleFile(JsonArray versions, String version, Kind kind) throws IOException {
		return compatibleFile(versions, version, kind, "");
	}

	static JsonObject compatibleFile(JsonArray versions, String version, Kind kind, String loader) throws IOException {
		return primaryFile(compatibleRelease(versions, version, kind, loader).getAsJsonArray("files"));
	}

	/** The first (newest) version listed for this game, and for mods for a loader name this game takes. */
	static JsonObject compatibleRelease(JsonArray versions, String version, Kind kind, String loader) throws IOException {
		if (versions != null) {
			for (JsonElement entry : versions) {
				if (entry.isJsonObject() && fits(entry.getAsJsonObject(), version, kind, loader)) {
					return entry.getAsJsonObject();
				}
			}
		}
		throw new NoCompatibleFile("no compatible " + (kind == Kind.SHADER ? "Iris " : "") + "file for Minecraft " + version);
	}

	private static boolean fits(JsonObject release, String version, Kind kind, String loader) {
		return contains(release.getAsJsonArray("game_versions"), version)
				&& (kind != Kind.SHADER || contains(release.getAsJsonArray("loaders"), "iris"))
				&& (kind != Kind.MOD || ModLoaders.runsOn(strings(release.getAsJsonArray("loaders")), loader));
	}

	private static boolean contains(JsonArray values, String wanted) {
		if (values != null) {
			for (JsonElement value : values) {
				if (wanted.equals(value.getAsString())) {
					return true;
				}
			}
		}
		return false;
	}

	private static JsonObject primaryFile(JsonArray files) throws IOException {
		for (JsonElement f : files) {
			if (f.getAsJsonObject().has("primary") && f.getAsJsonObject().get("primary").getAsBoolean()) {
				return f.getAsJsonObject();
			}
		}
		if (files.size() == 0) {
			throw new IOException("it has no files");
		}
		return files.get(0).getAsJsonObject();
	}

	private void loadIndex() {
		if (!indexFile.isFile()) {
			return;
		}
		try {
			Map<String, String> saved = gson.fromJson(new String(Files.readAllBytes(indexFile.toPath()), StandardCharsets.UTF_8),
					new TypeToken<Map<String, String>>() {}.getType());
			if (saved != null) {
				index.putAll(saved);
			}
		} catch (IOException | RuntimeException e) {
			// A broken index only costs the "Installed" labels.
		}
	}

	private void saveIndex() {
		try {
			Files.write(indexFile.toPath(), gson.toJson(index).getBytes(StandardCharsets.UTF_8));
		} catch (IOException e) {
			// Tried again on the next install.
		}
	}

	private static String plainName(String name) {
		String base = name.replace('\\', '/');
		base = base.substring(base.lastIndexOf('/') + 1).replaceAll("[^A-Za-z0-9 ._+()\\-]", "_");
		if (base.startsWith(".")) {
			base = "_" + base;
		}
		return base;
	}

	/** A plain file name (no folders), ending in .zip (.jar for mods). */
	static String safeName(String name) {
		return safeName(name, Kind.RESOURCE);
	}

	static String safeName(String name, Kind kind) {
		String base = plainName(name);
		String ext = kind == Kind.MOD ? ".jar" : ".zip";
		return base.toLowerCase(java.util.Locale.ROOT).endsWith(ext) ? base : base + ext;
	}

	private static String enc(String s) {
		try {
			return URLEncoder.encode(s, StandardCharsets.UTF_8.name());
		} catch (java.io.UnsupportedEncodingException e) {
			return s;
		}
	}

	private static List<String> strings(JsonArray values) {
		List<String> out = new ArrayList<String>();
		if (values != null) {
			for (JsonElement value : values) {
				if (value.isJsonPrimitive()) {
					out.add(value.getAsString());
				}
			}
		}
		return out;
	}

	private static String str(JsonObject o, String key) {
		return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "";
	}
}
