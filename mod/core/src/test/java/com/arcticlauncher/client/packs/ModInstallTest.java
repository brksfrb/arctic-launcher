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
		final List<String> downloaded = new ArrayList<String>();
		Runnable duringDownload;

		@Override
		public String get(String url) throws IOException {
			String path = url.substring("https://api.modrinth.com/v2".length());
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
			JsonObject out = new JsonObject();
			for (Map.Entry<String, String> e : hashOwners.entrySet()) {
				if (json.contains(e.getKey())) {
					JsonObject version = new JsonObject();
					version.addProperty("project_id", e.getValue());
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
				"{\"project_id\":\"E\",\"dependency_type\":\"optional\"}",
				"{\"file_name\":\"outside.jar\",\"dependency_type\":\"required\"}") + "]");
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
		assertEquals(Lang.t("looks.mods.already_there", "Mod A"), browser.status());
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
