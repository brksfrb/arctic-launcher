package com.arcticlauncher.client.menu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.hud.Hud;
import com.arcticlauncher.client.looks.LauncherSkins;
import com.arcticlauncher.client.looks.Looks;
import com.arcticlauncher.client.looks.Wardrobe;
import com.arcticlauncher.client.ui.Page;
import com.arcticlauncher.client.ui.Widget;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The Cosmetics screen on the title screen, against a stand-in Arctic server: there is no world, and
 * it still shows you (a picture drawn here, never the game's in-world player), lists the launcher's
 * tabs, wears what is clicked and says so when a save fails.
 */
class CosmeticsScreenTest {
	private static final UUID ME = UUID.fromString("00000000-0000-0000-0000-0000000000bb");
	private static final String GEOMETRY = "{\"minecraft:geometry\":[{\"description\":{\"texture_width\":16,\"texture_height\":16},\"bones\":["
			+ "{\"name\":\"head\",\"pivot\":[0,24,0],\"cubes\":[{\"origin\":[-2,32,-2],\"size\":[4,3,4],\"uv\":[0,0]}]}]}]}";

	private final Map<String, byte[]> files = new HashMap<String, byte[]>();
	private final List<String> puts = Collections.synchronizedList(new ArrayList<String>());
	private final List<String> texts = Collections.synchronizedList(new ArrayList<String>());
	private final List<String> drawn = Collections.synchronizedList(new ArrayList<String>());
	private final Map<String, int[]> pictures = Collections.synchronizedMap(new HashMap<String, int[]>());
	private volatile boolean playerAsked;
	private volatile int putStatus = 200;
	private volatile String stored = "{\"cosmetics\":[],\"arctic\":true}";
	private HttpServer server;
	private Looks looks;
	private Object previousPlatform, previousConfig, previousHud, previousLooks, previousSkins;
	private String previousSection;

	private static Field field(String name) throws Exception {
		Field f = ArcticClient.class.getDeclaredField(name);
		f.setAccessible(true);
		return f;
	}

	private String keep(byte[] bytes) throws Exception {
		StringBuilder hex = new StringBuilder();
		for (byte b : MessageDigest.getInstance("SHA-1").digest(bytes)) {
			hex.append(String.format("%02x", b));
		}
		files.put(hex.toString(), bytes);
		return hex.toString();
	}

	private static byte[] png(int w, int h, int argb) throws Exception {
		java.awt.image.BufferedImage image = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_ARGB);
		for (int y = 0; y < h; y++) {
			for (int x = 0; x < w; x++) {
				image.setRGB(x, y, argb);
			}
		}
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		javax.imageio.ImageIO.write(image, "png", out);
		return out.toByteArray();
	}

	private static void reply(com.sun.net.httpserver.HttpExchange ex, int status, byte[] body) throws java.io.IOException {
		ex.sendResponseHeaders(status, body.length);
		ex.getResponseBody().write(body);
		ex.close();
	}

	@BeforeEach
	void open() throws Exception {
		String model = keep(GEOMETRY.getBytes(StandardCharsets.UTF_8));
		String texture = keep(png(16, 16, 0xFFE07000));
		String cape = keep(png(64, 32, 0xFF2040C0));
		final String catalog = "[{\"id\":\"aurora\",\"name\":\"Aurora\",\"texture\":\"" + cape + "\"}]";
		final String cosmetics = "{\"cosmetics\":["
				+ "{\"id\":\"crown\",\"name\":\"Crown\",\"slot\":\"head\",\"model\":\"" + model + "\",\"texture\":\"" + texture + "\"},"
				+ "{\"id\":\"halo\",\"name\":\"Halo\",\"slot\":\"head\",\"model\":\"" + model + "\",\"texture\":\"" + texture + "\"},"
				+ "{\"id\":\"old_hat\",\"name\":\"Old Hat\",\"slot\":\"head\",\"legacy\":true,\"model\":\"" + model + "\",\"texture\":\"" + texture + "\"}],"
				+ "\"meshes\":[],\"emotes\":[]}";
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", ex -> {
			String path = ex.getRequestURI().getPath();
			if (path.equals("/v1/catalog")) {
				reply(ex, 200, catalog.getBytes(StandardCharsets.UTF_8));
			} else if (path.equals("/v1/cosmetics")) {
				reply(ex, 200, cosmetics.getBytes(StandardCharsets.UTF_8));
			} else if (path.equals("/v1/players")) {
				reply(ex, 200, ("{\"" + ME.toString().replace("-", "") + "\":" + stored + "}").getBytes(StandardCharsets.UTF_8));
			} else if (path.equals("/v1/look")) {
				InputStream in = ex.getRequestBody();
				ByteArrayOutputStream body = new ByteArrayOutputStream();
				byte[] buffer = new byte[4096];
				for (int n; (n = in.read(buffer)) > 0; ) {
					body.write(buffer, 0, n);
				}
				String sent = new String(body.toByteArray(), StandardCharsets.UTF_8);
				puts.add(sent);
				if (putStatus == 200) {
					com.google.gson.JsonObject o = new com.google.gson.JsonParser().parse(sent).getAsJsonObject();
					stored = "{\"cosmetics\":" + o.get("cosmetics") + ",\"arctic\":true}";
					reply(ex, 200, stored.getBytes(StandardCharsets.UTF_8));
				} else {
					reply(ex, putStatus, "{\"error\":\"try later\"}".getBytes(StandardCharsets.UTF_8));
				}
			} else {
				String name = path.substring(path.lastIndexOf('/') + 1).replace(".png", "");
				byte[] file = files.get(name);
				reply(ex, file == null ? 404 : 200, file == null ? new byte[0] : file);
			}
		});
		server.start();
		previousPlatform = field("platform").get(null);
		previousConfig = field("config").get(null);
		previousHud = field("hud").get(null);
		previousLooks = field("looks").get(null);
		previousSkins = field("launcherSkins").get(null);
		previousSection = CosmeticsTab.section;
		ClientConfig config = new ClientConfig();
		Platform platform = (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class}, (proxy, method, args) -> {
			switch (method.getName()) {
				case "inWorld":
					return false;
				case "playerId":
					return ME;
				case "hasFeatures":
					return true;
				case "playerName":
					return "Player";
				case "pixels":
					pictures.put((String) args[0], ((int[]) args[1]).clone());
					return "dyn:" + args[0];
				case "registerTexture":
					ArcticClient.looks().textureReady((String) args[0], 1);
					return null;
				default:
					Class<?> type = method.getReturnType();
					if (type == boolean.class) return false;
					if (type == int.class) return 0;
					if (type == long.class) return 0L;
					if (type == float.class) return 0f;
					if (type == double.class) return 0d;
					return null;
			}
		});
		field("config").set(null, config);
		field("platform").set(null, platform);
		field("hud").set(null, new Hud(config));
		looks = new Looks(platform, config, "http://127.0.0.1:" + server.getAddress().getPort(), "fixture-token");
		field("looks").set(null, looks);
		field("launcherSkins").set(null, new LauncherSkins(platform, 0, null));
	}

	@AfterEach
	void close() throws Exception {
		server.stop(0);
		for (String name : new String[] {"worker", "lookupWorker", "textureWorker"}) {
			Field f = Looks.class.getDeclaredField(name);
			f.setAccessible(true);
			((ExecutorService) f.get(looks)).shutdownNow();
		}
		field("platform").set(null, previousPlatform);
		field("config").set(null, previousConfig);
		field("hud").set(null, previousHud);
		field("looks").set(null, previousLooks);
		field("launcherSkins").set(null, previousSkins);
		CosmeticsTab.section = previousSection;
	}

	private Gfx gfx() {
		return (Gfx) Proxy.newProxyInstance(Gfx.class.getClassLoader(), new Class<?>[] {Gfx.class}, (proxy, method, args) -> {
			switch (method.getName()) {
				case "width":
					return 960;
				case "height":
					return 504;
				case "pixelScale":
					return 2f;
				case "textWidth":
					return ((String) args[0]).length() * 6;
				case "text":
					texts.add((String) args[0]);
					return null;
				case "texture":
					drawn.add((String) args[0]);
					return null;
				case "player":
					playerAsked = true;
					return null;
				case "opacity":
					return 1f;
				default:
					Class<?> type = method.getReturnType();
					if (type == boolean.class) return false;
					if (type == int.class) return 0;
					if (type == float.class) return 0f;
					return null;
			}
		});
	}

	/** Draw frames (and tick) until {@code done}, for at most a few seconds. */
	private void frames(Page page, java.util.function.BooleanSupplier done) throws Exception {
		Gfx g = gfx();
		for (int i = 0; i < 400; i++) {
			texts.clear();
			drawn.clear();
			page.tick();
			page.render(g, 0, 0);
			if (done.getAsBoolean()) {
				return;
			}
			Thread.sleep(15);
		}
	}

	@SuppressWarnings("unchecked")
	private static List<Widget> widgets(Page page) throws Exception {
		Field f = Page.class.getDeclaredField("widgets");
		f.setAccessible(true);
		return new ArrayList<Widget>((List<Widget>) f.get(page));
	}

	/** The card widgets showing now, in order. */
	private static List<Widget> cards(Page page) throws Exception {
		List<Widget> out = new ArrayList<Widget>();
		for (Widget w : widgets(page)) {
			if (w.getClass().getName().startsWith(CosmeticsTab.class.getName() + "$") && w.getClass().getSuperclass().getSimpleName().equals("Card")) {
				out.add(w);
			}
		}
		return out;
	}

	private static String cardName(Widget card) throws Exception {
		Field f = card.getClass().getSuperclass().getDeclaredField("name");
		f.setAccessible(true);
		return (String) f.get(card);
	}

	private static boolean worn(Widget card) throws Exception {
		Field f = card.getClass().getSuperclass().getDeclaredField("isWorn");
		f.setAccessible(true);
		return f.getBoolean(card);
	}

	private static boolean painted(int[] argb) {
		if (argb == null) {
			return false;
		}
		for (int c : argb) {
			if (c >>> 24 != 0) {
				return true;
			}
		}
		return false;
	}

	@Test
	void showsYouWithNoWorldLoaded() throws Exception {
		CosmeticsTab.section = Wardrobe.SKINS;
		Page page = Menus.page(MenuFrame.COSMETICS);
		page.init(960, 504);
		frames(page, () -> drawn.contains("dyn:doll") && painted(pictures.get("doll")));
		assertTrue(drawn.contains("dyn:doll"), "the player is on screen");
		assertTrue(painted(pictures.get("doll")), "and it is a drawn picture, not an empty one");
		assertFalse(playerAsked, "the game's in-world player is never asked for");
		assertFalse(ArcticClient.platform().inWorld());
		// The launcher's tabs, in its order.
		List<String> seen = new ArrayList<String>(texts);
		int at = -1;
		// (Whatever the texts read here: their keys when no language is loaded, English after another test loaded it.)
		for (String key : new String[] {"looks.skins", "looks.capes", "looks.head", "looks.face", "looks.capes_3d", "looks.slot_back", "looks.shoulders",
				"looks.arms", "looks.body", "looks.auras", "looks.legacy"}) {
			String tab = com.arcticlauncher.client.Lang.t(key);
			int found = -1;
			for (int i = at + 1; i < seen.size(); i++) {
				if (seen.get(i).equals(tab) || seen.get(i).startsWith(tab + " ")) {
					found = i;
					break;
				}
			}
			assertTrue(found > at, "tab " + tab + " after the one before it: " + seen);
			at = found;
		}
	}

	@Test
	void aCardHasAPictureAndAClickWearsOnePerSlot() throws Exception {
		CosmeticsTab.section = "head";
		final Page page = Menus.page(MenuFrame.COSMETICS);
		page.init(960, 504);
		frames(page, () -> {
			try {
				return cards(page).size() == 2 && painted(pictures.get("thumb/item/crown")) && looks.myLook() != null;
			} catch (Exception e) {
				return false;
			}
		});
		List<Widget> cards = cards(page);
		assertEquals(2, cards.size(), "the head tab lists the two current head items (the retired one is under Legacy)");
		assertTrue(painted(pictures.get("thumb/item/crown")), "its picture was drawn");
		assertTrue(drawn.contains("dyn:thumb/item/crown"));
		// Crown, then Halo: the second takes the first one's place.
		Widget crown = cards.get(0);
		assertTrue(page.mouseClicked(crown.x + 3, crown.y + 3, Keys.MOUSE_LEFT));
		page.mouseReleased(crown.x + 3, crown.y + 3, Keys.MOUSE_LEFT);
		assertEquals(Collections.singletonList("crown"), looks.myLook().cosmetics, "worn at once");
		frames(page, () -> puts.size() == 1 && !looks.busy());
		assertEquals("{\"cosmetics\":[\"crown\"]}", puts.get(0));
		assertTrue(worn(cards(page).get(0)), "the card says it is on");
		assertFalse(worn(cards(page).get(1)));
		Widget halo = cards(page).get(1);
		page.mouseClicked(halo.x + 3, halo.y + 3, Keys.MOUSE_LEFT);
		page.mouseReleased(halo.x + 3, halo.y + 3, Keys.MOUSE_LEFT);
		frames(page, () -> puts.size() == 2 && !looks.busy());
		assertEquals("{\"cosmetics\":[\"halo\"]}", puts.get(1));
		// Again: off.
		halo = cards(page).get(1);
		page.mouseClicked(halo.x + 3, halo.y + 3, Keys.MOUSE_LEFT);
		page.mouseReleased(halo.x + 3, halo.y + 3, Keys.MOUSE_LEFT);
		frames(page, () -> puts.size() == 3 && !looks.busy());
		assertEquals("{\"cosmetics\":[]}", puts.get(2));
	}

	@Test
	void aFailedSaveIsToldAndUndone() throws Exception {
		CosmeticsTab.section = "head";
		final Page page = Menus.page(MenuFrame.COSMETICS);
		page.init(960, 504);
		frames(page, () -> {
			try {
				return cards(page).size() == 2 && looks.myLook() != null;
			} catch (Exception e) {
				return false;
			}
		});
		putStatus = 500;
		Widget crown = cards(page).get(0);
		page.mouseClicked(crown.x + 3, crown.y + 3, Keys.MOUSE_LEFT);
		page.mouseReleased(crown.x + 3, crown.y + 3, Keys.MOUSE_LEFT);
		frames(page, () -> looks.failure() != null && texts.contains(looks.failure().message));
		assertNotNull(looks.failure());
		assertTrue(texts.contains(looks.failure().message), "the toast shows why: " + texts);
		assertTrue(looks.myLook().cosmetics.isEmpty(), "and the crown is off again");
		assertFalse(looks.failure().message.contains("fixture-token"));
	}

	@Test
	void pictureNamesAreSafeTextureNames() {
		assertEquals("item/frost_wings-2", CosmeticsTab.textureName("item/frost_wings-2"));
		assertEquals("skin/ab12_", CosmeticsTab.textureName("skin/AB12:"));
	}

	@Test
	void localSkinChangerWorksWithoutArcticSessionAndSupportsArmModelSwitch() throws Exception {
		UUID offline = UUID.nameUUIDFromBytes("OfflinePlayer:Alex".getBytes(StandardCharsets.UTF_8));
		assertTrue(Looks.isOfflineUuid(offline));
		assertFalse(Looks.isOfflineUuid(ME));

		looks.useSession(null);
		byte[] skin = png(64, 64, 0xFF3399FF);
		looks.applyLocalSkin(skin, false);
		assertNotNull(looks.myLook());
		assertNotNull(looks.myLook().skin);
		assertFalse(looks.myLook().slim);

		looks.setLocalArmModel(true);
		assertTrue(looks.myLook().slim);

		looks.clearLocalSkin();
		assertFalse(looks.signedIn());
	}

	@Test
	void skinsTabShowsAccountBannerFlipAndChangeSkinButton() throws Exception {
		CosmeticsTab.section = Wardrobe.SKINS;
		Page page = Menus.page(MenuFrame.COSMETICS);
		page.init(960, 504);
		frames(page, () -> drawn.contains("dyn:doll"));
		assertTrue(texts.contains(com.arcticlauncher.client.Lang.t("looks.flip_view")), "flip button shown: " + texts);
		assertTrue(texts.contains(com.arcticlauncher.client.Lang.t("looks.change_skin")), "change skin button shown: " + texts);
		assertEquals(com.arcticlauncher.client.Lang.t("looks.minecraft_skin"), cardName(cards(page).get(0)));
		assertFalse(looks.isOfflineAccount(), "v4 UUID + online session auto-detected as Microsoft");
	}

	@Test
	void autoDetectsOfflineSessionAndRoutesAccordingly() throws Exception {
		assertTrue(Looks.isStandardSkinSize(png(64, 64, 0xFF3399FF)));
		assertTrue(Looks.isStandardSkinSize(png(64, 32, 0xFF3399FF)));
		assertFalse(Looks.isStandardSkinSize(png(128, 128, 0xFF3399FF)));

		UUID offlineId = UUID.nameUUIDFromBytes("OfflinePlayer:OfflineHero".getBytes(StandardCharsets.UTF_8));
		Platform offlinePlatform = (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class}, (proxy, method, args) -> {
			switch (method.getName()) {
				case "playerId":
					return offlineId;
				case "playerName":
					return "OfflineHero";
				case "offlineSession":
					return true;
				case "pixels":
					pictures.put((String) args[0], ((int[]) args[1]).clone());
					return "dyn:" + args[0];
				case "registerTexture":
					ArcticClient.looks().textureReady((String) args[0], 1);
					return null;
				default:
					Class<?> type = method.getReturnType();
					if (type == boolean.class) return false;
					if (type == int.class) return 0;
					if (type == long.class) return 0L;
					if (type == float.class) return 0f;
					if (type == double.class) return 0d;
					return null;
			}
		});
		field("platform").set(null, offlinePlatform);
		Looks offlineLooks = new Looks(offlinePlatform, ArcticClient.config(), "http://127.0.0.1:" + server.getAddress().getPort(), null);
		field("looks").set(null, offlineLooks);
		try {
			assertTrue(offlineLooks.isOfflineAccount());
			CosmeticsTab.section = Wardrobe.SKINS;
			Page page = Menus.page(MenuFrame.COSMETICS);
			page.init(960, 504);
			frames(page, () -> drawn.contains("dyn:doll"));
			assertEquals(com.arcticlauncher.client.Lang.t("looks.default_skin"), cardName(cards(page).get(0)));
			assertTrue(texts.contains(com.arcticlauncher.client.Lang.t("looks.skin_mode_local")), "Offline local banner shown: " + texts);

			byte[] hd = png(128, 128, 0xFF44AAFF);
			offlineLooks.applySkinForActiveAccount("Hero", hd, true, null);
			assertNotNull(offlineLooks.myLook());
			assertTrue(offlineLooks.myLook().slim);
		} finally {
			for (String name : new String[] {"worker", "lookupWorker", "textureWorker"}) {
				Field f = Looks.class.getDeclaredField(name);
				f.setAccessible(true);
				((ExecutorService) f.get(offlineLooks)).shutdownNow();
			}
		}
	}
}
