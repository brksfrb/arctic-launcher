package com.arcticlauncher.client.packs;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.Platform;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/** Adding a mod in game: what it needs comes with it, and nothing in the mods folder is doubled or replaced. */
class ModInstallTest {
	private static final String MC = "1.21.11";
	private static final String CDN = "https://cdn.modrinth.com/data/";

	@TempDir
	Path game;

	/** Modrinth, from a table: projects with their versions, and every file's bytes. */
	private static final class FakeModrinth implements PackBrowser.Net {
		final Map<String, String> projectVersions = new HashMap<String, String>();
		final Map<String, String> versions = new HashMap<String, String>();
		final Map<String, String> hashOwners = new HashMap<String, String>();
		/** SHA-1 → the game version Modrinth lists that file for, when not this one. */
		final Map<String, String> hashGames = new HashMap<String, String>();
		final List<String> downloaded = new ArrayList<String>();
		Runnable duringDownload;
		boolean down;

		@Override
		public String get(String url) throws IOException {
			String path = url.substring("https://api.modrinth.com/v2".length());
			if (path.startsWith("/search")) {
				return "{\"hits\":[]}";
			}
			if (path.startsWith("/version/")) {
				return found(versions.get(path.substring("/version/".length())), url);
			}
			if (path.startsWith("/project/") && path.contains("/version")) {
				String id = path.substring("/project/".length(), path.indexOf("/version"));
				return found(projectVersions.get(id), url);
			}
			if (path.startsWith("/project/")) {
				return "{\"title\":\"Title of " + path.substring("/project/".length()) + "\"}";
			}
			throw new IOException("unexpected " + url);
		}

		private static String found(String body, String url) throws IOException {
			if (body == null) {
				throw new IOException("404 " + url);
			}
			return body;
		}

		@Override
		public String post(String url, String json) throws IOException {
			if (down) {
				throw new IOException("Modrinth is down");
			}
			JsonObject out = new JsonObject();
			for (Map.Entry<String, String> e : hashOwners.entrySet()) {
				if (json.contains(e.getKey())) {
					JsonObject version = new JsonObject();
					version.addProperty("project_id", e.getValue());
					JsonArray games = new JsonArray();
					games.add(new com.google.gson.JsonPrimitive(hashGames.containsKey(e.getKey()) ? hashGames.get(e.getKey()) : MC));
					version.add("game_versions", games);
					JsonArray loaders = new JsonArray();
					loaders.add(new com.google.gson.JsonPrimitive("fabric"));
					version.add("loaders", loaders);
					out.add(e.getKey(), version);
				}
			}
			return out.toString();
		}

		@Override
		public String download(String url, File file, long maxBytes) throws IOException {
			downloaded.add(url.substring(CDN.length()));
			if (duringDownload != null) {
				duringDownload.run();
			}
			byte[] bytes = bytes(url.substring(CDN.length()));
			Files.write(file.toPath(), bytes);
			return sha1(bytes);
		}
	}

	private static byte[] bytes(String fileName) {
		return ("jar " + fileName).getBytes(StandardCharsets.UTF_8);
	}

	private static String sha1(byte[] bytes) {
		try {
			StringBuilder hex = new StringBuilder();
			for (byte b : MessageDigest.getInstance("SHA-1").digest(bytes)) {
				hex.append(String.format("%02x", b));
			}
			return hex.toString();
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	/** One version of a mod as Modrinth lists it; {@code needs} are raw dependency objects. */
	private static String release(String fileName, String game, String loader, String... needs) {
		return "{\"game_versions\":[\"" + game + "\"],\"loaders\":[\"" + loader + "\"],\"dependencies\":[" + String.join(",", needs) + "],"
				+ "\"files\":[{\"filename\":\"" + fileName + "\",\"primary\":true,\"url\":\"" + CDN + fileName + "\","
				+ "\"hashes\":{\"sha1\":\"" + sha1(bytes(fileName)) + "\"}}]}";
	}

	private static String needs(String project) {
		return "{\"project_id\":\"" + project + "\",\"dependency_type\":\"required\"}";
	}

	private File mods() {
		return new File(game.toFile(), "mods");
	}

	private PackBrowser browser(FakeModrinth modrinth, String loader, final String mc) {
		final File config = new File(game.toFile(), "config");
		config.mkdirs();
		Platform platform = (Platform) java.lang.reflect.Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class},
				(proxy, method, args) -> method.getName().equals("minecraftVersion") ? mc : method.getName().equals("configDir") ? config : null);
		return new PackBrowser(platform, config, PackBrowser.Kind.MOD, null, loader, modrinth);
	}

	private static PackBrowser.Pack pack(String id) {
		return new PackBrowser.Pack(new Gson().fromJson("{project_id:'" + id + "',title:'Mod " + id + "',versions:['1.21.11','1.8.9']}", JsonObject.class), MC);
	}

	private static void finish(PackBrowser browser) throws InterruptedException {
		for (int i = 0; i < 500 && browser.busy() != null; i++) {
			Thread.sleep(10);
		}
		assertNull(browser.busy(), "the install never finished");
	}

	private TreeSet<String> jars() {
		String[] names = mods().list();
		return new TreeSet<String>(Arrays.asList(names == null ? new String[0] : names));
	}

	@Test
	void requiredModsAreAddedWithTheModAndOptionalOnesAreNot() throws Exception {
		FakeModrinth modrinth = new FakeModrinth();
		// A needs B (any version), C (a named version, made for another game: the newest for this one is taken) and
		// offers E; B needs D.
		modrinth.projectVersions.put("A", "[" + release("a.jar", MC, "fabric", needs("B"),
				"{\"version_id\":\"c-old\",\"dependency_type\":\"required\"}",
				"{\"project_id\":\"E\",\"dependency_type\":\"optional\"}") + "]");
		modrinth.projectVersions.put("B", "[" + release("b-forge.jar", MC, "forge") + "," + release("b.jar", MC, "fabric", needs("D")) + "]");
		modrinth.versions.put("c-old", "{\"project_id\":\"C\"," + release("c-old.jar", "1.20.1", "fabric").substring(1));
		modrinth.projectVersions.put("C", "[" + release("c.jar", MC, "fabric", needs("A")) + "]");
		modrinth.projectVersions.put("D", "[" + release("d.jar", MC, "fabric") + "]");
		modrinth.projectVersions.put("E", "[" + release("e.jar", MC, "fabric") + "]");
		PackBrowser browser = browser(modrinth, "fabric", MC);

		browser.install(pack("A"));
		finish(browser);

		assertEquals(new TreeSet<String>(Arrays.asList("a.jar", "b.jar", "c.jar", "d.jar")), jars());
		assertArrayEquals(bytes("d.jar"), Files.readAllBytes(new File(mods(), "d.jar").toPath()));
		assertEquals(Lang.t("looks.mods.added_with_needed", "Mod A", "Title of B, Title of C, Title of D"), browser.status());
		for (String project : new String[] {"A", "B", "C", "D"}) {
			assertNotNull(browser.installedFile(project), project + " shows as installed");
		}
	}

	@Test
	void aRequiredModWithNoFileForThisGameAddsNothingAndIsNamed() throws Exception {
		FakeModrinth modrinth = new FakeModrinth();
		modrinth.projectVersions.put("A", "[" + release("a.jar", MC, "fabric", needs("B"), needs("X")) + "]");
		modrinth.projectVersions.put("B", "[" + release("b.jar", MC, "fabric") + "]");
		modrinth.projectVersions.put("X", "[" + release("x-old.jar", "1.20.1", "fabric") + "," + release("x-forge.jar", MC, "forge") + "]");
		PackBrowser browser = browser(modrinth, "fabric", MC);

		browser.install(pack("A"));
		finish(browser);

		assertEquals(new TreeSet<String>(), jars(), "neither the mod nor part of what it needs");
		assertEquals(Lang.t("looks.mods.needs_missing", "Mod A", "Title of X"), browser.status());
		assertNull(browser.installedFile("A"));
		assertTrue(modrinth.downloaded.isEmpty());
	}

	@Test
	void aRequiredModAlreadyInTheFolderIsNotAddedAgain() throws Exception {
		FakeModrinth modrinth = new FakeModrinth();
		modrinth.projectVersions.put("A", "[" + release("a.jar", MC, "fabric", needs("B")) + "]");
		modrinth.projectVersions.put("B", "[" + release("b-2.0.jar", MC, "fabric") + "]");
		// The player's own B, under another file name; Modrinth knows it by its hash.
		mods().mkdirs();
		Files.write(new File(mods(), "my-b-1.0.jar").toPath(), bytes("my-b-1.0.jar"));
		modrinth.hashOwners.put(sha1(bytes("my-b-1.0.jar")), "B");
		PackBrowser browser = browser(modrinth, "fabric", MC);

		browser.install(pack("A"));
		finish(browser);

		assertEquals(new TreeSet<String>(Arrays.asList("a.jar", "my-b-1.0.jar")), jars());
		assertEquals(Lang.t("looks.mods.added_restart", "Mod A"), browser.status());
	}

	@Test
	void anotherVersionOfAnInstalledModIsNotAddedBesideIt() throws Exception {
		FakeModrinth modrinth = new FakeModrinth();
		String list = "[" + release("a-2.0.jar", MC, "fabric") + "," + release("a-1.0.jar", MC, "fabric") + "]";
		modrinth.projectVersions.put("A", list);
		PackBrowser browser = browser(modrinth, "fabric", MC);
		List<PackBrowser.Version> versions = PackBrowser.parseVersions(new Gson().fromJson(list, JsonArray.class), MC, PackBrowser.Kind.MOD, "fabric");
		assertTrue(browser.canInstall("A", versions.get(1)));

		browser.install(pack("A"), versions.get(1));
		finish(browser);
		assertEquals(new TreeSet<String>(Arrays.asList("a-1.0.jar")), jars());

		assertFalse(browser.canInstall("A", versions.get(0)), "no Install button for a second version");
		browser.install(pack("A"), versions.get(0));
		finish(browser);
		browser.install(pack("A"));
		finish(browser);
		assertEquals(new TreeSet<String>(Arrays.asList("a-1.0.jar")), jars());
		assertEquals(Lang.t("looks.mods.already_there", "Mod A"), browser.status());
		assertTrue(browser.versionInstalled("A", versions.get(1)));
	}

	@Test
	void aModTheLauncherPutThereIsNotDoubledUnderAnotherFileName() throws Exception {
		FakeModrinth modrinth = new FakeModrinth();
		modrinth.projectVersions.put("A", "[" + release("a-2.0.jar", MC, "fabric") + "]");
		mods().mkdirs();
		Files.write(new File(mods(), "a-1.0.jar.disabled").toPath(), bytes("old a"));
		modrinth.hashOwners.put(sha1(bytes("old a")), "A");
		PackBrowser browser = browser(modrinth, "fabric", MC);

		// Straight to install, before any search has looked through the folder.
		browser.install(pack("A"));
		finish(browser);

		assertEquals(new TreeSet<String>(Arrays.asList("a-1.0.jar.disabled")), jars());
		assertEquals(Lang.t("looks.mods.already_there", "Mod A"), browser.status());
	}

	@Test
	void aJarThatAppearsWhileDownloadingIsNotReplaced() throws Exception {
		FakeModrinth modrinth = new FakeModrinth();
		modrinth.projectVersions.put("A", "[" + release("a.jar", MC, "fabric") + "]");
		final File target = new File(mods(), "a.jar");
		modrinth.duringDownload = () -> {
			try {
				Files.write(target.toPath(), "theirs".getBytes(StandardCharsets.UTF_8));
			} catch (IOException e) {
				throw new IllegalStateException(e);
			}
		};
		PackBrowser browser = browser(modrinth, "fabric", MC);

		browser.install(pack("A"));
		finish(browser);

		assertEquals("theirs", new String(Files.readAllBytes(target.toPath()), StandardCharsets.UTF_8));
		assertEquals(new TreeSet<String>(Arrays.asList("a.jar")), jars(), "no download left behind");
		// Some other file under that name: it isn't taken for the mod.
		assertEquals(Lang.t("looks.mods.name_taken", "Mod A", "a.jar"), browser.status());
		assertNull(browser.installedFile("A"));
	}

	private void put(String name, String content) throws IOException {
		mods().mkdirs();
		Files.write(new File(mods(), name).toPath(), content.getBytes(StandardCharsets.UTF_8));
	}

	private static String hash(String content) {
		return sha1(content.getBytes(StandardCharsets.UTF_8));
	}

	private String read(String name) throws IOException {
		return new String(Files.readAllBytes(new File(mods(), name).toPath()), StandardCharsets.UTF_8);
	}

	/** A needs B, B needs D. */
	private static FakeModrinth chain() {
		FakeModrinth modrinth = new FakeModrinth();
		modrinth.projectVersions.put("A", "[" + release("a.jar", MC, "fabric", needs("B")) + "]");
		modrinth.projectVersions.put("B", "[" + release("b.jar", MC, "fabric", needs("D")) + "]");
		modrinth.projectVersions.put("D", "[" + release("d.jar", MC, "fabric") + "]");
		return modrinth;
	}

	// ---- What the mod needs is there, but no use ---------------------------------------

	@Test
	void anInstalledReleaseMustMatchARequiredVersionPin() throws Exception {
		FakeModrinth modrinth = chain();
		modrinth.projectVersions.put("A", "[" + release("a.jar", MC, "fabric",
				"{\"project_id\":\"B\",\"version_id\":\"b2\",\"dependency_type\":\"required\"}") + "]");
		modrinth.versions.put("b2", "{\"project_id\":\"B\",\"id\":\"b2\"," + release("b-2.jar", MC, "fabric").substring(1));
		put("existing.jar", "jar b-1.jar");
		modrinth.hashOwners.put(hash("jar b-1.jar"), "B");
		PackBrowser browser = browser(modrinth, "fabric", MC);

		browser.install(pack("A"));
		finish(browser);
		assertEquals(new TreeSet<String>(Arrays.asList("existing.jar")), jars());
		assertEquals(Lang.t("looks.mods.needs_version", "Mod A", "Title of B"), browser.status());
		assertTrue(modrinth.downloaded.isEmpty());
		assertNull(browser.installedFile("A"));

		put("existing.jar", "jar b-2.jar");
		modrinth.hashOwners.put(hash("jar b-2.jar"), "B");
		browser.install(pack("A"));
		finish(browser);
		assertEquals(new TreeSet<String>(Arrays.asList("a.jar", "existing.jar")), jars());
	}

	@Test
	void aPinIsCheckedAgainIfItsJarChangesDuringDownload() throws Exception {
		FakeModrinth modrinth = chain();
		modrinth.projectVersions.put("A", "[" + release("a.jar", MC, "fabric",
				"{\"version_id\":\"b2\",\"dependency_type\":\"required\"}") + "]");
		modrinth.versions.put("b2", "{\"project_id\":\"B\",\"id\":\"b2\"," + release("b-2.jar", MC, "fabric").substring(1));
		put("existing.jar", "jar b-2.jar");
		modrinth.hashOwners.put(hash("jar b-2.jar"), "B");
		modrinth.hashOwners.put(hash("jar b-1.jar"), "B");
		modrinth.duringDownload = () -> {
			try {
				put("existing.jar", "jar b-1.jar");
			} catch (IOException e) {
				throw new IllegalStateException(e);
			}
		};
		PackBrowser browser = browser(modrinth, "fabric", MC);

		browser.install(pack("A"));
		finish(browser);

		assertEquals(new TreeSet<String>(Arrays.asList("existing.jar")), jars());
		assertEquals("jar b-1.jar", read("existing.jar"));
		assertEquals(Lang.t("looks.mods.needs_version", "Mod A", "Title of B"), browser.status());
	}

	@Test
	void aRequiredFileRemovedDuringDownloadStopsTheInstall() throws Exception {
		for (boolean external : new boolean[] {false, true}) {
			FakeModrinth modrinth = chain();
			if (external) {
				modrinth.projectVersions.put("A", "[" + release("a.jar", MC, "fabric",
						"{\"file_name\":\"existing.jar\",\"dependency_type\":\"required\"}") + "]");
			} else {
				modrinth.hashOwners.put(hash("jar b.jar"), "B");
			}
			put("existing.jar", "jar b.jar");
			modrinth.duringDownload = () -> assertTrue(new File(mods(), "existing.jar").delete());
			PackBrowser browser = browser(modrinth, "fabric", MC);

			browser.install(pack("A"));
			finish(browser);

			assertEquals(new TreeSet<String>(), jars());
			assertNull(browser.installedFile("A"));
			assertEquals(external ? Lang.t("looks.mods.needs_outside", "Mod A", "existing.jar")
					: Lang.t("looks.mods.cant_check", "Mod A"), browser.status());
		}
	}

	@Test
	void aNeededModThatIsTurnedOffStopsTheInstall() throws Exception {
		FakeModrinth modrinth = chain();
		put("my-b.jar.disabled", "b, off");
		modrinth.hashOwners.put(hash("b, off"), "B");
		PackBrowser browser = browser(modrinth, "fabric", MC);

		browser.install(pack("A"));
		finish(browser);

		assertEquals(new TreeSet<String>(Arrays.asList("my-b.jar.disabled")), jars(), "A without a loaded B doesn't start");
		assertEquals(Lang.t("looks.mods.needs_off", "Mod A", "Title of B"), browser.status());
		assertTrue(modrinth.downloaded.isEmpty());
		assertNull(browser.installedFile("A"));
	}

	@Test
	void aNeededModInAVersionForAnotherGameStopsTheInstall() throws Exception {
		FakeModrinth modrinth = chain();
		put("b-for-1.20.jar", "old b");
		modrinth.hashOwners.put(hash("old b"), "B");
		modrinth.hashGames.put(hash("old b"), "1.20.1");
		PackBrowser browser = browser(modrinth, "fabric", MC);

		browser.install(pack("A"));
		finish(browser);

		assertEquals(new TreeSet<String>(Arrays.asList("b-for-1.20.jar")), jars());
		assertEquals(Lang.t("looks.mods.needs_unfit", "Mod A", "Title of B"), browser.status());
		assertTrue(modrinth.downloaded.isEmpty());
	}

	@Test
	void aNeededModForAnotherLoaderStopsTheInstall() throws Exception {
		FakeModrinth modrinth = new FakeModrinth();
		modrinth.projectVersions.put("A", "[" + release("a.jar", MC, "forge", needs("B")) + "]");
		modrinth.projectVersions.put("B", "[" + release("b-forge.jar", MC, "forge") + "]");
		// The B in the folder is the Fabric one (the fake lists every known hash under fabric).
		put("b-fabric.jar", "fabric b");
		modrinth.hashOwners.put(hash("fabric b"), "B");
		PackBrowser browser = browser(modrinth, "forge", MC);

		browser.install(pack("A"));
		finish(browser);

		assertEquals(new TreeSet<String>(Arrays.asList("b-fabric.jar")), jars());
		assertEquals(Lang.t("looks.mods.needs_unfit", "Mod A", "Title of B"), browser.status());
	}

	@Test
	void aNeededFileFromOutsideModrinthStopsTheInstallUntilItIsInTheFolder() throws Exception {
		FakeModrinth modrinth = new FakeModrinth();
		modrinth.projectVersions.put("A", "[" + release("a.jar", MC, "fabric", "{\"file_name\":\"outside.jar\",\"dependency_type\":\"required\"}") + "]");
		PackBrowser browser = browser(modrinth, "fabric", MC);

		browser.install(pack("A"));
		finish(browser);
		assertEquals(new TreeSet<String>(), jars());
		assertEquals(Lang.t("looks.mods.needs_outside", "Mod A", "outside.jar"), browser.status());

		// Turned off is as good as not there.
		put("outside.jar.disabled", "from elsewhere");
		browser.install(pack("A"));
		finish(browser);
		assertEquals(new TreeSet<String>(Arrays.asList("outside.jar.disabled")), jars());
		assertEquals(Lang.t("looks.mods.needs_outside", "Mod A", "outside.jar"), browser.status());

		put("outside.jar", "from elsewhere");
		browser.install(pack("A"));
		finish(browser);
		assertEquals(new TreeSet<String>(Arrays.asList("a.jar", "outside.jar", "outside.jar.disabled")), jars());
		assertEquals(Lang.t("looks.mods.added_restart", "Mod A"), browser.status());
	}

	// ---- The look through the folder fails, or is old ----------------------------------

	@Test
	void nothingIsAddedWhileTheModsFolderCantBeChecked() throws Exception {
		FakeModrinth modrinth = new FakeModrinth();
		modrinth.projectVersions.put("A", "[" + release("a-2.0.jar", MC, "fabric") + "]");
		put("a-1.0.jar", "old a");
		modrinth.hashOwners.put(hash("old a"), "A");
		modrinth.down = true;
		PackBrowser browser = browser(modrinth, "fabric", MC);

		browser.install(pack("A"));
		finish(browser);
		assertEquals(new TreeSet<String>(Arrays.asList("a-1.0.jar")), jars(), "no second version beside the one that couldn't be recognised");
		assertEquals(Lang.t("looks.mods.cant_check", "Mod A"), browser.status());

		modrinth.down = false;
		browser.install(pack("A"));
		finish(browser);
		assertEquals(new TreeSet<String>(Arrays.asList("a-1.0.jar")), jars());
		assertEquals(Lang.t("looks.mods.already_there", "Mod A"), browser.status());
	}

	private static void searched(PackBrowser browser) throws InterruptedException {
		browser.search("");
		for (int i = 0; i < 500 && browser.searching(); i++) {
			Thread.sleep(10);
		}
		assertFalse(browser.searching());
	}

	@Test
	void aModPutInTheFolderAfterTheFirstLookIsNotDoubled() throws Exception {
		FakeModrinth modrinth = new FakeModrinth();
		modrinth.projectVersions.put("A", "[" + release("a-2.0.jar", MC, "fabric") + "]");
		put("unrelated.jar", "something else");
		PackBrowser browser = browser(modrinth, "fabric", MC);
		searched(browser);
		assertNull(browser.installedFile("A"));

		// The launcher (or the player) adds A while the page is open.
		put("a-1.0.jar", "old a");
		modrinth.hashOwners.put(hash("old a"), "A");
		browser.install(pack("A"));
		finish(browser);

		assertEquals(new TreeSet<String>(Arrays.asList("a-1.0.jar", "unrelated.jar")), jars());
		assertEquals(Lang.t("looks.mods.already_there", "Mod A"), browser.status());
	}

	@Test
	void aJarSwappedUnderTheSameNameAfterTheFirstLookIsHashedAgain() throws Exception {
		FakeModrinth modrinth = new FakeModrinth();
		modrinth.projectVersions.put("A", "[" + release("a-2.0.jar", MC, "fabric") + "]");
		put("mod.jar", "other");
		File swapped = new File(mods(), "mod.jar");
		long time = swapped.lastModified();
		PackBrowser browser = browser(modrinth, "fabric", MC);
		searched(browser);

		// Same name, size and time, but now it is A.
		put("mod.jar", "a 1.0");
		assertTrue(swapped.setLastModified(time));
		modrinth.hashOwners.put(hash("a 1.0"), "A");
		browser.install(pack("A"));
		finish(browser);

		assertEquals(new TreeSet<String>(Arrays.asList("mod.jar")), jars());
		assertEquals(Lang.t("looks.mods.already_there", "Mod A"), browser.status());
	}

	@Test
	void aModTakenOutOfTheFolderCanBeAddedAgain() throws Exception {
		FakeModrinth modrinth = new FakeModrinth();
		modrinth.projectVersions.put("A", "[" + release("a.jar", MC, "fabric") + "]");
		PackBrowser browser = browser(modrinth, "fabric", MC);
		browser.install(pack("A"));
		finish(browser);
		assertEquals("a.jar", browser.installedFile("A"));

		assertTrue(new File(mods(), "a.jar").delete());
		assertNull(browser.installedFile("A"));
		browser.install(pack("A"));
		finish(browser);
		assertEquals(new TreeSet<String>(Arrays.asList("a.jar")), jars());
		assertEquals(Lang.t("looks.mods.added_restart", "Mod A"), browser.status());
	}

	@Test
	void aModThisPageAddedIsKnownAfterARestartEvenIfModrinthNoLongerListsIt() throws Exception {
		FakeModrinth modrinth = new FakeModrinth();
		modrinth.projectVersions.put("A", "[" + release("a-1.0.jar", MC, "fabric") + "]");
		PackBrowser browser = browser(modrinth, "fabric", MC);
		browser.install(pack("A"));
		finish(browser);

		// Renamed by the player; the next game session; a newer version is out.
		assertTrue(new File(mods(), "a-1.0.jar").renameTo(new File(mods(), "renamed.jar")));
		modrinth.projectVersions.put("A", "[" + release("a-2.0.jar", MC, "fabric") + "]");
		PackBrowser next = browser(modrinth, "fabric", MC);
		next.install(pack("A"));
		finish(next);

		assertEquals(new TreeSet<String>(Arrays.asList("renamed.jar")), jars());
		assertEquals(Lang.t("looks.mods.already_there", "Mod A"), next.status());
	}

	// ---- A file's name doesn't make it the mod -----------------------------------------

	@Test
	void anUnrelatedFileWithANeededModsFileNameIsNotTakenForIt() throws Exception {
		FakeModrinth modrinth = chain();
		put("b.jar", "not b at all");
		PackBrowser browser = browser(modrinth, "fabric", MC);

		browser.install(pack("A"));
		finish(browser);

		assertEquals(new TreeSet<String>(Arrays.asList("b.jar")), jars(), "A isn't added without the B it needs");
		assertEquals("not b at all", read("b.jar"));
		assertEquals(Lang.t("looks.mods.name_taken", "Mod A", "b.jar"), browser.status());
		assertNull(browser.installedFile("B"), "not shown as installed");
		assertNull(browser.installedFile("A"));
		assertTrue(modrinth.downloaded.isEmpty());

		// And it doesn't stick: a new session doesn't take it for B either.
		PackBrowser next = browser(modrinth, "fabric", MC);
		searched(next);
		assertNull(next.installedFile("B"));
	}

	@Test
	void anUnrelatedFileThatTakesANeededModsNameWhileDownloadingIsNotTakenForIt() throws Exception {
		final FakeModrinth modrinth = chain();
		modrinth.duringDownload = () -> {
			try {
				put("d.jar", "theirs");
			} catch (IOException e) {
				throw new IllegalStateException(e);
			}
		};
		PackBrowser browser = browser(modrinth, "fabric", MC);

		browser.install(pack("A"));
		finish(browser);

		assertEquals(new TreeSet<String>(Arrays.asList("d.jar")), jars(), "neither A nor B without the D they need");
		assertEquals("theirs", read("d.jar"));
		assertEquals(Lang.t("looks.mods.name_taken", "Mod A", "d.jar"), browser.status());
		assertNull(browser.installedFile("D"));
	}

	@Test
	void theVeryFileANeededModWouldBeIsThatMod() throws Exception {
		FakeModrinth modrinth = chain();
		// Byte for byte Modrinth's b.jar, though Modrinth doesn't answer for its hash.
		mods().mkdirs();
		Files.write(new File(mods(), "b.jar").toPath(), bytes("b.jar"));
		PackBrowser browser = browser(modrinth, "fabric", MC);

		browser.install(pack("A"));
		finish(browser);

		// B isn't downloaded again or doubled; the D it needs still comes.
		assertEquals(new TreeSet<String>(Arrays.asList("a.jar", "b.jar", "d.jar")), jars());
		assertEquals(Arrays.asList("a.jar", "d.jar"), modrinth.downloaded);
		assertEquals(Lang.t("looks.mods.added_with_needed", "Mod A", "Title of D"), browser.status());
	}

	// ---- All of it or none of it -------------------------------------------------------

	@Test
	void whenANeededModCantBePutInPlaceTheOnesBeforeItAreTakenOutAgain() throws Exception {
		FakeModrinth modrinth = chain();
		put("mine.jar", "the player's own");
		PackBrowser browser = browser(modrinth, "fabric", MC);
		final List<String> placed = new ArrayList<String>();
		browser.placer = (partial, target) -> {
			if (target.getFileName().toString().equals("d.jar")) {
				throw new IOException("disk full");
			}
			PackBrowser.placeNew(partial, target);
			placed.add(target.getFileName().toString());
		};

		browser.install(pack("A"));
		finish(browser);

		assertEquals(Arrays.asList("b.jar"), placed, "B went in before D failed");
		assertEquals(new TreeSet<String>(Arrays.asList("mine.jar")), jars(), "B isn't left behind without D");
		assertTrue(browser.status().contains("disk full"), browser.status());
		for (String project : new String[] {"A", "B", "D"}) {
			assertNull(browser.installedFile(project), project);
		}
	}

	@Test
	void aFileThatTakesANameAtTheLastMomentUndoesTheInstallAndStays() throws Exception {
		FakeModrinth modrinth = chain();
		PackBrowser browser = browser(modrinth, "fabric", MC);
		browser.placer = (partial, target) -> {
			if (target.getFileName().toString().equals("d.jar")) {
				// After the second look, before the jar is placed.
				Files.write(target, "theirs".getBytes(StandardCharsets.UTF_8));
			}
			PackBrowser.placeNew(partial, target);
		};

		browser.install(pack("A"));
		finish(browser);

		assertEquals(new TreeSet<String>(Arrays.asList("d.jar")), jars());
		assertEquals("theirs", read("d.jar"));
		assertEquals(Lang.t("looks.mods.name_taken", "Mod A", "d.jar"), browser.status());
		assertNull(browser.installedFile("D"));
	}

	@Test
	void takingAnInstallBackLeavesAFileThatReplacedOneOfItsJars() throws Exception {
		FakeModrinth modrinth = chain();
		PackBrowser browser = browser(modrinth, "fabric", MC);
		browser.placer = (partial, target) -> {
			if (target.getFileName().toString().equals("d.jar")) {
				// Somebody swaps the b.jar this install placed for their own, then D fails.
				Files.delete(target.resolveSibling("b.jar"));
				Files.write(target.resolveSibling("b.jar"), "theirs".getBytes(StandardCharsets.UTF_8));
				throw new IOException("disk full");
			}
			PackBrowser.placeNew(partial, target);
		};

		browser.install(pack("A"));
		finish(browser);

		assertEquals(new TreeSet<String>(Arrays.asList("b.jar")), jars());
		assertEquals("theirs", read("b.jar"));
	}

	// ---- The copy where hard links can't be made ---------------------------------------

	@Test
	void theCopyNeverDeletesATargetItDidNotCreate() throws Exception {
		Path target = game.resolve("x.jar");
		Files.write(target, "theirs".getBytes(StandardCharsets.UTF_8));

		// The download is gone (so no hard link either): the copy fails, and what is there is somebody else's.
		Path gone = game.resolve("gone.part");
		assertThrows(IOException.class, () -> PackBrowser.placeNew(gone, target));
		assertEquals("theirs", new String(Files.readAllBytes(target), StandardCharsets.UTF_8));
		assertThrows(IOException.class, () -> PackBrowser.copyNew(gone, target));
		assertEquals("theirs", new String(Files.readAllBytes(target), StandardCharsets.UTF_8));

		// A download that can't be read: same.
		Path unreadable = Files.createDirectory(game.resolve("dir.part"));
		assertThrows(IOException.class, () -> PackBrowser.copyNew(unreadable, target));
		assertEquals("theirs", new String(Files.readAllBytes(target), StandardCharsets.UTF_8));
	}

	@Test
	void theCopyCreatesTheFileOrLeavesNothing() throws Exception {
		Path partial = game.resolve("y.part");
		Files.write(partial, "new".getBytes(StandardCharsets.UTF_8));
		Path target = game.resolve("y.jar");
		PackBrowser.copyNew(partial, target);
		assertEquals("new", new String(Files.readAllBytes(target), StandardCharsets.UTF_8));
		assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> PackBrowser.copyNew(partial, target));
		assertEquals("new", new String(Files.readAllBytes(target), StandardCharsets.UTF_8));

		// A copy that fails part way leaves no half jar, and that one was its own to delete.
		Path unreadable = Files.createDirectory(game.resolve("dir2.part"));
		Path half = game.resolve("half.jar");
		assertThrows(IOException.class, () -> PackBrowser.copyNew(unreadable, half));
		assertFalse(Files.exists(half));
	}

	@Test
	void placingADownloadNeverReplacesAFile() throws Exception {
		Path partial = game.resolve("x.part");
		Path target = game.resolve("x.jar");
		Files.write(partial, "new".getBytes(StandardCharsets.UTF_8));
		PackBrowser.placeNew(partial, target);
		assertEquals("new", new String(Files.readAllBytes(target), StandardCharsets.UTF_8));

		Files.delete(partial);
		Files.write(partial, "newer".getBytes(StandardCharsets.UTF_8));
		assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> PackBrowser.placeNew(partial, target));
		assertEquals("new", new String(Files.readAllBytes(target), StandardCharsets.UTF_8));
	}

	@Test
	void forgeGetsForgeModsThoughItsBuildCarriesAFabricLoaderStandIn() {
		// What the Forge 1.8.9 build finds: Forge's classes and the stand-in FabricLoader.
		assertEquals("forge", ModLoaders.name(false, true, true, "1.8.9"));
		assertEquals("forge", ModLoaders.name(false, true, true, "1.21.11"));
		assertEquals("neoforge", ModLoaders.name(true, true, true, "1.21.1"));
		assertEquals("legacy-fabric", ModLoaders.name(false, true, false, "1.8.9"));
		assertEquals("fabric", ModLoaders.name(false, true, false, "26.4"));
		assertEquals("", ModLoaders.name(false, false, false, "1.8.9"));
	}

	@Test
	void legacyFabricTakesFilesListedUnderFabricTooAsTheLauncherDoes() throws Exception {
		assertEquals(Arrays.asList("legacy-fabric", "fabric"), ModLoaders.accepted("legacy-fabric"));
		assertEquals(Arrays.asList("fabric"), ModLoaders.accepted("fabric"));
		assertEquals(Arrays.asList("forge"), ModLoaders.accepted("forge"));
		assertEquals("[[\"project_type:mod\"],[\"categories:legacy-fabric\",\"categories:fabric\"],[\"versions:1.8.9\"]]",
				new PackBrowser.Filters("downloads", false, "", "").facets(PackBrowser.Kind.MOD, "1.8.9", "legacy-fabric"));
		for (String mc : new String[] {"1.8.9", "1.12.2", "1.13.2"}) {
			String list = "[" + release("forge.jar", mc, "forge") + "," + release("fabric-tagged.jar", mc, "fabric") + ","
					+ release("legacy-tagged.jar", mc, "legacy-fabric") + "]";
			JsonArray versions = new Gson().fromJson(list, JsonArray.class);
			assertEquals("fabric-tagged.jar", PackBrowser.compatibleFile(versions, mc, PackBrowser.Kind.MOD, "legacy-fabric").get("filename").getAsString());
			List<PackBrowser.Version> parsed = PackBrowser.parseVersions(versions, mc, PackBrowser.Kind.MOD, "legacy-fabric");
			assertEquals(Arrays.asList("fabric-tagged.jar", "legacy-tagged.jar", "forge.jar"),
					Arrays.asList(parsed.get(0).fileName, parsed.get(1).fileName, parsed.get(2).fileName));
			assertTrue(parsed.get(0).compatible && parsed.get(1).compatible && !parsed.get(2).compatible);
			// Forge on the same game takes neither.
			assertEquals("forge.jar", PackBrowser.compatibleFile(versions, mc, PackBrowser.Kind.MOD, "forge").get("filename").getAsString());

			FakeModrinth modrinth = new FakeModrinth();
			modrinth.projectVersions.put("A-" + mc, "[" + release("fabric-tagged-" + mc + ".jar", mc, "fabric") + "]");
			PackBrowser browser = browser(modrinth, "legacy-fabric", mc);
			browser.install(pack("A-" + mc));
			finish(browser);
			assertTrue(new File(mods(), "fabric-tagged-" + mc + ".jar").isFile(), mc);
		}
		// Fabric proper doesn't take Legacy Fabric's files.
		JsonArray legacyOnly = new Gson().fromJson("[" + release("legacy.jar", "1.16.5", "legacy-fabric") + "]", JsonArray.class);
		assertThrows(IOException.class, () -> PackBrowser.compatibleFile(legacyOnly, "1.16.5", PackBrowser.Kind.MOD, "fabric"));
	}
}
