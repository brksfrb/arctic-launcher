package com.arcticlauncher.agent;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import com.mojang.authlib.FakeSessionService;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.SignatureState;
import com.mojang.authlib.minecraft.MinecraftProfileTexture;
import com.mojang.authlib.minecraft.MinecraftProfileTextures;
import com.mojang.authlib.properties.Property;

import net.minecraft.fake.Component;
import net.minecraft.fake.FlatTextComponent;
import net.minecraft.fake.FontRenderer;
import net.minecraft.fake.Player;
import net.minecraft.fake.PlayerRow;
import net.minecraft.fake.SignRenderer;
import net.minecraft.fake.StringTag;
import net.minecraft.fake.TextField;

class TransformerTest {
	private final TestSupport.ManualClock clock = new TestSupport.ManualClock();
	private final TestSupport.FakeSource source = new TestSupport.FakeSource();
	private final Looks looks = new Looks(source, clock, false);
	private final Transformer transformer = new Transformer();
	private final GameProfile arctic = new GameProfile(UUID.randomUUID(), "Frosty");
	private final GameProfile mojangArctic = new GameProfile(UUID.randomUUID(), "mojangFrosty");
	private final GameProfile capeOnly = new GameProfile(UUID.randomUUID(), "mojangCaped");
	private final GameProfile plain = new GameProfile(UUID.randomUUID(), "mojangPlain");
	private final GameProfile offline = new GameProfile(UUID.randomUUID(), "Nobody");
	private Hooks hooks;

	@BeforeEach
	void setUp() throws Exception {
		Agent.reset();
		source.looks.put(arctic.getId(), new Looks.Look(TestSupport.SKIN, true, TestSupport.CAPE, true));
		source.looks.put(mojangArctic.getId(), new Looks.Look(TestSupport.SKIN, false, null, false));
		source.looks.put(capeOnly.getId(), new Looks.Look(null, false, TestSupport.CAPE, false));
		hooks = new Hooks(looks, TestSupport.SERVER);
		Hooks.install(hooks);
		for (GameProfile p : new GameProfile[] {arctic, mojangArctic, capeOnly, plain, offline}) {
			looks.peek(p.getId());
		}
		looks.runOnce(false);
	}

	@AfterEach
	void tearDown() {
		Agent.reset();
	}

	private Object session() throws Exception {
		byte[] in = TestSupport.classBytes(FakeSessionService.class);
		byte[] out = transformer.transform(null, "com/mojang/authlib/FakeSessionService", null, null, in);
		assertNotNull(out, "the session service is patched");
		return TestSupport.define(FakeSessionService.class.getName(), out).getConstructor().newInstance();
	}

	@SuppressWarnings("unchecked")
	private static Map<MinecraftProfileTexture.Type, MinecraftProfileTexture> textures(Object s, GameProfile p) throws Exception {
		return (Map<MinecraftProfileTexture.Type, MinecraftProfileTexture>) s.getClass()
				.getMethod("getTextures", GameProfile.class, boolean.class).invoke(s, p, true);
	}

	@Test
	void oldAuthlibGetsArcticSkinAndCape() throws Exception {
		Object s = session();
		Map<MinecraftProfileTexture.Type, MinecraftProfileTexture> t = textures(s, arctic);
		assertEquals(TestSupport.SERVER + "/v1/textures/" + TestSupport.SKIN + ".png", t.get(MinecraftProfileTexture.Type.SKIN).getUrl());
		assertEquals("slim", t.get(MinecraftProfileTexture.Type.SKIN).getMetadata("model"));
		assertEquals(TestSupport.SERVER + "/v1/textures/" + TestSupport.CAPE + ".png", t.get(MinecraftProfileTexture.Type.CAPE).getUrl());
	}

	@Test
	void theAccountOnAnOfflineModeServerGetsItsArcticSkin() throws Exception {
		Hooks.install(new Hooks(looks, TestSupport.SERVER, null, arctic.getId(), arctic.getName()));
		Object s = session();
		UUID offlineId = UUID.nameUUIDFromBytes(("OfflinePlayer:" + arctic.getName()).getBytes("UTF-8"));
		Map<MinecraftProfileTexture.Type, MinecraftProfileTexture> t = textures(s, new GameProfile(offlineId, arctic.getName()));
		assertEquals(TestSupport.SERVER + "/v1/textures/" + TestSupport.SKIN + ".png", t.get(MinecraftProfileTexture.Type.SKIN).getUrl());
		assertTrue(textures(s, new GameProfile(UUID.nameUUIDFromBytes("OfflinePlayer:Other".getBytes("UTF-8")), "Other")).isEmpty());
		// authlib 6+: the stand-in and its unpacking go by the account too.
		Method packed = s.getClass().getMethod("getPackedTextures", GameProfile.class);
		Method unpack = s.getClass().getMethod("unpackTextures", Property.class);
		Object unpacked = unpack.invoke(s, packed.invoke(s, new GameProfile(offlineId, arctic.getName())));
		assertTrue(((MinecraftProfileTextures) unpacked).skin().getUrl().contains(TestSupport.SKIN));
	}

	@Test
	void capesAndSkinsFallBackToMojangOnTheirOwn() throws Exception {
		Object s = session();
		Map<MinecraftProfileTexture.Type, MinecraftProfileTexture> skinOnly = textures(s, mojangArctic);
		assertTrue(skinOnly.get(MinecraftProfileTexture.Type.SKIN).getUrl().contains(TestSupport.SKIN));
		assertNull(skinOnly.get(MinecraftProfileTexture.Type.SKIN).getMetadata("model"), "classic");
		assertEquals(FakeSessionService.MOJANG_CAPE, skinOnly.get(MinecraftProfileTexture.Type.CAPE).getUrl());
		Map<MinecraftProfileTexture.Type, MinecraftProfileTexture> cape = textures(s, capeOnly);
		assertEquals(FakeSessionService.MOJANG_SKIN, cape.get(MinecraftProfileTexture.Type.SKIN).getUrl());
		assertTrue(cape.get(MinecraftProfileTexture.Type.CAPE).getUrl().contains(TestSupport.CAPE));
		Map<MinecraftProfileTexture.Type, MinecraftProfileTexture> none = textures(s, plain);
		assertEquals(FakeSessionService.MOJANG_SKIN, none.get(MinecraftProfileTexture.Type.SKIN).getUrl());
		assertTrue(textures(s, offline).isEmpty());
	}

	@Test
	void newAuthlibGetsArcticTexturesSignedForAnOfflineProfile() throws Exception {
		Object s = session();
		Method packed = s.getClass().getMethod("getPackedTextures", GameProfile.class);
		Method unpack = s.getClass().getMethod("unpackTextures", Property.class);
		Property standIn = (Property) packed.invoke(s, arctic);
		assertNotNull(standIn, "a stand-in so the textures are unpacked off the render thread");
		assertNull(standIn.signature());
		MinecraftProfileTextures t = (MinecraftProfileTextures) unpack.invoke(s, standIn);
		assertTrue(t.skin().getUrl().contains(TestSupport.SKIN));
		assertEquals("slim", t.skin().getMetadata("model"));
		assertTrue(t.cape().getUrl().contains(TestSupport.CAPE));
		assertEquals(SignatureState.SIGNED, t.signatureState());
		assertNull(packed.invoke(s, offline), "no stand-in for a player Arctic has nothing for");
	}

	@Test
	void newAuthlibKeepsMojangsSignedCapeNextToAnArcticSkin() throws Exception {
		Object s = session();
		Property mojang = (Property) s.getClass().getMethod("getPackedTextures", GameProfile.class).invoke(s, mojangArctic);
		assertEquals("signed-by-mojang", mojang.signature(), "Mojang's property itself is untouched");
		MinecraftProfileTextures t = (MinecraftProfileTextures) s.getClass().getMethod("unpackTextures", Property.class).invoke(s, mojang);
		assertTrue(t.skin().getUrl().contains(TestSupport.SKIN));
		assertEquals(FakeSessionService.MOJANG_CAPE, t.cape().getUrl());
		assertEquals(SignatureState.SIGNED, t.signatureState());
	}

	@Test
	void texturesThatFailedTheirSignatureAreNotPassedOffAsSigned() throws Exception {
		Object s = session();
		String json = "{\"profileId\":\"" + Looks.compact(mojangArctic.getId()) + "\"}";
		Property forged = new Property("textures", java.util.Base64.getEncoder().encodeToString(json.getBytes()), "forged");
		MinecraftProfileTextures t = (MinecraftProfileTextures) s.getClass().getMethod("unpackTextures", Property.class).invoke(s, forged);
		assertTrue(t.skin().getUrl().contains(TestSupport.SKIN), "Arctic's own skin");
		assertNull(t.cape(), "the unverified cape is dropped");
		Property plainForged = new Property("textures", java.util.Base64.getEncoder().encodeToString(
				("{\"profileId\":\"" + Looks.compact(plain.getId()) + "\"}").getBytes()), "forged");
		MinecraftProfileTextures untouched = (MinecraftProfileTextures) s.getClass().getMethod("unpackTextures", Property.class).invoke(s, plainForged);
		assertEquals(SignatureState.INVALID, untouched.signatureState(), "players without Arctic looks keep authlib's verdict");
	}

	@Test
	void loginIsNeverChanged() throws Exception {
		byte[] in = TestSupport.classBytes(FakeSessionService.class);
		byte[] out = transformer.transform(null, "com/mojang/authlib/FakeSessionService", null, null, in);
		assertArrayEquals(code(in, "joinServer"), code(out, "joinServer"));
	}

	@Test
	void stoppedAgentsChangeNothing() throws Exception {
		Object s = session();
		Agent.stop("test");
		assertEquals(FakeSessionService.MOJANG_SKIN, textures(s, capeOnly).get(MinecraftProfileTexture.Type.SKIN).getUrl());
		assertTrue(textures(s, arctic).isEmpty());
	}

	@Test
	void foreignSkinModsStopTheAgent() {
		transformer.transform(null, "customskinloader/CustomSkinLoader", null, null, new byte[] {1});
		assertTrue(!Agent.active());
	}

	/** Records the badges the old font renderer would draw. */
	static final class FakeLegacy extends LegacyBadge {
		final java.util.List<String> drawn = new java.util.ArrayList<String>();
		boolean world;
		boolean broken;

		@Override
		boolean usable() {
			return !broken;
		}

		@Override
		String why() {
			return broken ? "test" : null;
		}

		@Override
		boolean world() {
			return world;
		}

		@Override
		void draw(int variant, float x, float y, int argb, boolean tab) {
			drawn.add(variant + "@" + x + "," + y + (tab ? " tab" : " tag"));
		}
	}

	/** The game read the default font and the badge sheets (1.13+). */
	static void fontRead(Hooks h) throws Exception {
		h.font.resource(new java.io.ByteArrayInputStream(BadgeTest.OLD_FONT.getBytes("UTF-8")),
				new net.minecraft.fake.Location(BadgeFont.DEFAULT_FONT), BadgeFont.STREAM);
		h.font.resource(null, new net.minecraft.fake.Location("minecraft:textures/font/" + BadgeFont.TAG_SHEET + ".png"), BadgeFont.STREAM);
		h.font.resource(null, new net.minecraft.fake.Location("minecraft:textures/font/" + BadgeFont.TAB_SHEET + ".png"), BadgeFont.STREAM);
	}

	@Test
	void arcticPlayersNamesGetTheBadgeOnTheRenderThreadOnly() throws Exception {
		byte[] out = transformer.transform(null, "net/minecraft/fake/Player", null, null, TestSupport.classBytes(Player.class));
		assertNotNull(out);
		final Class<?> c = TestSupport.define(Player.class.getName(), out);
		final Object frosty = c.getConstructor(GameProfile.class).newInstance(arctic);
		final Object other = c.getConstructor(GameProfile.class).newInstance(mojangArctic);
		assertEquals("Frosty", TestSupport.onThread("Render thread", () -> ((Component) c.getMethod("getName").invoke(frosty)).text()),
				"no badge glyph before the game has read the badge font");
		fontRead(hooks);
		String badge = BadgeFont.prefix(0, false);
		String drawn = TestSupport.onThread("Render thread", () -> ((Component) c.getMethod("getName").invoke(frosty)).text());
		assertEquals(badge + "Frosty", drawn, "Player.getName(): name tag size");
		assertEquals(badge + "Frosty", TestSupport.onThread("Render thread",
				() -> ((Component) c.getMethod("getOldName").invoke(frosty)).text()), "1.16-1.18 text components");
		assertEquals("Frosty", TestSupport.onThread("Render thread",
				() -> ((FlatTextComponent) c.getMethod("getFlatName").invoke(frosty)).getFormattedText()),
				"1.13-1.15 flat text only with the flat font hooked (it keeps the team colour)");
		Hooks.flatFontHooked = true;
		assertEquals(badge + "Frosty", TestSupport.onThread("Render thread",
				() -> ((FlatTextComponent) c.getMethod("getFlatName").invoke(frosty)).getFormattedText()));
		assertEquals(BadgeFont.prefix(0, true) + "Frosty", TestSupport.onThread("Render thread",
				() -> ((Component) c.getMethod("tabName", PlayerRow.class).invoke(frosty, new PlayerRow(arctic))).text()),
				"player list rows: tab size");
		assertEquals("Frosty", TestSupport.onThread("Render thread",
				() -> ((Component) c.getMethod("spectatorName", GameProfile.class).invoke(frosty, arctic)).text()),
				"other places that make a name into text: not a row, not a tag: plain");
		assertEquals("mojangFrosty", TestSupport.onThread("Render thread",
				() -> ((Component) c.getMethod("getName").invoke(other)).text()), "only players on Arctic");
		assertEquals("Frosty", TestSupport.onThread("Server thread",
				() -> ((Component) c.getMethod("getName").invoke(frosty)).text()), "the integrated server sends names out");
		assertEquals("Frosty", TestSupport.onThread("Render thread",
				() -> ((StringTag) c.getMethod("skullOwner").invoke(frosty)).value), "NBT goes to the server");
		assertEquals("Frosty", TestSupport.onThread("Render thread", () -> (String) c.getMethod("scoreboardName").invoke(frosty)));
		Agent.stop("test");
		assertEquals("Frosty", TestSupport.onThread("Render thread", () -> ((Component) c.getMethod("getName").invoke(frosty)).text()),
				"switched off: plain names");
	}

	@Test
	void theStringDecomposerDropsBadgeCharactersNobodyAddedButOurs() throws Exception {
		byte[] out = transformer.transform(null, "net/minecraft/fake/StringDecomposer", null, null,
				TestSupport.classBytes(net.minecraft.fake.StringDecomposer.class));
		assertNotNull(out, "found by its shape: static (String, ..., sink) methods");
		Class<?> c = TestSupport.define(net.minecraft.fake.StringDecomposer.class.getName(), out);
		Class<?> sinkType = Class.forName(net.minecraft.fake.StringDecomposer.Sink.class.getName(), true, c.getClassLoader());
		net.minecraft.fake.StringDecomposer.Collect sink = new net.minecraft.fake.StringDecomposer.Collect();
		String ours = BadgeFont.prefix(1, true);
		c.getMethod("iterate", String.class, sinkType).invoke(null, "a" + BadgeFont.glyph(2, false) + "b", sink);
		assertEquals("a" + BadgeFont.glyph(2, false) + "b", sink.text.toString(),
				"the pass without § codes sees text already reordered (our glyph has lost its marker): left alone");
		net.minecraft.fake.StringDecomposer.Collect formatted = new net.minecraft.fake.StringDecomposer.Collect();
		c.getMethod("iterateFormatted", String.class, int.class, sinkType).invoke(null,
				ours + "N" + BadgeFont.glyph(1, true) + "x" + BadgeFont.glyph(2, false), 0, formatted);
		assertEquals(BadgeFont.glyph(1, true) + "N" + " x" + " ", formatted.text.toString(),
				"§ codes are read, the agent's badge stays, typed ones become spaces (indices stay valid)");
		net.minecraft.fake.StringDecomposer.Collect skipped = new net.minecraft.fake.StringDecomposer.Collect();
		c.getMethod("iterateFormatted", String.class, int.class, sinkType).invoke(null, "x" + BadgeFont.glyph(2, false) + "yz", 2, skipped);
		assertEquals("yz", skipped.text.toString(), "skip is an index into the string as written: still right after a glyph was replaced");
		assertEquals("x", c.getMethod("other", String.class).invoke(null, "x"), "not a decomposing method: untouched");
		Agent.stop("test");
		net.minecraft.fake.StringDecomposer.Collect off = new net.minecraft.fake.StringDecomposer.Collect();
		c.getMethod("iterateFormatted", String.class, int.class, sinkType).invoke(null, "a" + BadgeFont.glyph(2, false), 0, off);
		assertEquals("a" + BadgeFont.glyph(2, false), off.text.toString());
	}

	@Test
	void theDecomposerHooksOnlyTheMostCommonSinkAndOnlyMethodsThatCompareTheSectionSign() throws Exception {
		byte[] out = transformer.transform(null, "net/minecraft/fake/MixedDecomposer", null, null,
				TestSupport.classBytes(net.minecraft.fake.MixedDecomposer.class));
		assertNotNull(out);
		Class<?> c = TestSupport.define(net.minecraft.fake.MixedDecomposer.class.getName(), out);
		Class<?> a = Class.forName(net.minecraft.fake.MixedDecomposer.SinkA.class.getName(), true, c.getClassLoader());
		Class<?> b = Class.forName(net.minecraft.fake.MixedDecomposer.SinkB.class.getName(), true, c.getClassLoader());
		String typed = "x" + BadgeFont.glyph(2, false);
		java.util.List<String> got = new java.util.ArrayList<String>();
		Object sinkA = java.lang.reflect.Proxy.newProxyInstance(c.getClassLoader(), new Class<?>[] {a}, (p, m, args) -> got.add("A:" + args[0]));
		Object sinkB = java.lang.reflect.Proxy.newProxyInstance(c.getClassLoader(), new Class<?>[] {b}, (p, m, args) -> got.add("B:" + args[0]));
		c.getMethod("aFormatted", String.class, int.class, a).invoke(null, typed, 0, sinkA);
		c.getMethod("bFormatted", String.class, int.class, b).invoke(null, typed, 0, sinkB);
		c.getMethod("bNumber", String.class, b).invoke(null, typed, sinkB);
		assertEquals(java.util.Arrays.asList("A:" + typed, "B:x "), got.subList(0, 2), "SinkB has three methods: its § reader is hooked, SinkA's is not");
		assertEquals("B:" + typed + (char) 167, got.get(2), "a method that only holds 167 is not a § reader");
	}

	@Test
	void everyStringEntryPointOfTheFlatFontCleansTypedBadgeCharacters() throws Exception {
		byte[] out = transformer.transform(null, "net/minecraft/fake/FlatFontFull", null, null,
				TestSupport.classBytes(net.minecraft.fake.FlatFontFull.class));
		assertNotNull(out);
		Class<?> c = TestSupport.define(net.minecraft.fake.FlatFontFull.class.getName(), out);
		String typed = "hi " + BadgeFont.glyph(0, false) + BadgeFont.glyph(3, true);
		int n = 0;
		for (Method m : c.getDeclaredMethods()) {
			if (m.getParameterTypes().length == 0 || m.getParameterTypes()[0] != String.class) {
				continue;
			}
			Object[] args = new Object[m.getParameterTypes().length];
			args[0] = typed;
			for (int i = 1; i < args.length; i++) {
				Class<?> t = m.getParameterTypes()[i];
				args[i] = t == boolean.class ? (Object) Boolean.FALSE : t == float.class ? (Object) 0f : t == int.class ? (Object) 0 : null;
			}
			Object font = c.getConstructor().newInstance();
			m.setAccessible(true);
			if (!java.lang.reflect.Modifier.isPublic(m.getModifiers())) {
				continue; // reached only through the public ones (draw() calls render())
			}
			c.getField("seen").set(font, null);
			m.invoke(font, args);
			assertEquals("hi ", c.getField("seen").get(font), m.getName() + " cleans its text");
			n++;
		}
		assertEquals(13, n, "all the public string entry points were checked");
		assertEquals(0f, c.getMethod("charWidth", char.class).invoke(c.getConstructor().newInstance(), 'x'));
	}

	@Test
	void forgesCachedDisplayNameIsMadeAgainWhenTheBadgeBecomesKnown() throws Exception {
		byte[] out = transformer.transform(null, "net/minecraft/fake/ForgePlayer", null, null, TestSupport.classBytes(net.minecraft.fake.ForgePlayer.class));
		assertNotNull(out);
		Class<?> c = TestSupport.define(net.minecraft.fake.ForgePlayer.class.getName(), out);
		GameProfile late = new GameProfile(UUID.randomUUID(), "Lateborn");
		source.looks.put(late.getId(), new Looks.Look(TestSupport.SKIN, true, null, true));
		Object p = c.getConstructor(GameProfile.class).newInstance(late);
		Method tag = c.getMethod("getDisplayName");
		java.util.concurrent.Callable<String> shown = () -> ((Component) tag.invoke(p)).text();
		// First call before the Arctic lookup answered and before the font was read: plain, cached.
		assertEquals("Lateborn", TestSupport.onThread("Render thread", shown));
		looks.runOnce(false);
		assertEquals("Lateborn", TestSupport.onThread("Render thread", shown), "answer known, font not ready: still plain");
		fontRead(hooks);
		assertEquals(BadgeFont.prefix(0, false) + "Lateborn", TestSupport.onThread("Render thread", shown), "made again: one badge");
		assertEquals(BadgeFont.prefix(0, false) + "Lateborn", TestSupport.onThread("Render thread", shown), "and kept (no double badge)");
		assertEquals(2, c.getField("made").get(p), "made again once, not on every call");
		assertEquals("Frosty", TestSupport.onThread("Server thread", () -> {
			Object q = c.getConstructor(GameProfile.class).newInstance(arctic);
			return ((Component) c.getMethod("getDisplayName").invoke(q)).text();
		}), "other threads: as before");
		// getName() alone is not a cache and stays as it was.
		assertEquals(BadgeFont.prefix(0, false) + "Lateborn", TestSupport.onThread("Render thread",
				() -> ((Component) c.getMethod("getOtherName").invoke(p)).text()));
		Agent.stop("test");
		assertEquals(BadgeFont.prefix(0, false) + "Lateborn", TestSupport.onThread("Render thread", shown), "agent stopped: whatever was cached stays");
	}

	@Test
	void aDisplayNameCacheMadeWithTheBadgeIsLeftAloneWhenItIsAlreadyShowing() throws Exception {
		byte[] out = transformer.transform(null, "net/minecraft/fake/ForgePlayer", null, null, TestSupport.classBytes(net.minecraft.fake.ForgePlayer.class));
		Class<?> c = TestSupport.define(net.minecraft.fake.ForgePlayer.class.getName(), out);
		fontRead(hooks);
		Object p = c.getConstructor(GameProfile.class).newInstance(arctic);
		Method m = c.getMethod("getDisplayName");
		for (int i = 0; i < 3; i++) {
			assertEquals(BadgeFont.prefix(0, false) + "Frosty", TestSupport.onThread("Render thread", () -> ((Component) m.invoke(p)).text()));
		}
		assertEquals(1, c.getField("made").get(p));
		Object plainPlayer = c.getConstructor(GameProfile.class).newInstance(plain);
		for (int i = 0; i < 3; i++) {
			assertEquals("mojangPlain", TestSupport.onThread("Render thread", () -> ((Component) m.invoke(plainPlayer)).text()));
		}
		assertEquals(1, c.getField("made").get(plainPlayer), "players without Arctic look: never made again");
	}

	@Test
	void everyMethodThatLooksLikeTheTypingCheckIsHooked() throws Exception {
		byte[] out = transformer.transform(null, "net/minecraft/fake/ChatChars2", null, null,
				TestSupport.classBytes(net.minecraft.fake.ChatChars2.class));
		assertNotNull(out);
		Class<?> c = TestSupport.define(net.minecraft.fake.ChatChars2.class.getName(), out);
		assertEquals(false, c.getMethod("first", char.class).invoke(null, BadgeFont.glyph(0, false)));
		assertEquals(false, c.getMethod("second", int.class).invoke(null, (int) BadgeFont.glyph(0, false)));
		assertEquals(true, c.getMethod("first", char.class).invoke(null, 'a'));
		assertEquals(true, c.getMethod("second", int.class).invoke(null, (int) 'a'));
	}

	@Test
	void typedAndPastedBadgeCharactersAreNotAccepted() throws Exception {
		byte[] out = transformer.transform(null, "net/minecraft/fake/ChatChars", null, null,
				TestSupport.classBytes(net.minecraft.fake.ChatChars.class));
		assertNotNull(out);
		Class<?> c = TestSupport.define(net.minecraft.fake.ChatChars.class.getName(), out);
		java.lang.reflect.Method allowed = c.getMethod("isAllowedChatCharacter", char.class);
		assertEquals(true, allowed.invoke(null, 'a'));
		assertEquals(true, allowed.invoke(null, '\uf3ff'), "other private-use characters (server icon fonts) still typable");
		assertEquals(false, allowed.invoke(null, '§'), "the game's own rule is kept");
		assertEquals(false, allowed.invoke(null, BadgeFont.glyph(0, false)));
		assertEquals(false, allowed.invoke(null, BadgeFont.glyph(5, true)));
		assertEquals(true, c.getMethod("unrelated", char.class).invoke(null, BadgeFont.glyph(0, false)), "other methods untouched");
		Agent.stop("test");
		assertEquals(true, allowed.invoke(null, BadgeFont.glyph(0, false)), "agent stopped: as the game");
	}

	@Test
	void theOldFontRendererDropsTypedBadgeCharactersToo() throws Exception {
		hooks.legacy = new FakeLegacy();
		byte[] out = transformer.transform(null, "net/minecraft/fake/FontRenderer", null, null, TestSupport.classBytes(FontRenderer.class));
		Class<?> c = TestSupport.define(FontRenderer.class.getName(), out);
		Object font = c.getConstructor().newInstance();
		TestSupport.onThread("Render thread", () -> {
			c.getMethod("drawString", String.class, float.class, float.class, int.class, boolean.class).invoke(font, "hi " + BadgeFont.glyph(0, false), 0f, 0f, -1, false);
			return null;
		});
		assertEquals("hi ", c.getField("lastDrawn").get(font));
	}

	@Test
	void theFlatFontKeepsTheTeamColourAfterTheBadge() throws Exception {
		byte[] out = transformer.transform(null, "net/minecraft/fake/FlatFont", null, null,
				TestSupport.classBytes(net.minecraft.fake.FlatFont.class));
		assertNotNull(out);
		assertTrue(Hooks.flatFontHooked);
		Class<?> c = TestSupport.define(net.minecraft.fake.FlatFont.class.getName(), out);
		Object font = c.getConstructor().newInstance();
		String badge = BadgeFont.prefix(3, true);
		assertEquals(6, c.getMethod("width", String.class).invoke(font, "§cName"));
		c.getMethod("drawShadow", String.class, float.class, float.class, int.class).invoke(font, "§c" + badge + "Frosty§r", 0f, 0f, -1);
		assertEquals("§c" + BadgeFont.MARKER + BadgeFont.glyph(3, true) + "§cFrosty§r", c.getField("lastDrawn").get(font));
	}

	@Test
	void theOldFontRendererDrawsTheBadgeBeforeArcticNames() throws Exception {
		FakeLegacy legacy = new FakeLegacy();
		hooks.legacy = legacy;
		byte[] out = transformer.transform(null, "net/minecraft/fake/FontRenderer", null, null, TestSupport.classBytes(FontRenderer.class));
		assertNotNull(out);
		final Class<?> c = TestSupport.define(FontRenderer.class.getName(), out);
		final Object font = c.getConstructor().newInstance();
		final Method draw = c.getMethod("drawString", String.class, float.class, float.class, int.class, boolean.class);
		final Method width = c.getMethod("getStringWidth", String.class);
		hooks.names.put("Frosty", arctic.getId());
		hooks.names.put("mojangFrosty", mojangArctic.getId());
		TestSupport.onThread("Render thread", () -> draw.invoke(font, "§4[Admin] Frosty§r", 5f, 7f, -1, true));
		assertEquals("§4[Admin] Frosty§r", c.getField("lastDrawn").get(font), "the text itself is untouched (colours, team)");
		assertEquals(5f + 11, c.getField("lastX").get(font), "the name starts after the badge (player list: 9 + 2)");
		assertEquals(java.util.Collections.singletonList("0@5.0,7.0 tab"), legacy.drawn);
		assertEquals("Frosty".length() + 11, (int) TestSupport.onThread("Render thread", () -> (Integer) width.invoke(font, "Frosty")),
				"measured with the badge, so backgrounds and columns fit");
		legacy.world = true;
		assertEquals("Frosty".length() + 10, (int) TestSupport.onThread("Render thread", () -> (Integer) width.invoke(font, "Frosty")),
				"name tags: 8 + 2");
		TestSupport.onThread("Render thread", () -> draw.invoke(font, "Frosty", 0f, 0f, 0x20FFFFFF, false));
		assertEquals("0@0.0,0.0 tag", legacy.drawn.get(1));
		assertEquals(10f, c.getField("lastX").get(font));
		legacy.world = false;
		TestSupport.onThread("Render thread", () -> draw.invoke(font, "mojangFrosty", 0f, 0f, -1, true));
		assertEquals(0f, c.getField("lastX").get(font));
		assertEquals("mojangFrosty".length(), (int) TestSupport.onThread("Render thread", () -> (Integer) width.invoke(font, "mojangFrosty")));
		TestSupport.onThread("Render thread", () -> draw.invoke(font, "<Frosty> hi", 0f, 0f, -1, true));
		assertEquals(0f, c.getField("lastX").get(font), "chat lines never");
		TestSupport.onThread("Worker", () -> draw.invoke(font, "Frosty", 0f, 0f, -1, true));
		assertEquals(0f, c.getField("lastX").get(font), "render thread only");
		assertEquals(2, legacy.drawn.size());
		legacy.broken = true;
		TestSupport.onThread("Render thread", () -> draw.invoke(font, "Frosty", 0f, 0f, -1, true));
		assertEquals(0f, c.getField("lastX").get(font), "no GL: plain names, nothing moved");
		assertEquals("Frosty".length(), (int) TestSupport.onThread("Render thread", () -> (Integer) width.invoke(font, "Frosty")));
		legacy.broken = false;
		Agent.stop("test");
		TestSupport.onThread("Render thread", () -> draw.invoke(font, "Frosty", 0f, 0f, -1, true));
		assertEquals(0f, c.getField("lastX").get(font), "switched off: nothing");
	}

	@Test
	void typedTextNeverGetsTheBadge() throws Exception {
		FakeLegacy legacy = new FakeLegacy();
		hooks.legacy = legacy;
		assertNull(transformer.transform(null, "net/minecraft/fake/TextField", null, null, TestSupport.classBytes(TextField.class)),
				"nothing to do before the old font renderer is hooked (1.13+)");
		Map<String, byte[]> classes = new HashMap<String, byte[]>();
		classes.put(FontRenderer.class.getName(),
				transformer.transform(null, "net/minecraft/fake/FontRenderer", null, null, TestSupport.classBytes(FontRenderer.class)));
		classes.put(TextField.class.getName(),
				transformer.transform(null, "net/minecraft/fake/TextField", null, null, TestSupport.classBytes(TextField.class)));
		classes.put(SignRenderer.class.getName(),
				transformer.transform(null, "net/minecraft/fake/SignRenderer", null, null, TestSupport.classBytes(SignRenderer.class)));
		assertNotNull(classes.get(TextField.class.getName()));
		assertNotNull(classes.get(SignRenderer.class.getName()));
		ClassLoader loader = TestSupport.defineAll(classes);
		final Class<?> fontClass = Class.forName(FontRenderer.class.getName(), true, loader);
		final Class<?> fieldClass = Class.forName(TextField.class.getName(), true, loader);
		final Class<?> signClass = Class.forName(SignRenderer.class.getName(), true, loader);
		final Object font = fontClass.getConstructor().newInstance();
		final Object field = fieldClass.getConstructor(fontClass).newInstance(font);
		final Object sign = signClass.getConstructor(fontClass).newInstance(font);
		final Method draw = fontClass.getMethod("drawString", String.class, float.class, float.class, int.class, boolean.class);
		hooks.names.put("Frosty", arctic.getId());

		fieldClass.getField("text").set(field, "Frosty");
		TestSupport.onThread("Render thread", () -> fieldClass.getMethod("drawTextBox").invoke(field));
		assertEquals("Frosty".length(), fieldClass.getField("cursorX").get(field), "the cursor sits after what was typed");
		assertEquals("_", fontClass.getField("lastDrawn").get(font));
		TestSupport.onThread("Render thread", () -> signClass.getMethod("render", String[].class, int.class)
				.invoke(sign, new String[] {"x", "Frosty"}, 0));
		assertEquals("Frosty", fontClass.getField("lastDrawn").get(font), "sign text is typed text too");
		assertTrue(legacy.drawn.isEmpty(), "no badge in typed text");
		TestSupport.onThread("Render thread", () -> draw.invoke(font, "Frosty", 0f, 0f, -1, true));
		assertEquals(1, legacy.drawn.size(), "names elsewhere still get it");

		// 1.8.9-1.12.2 also make names into (flat) text, e.g. the spectator menu: the font renderer
		// draws the badge there, as everywhere else in those versions.
		fontRead(hooks);
		byte[] player = transformer.transform(null, "net/minecraft/fake/Player", null, null, TestSupport.classBytes(Player.class));
		final Class<?> p = TestSupport.define(Player.class.getName(), player);
		final Object frosty = p.getConstructor(GameProfile.class).newInstance(arctic);
		final String text = TestSupport.onThread("Render thread",
				() -> ((FlatTextComponent) p.getMethod("getFlatName").invoke(frosty)).getFormattedText());
		assertEquals("Frosty", text);
		TestSupport.onThread("Render thread", () -> draw.invoke(font, text, 0f, 0f, -1, true));
		assertEquals(2, legacy.drawn.size());
	}

	@Test
	void splitStringsGetNeitherRoomNorBadge() throws Exception {
		FakeLegacy legacy = new FakeLegacy();
		hooks.legacy = legacy;
		hooks.names.put("Frosty", arctic.getId());
		byte[] out = transformer.transform(null, "net/minecraft/fake/FontRenderer", null, null, TestSupport.classBytes(FontRenderer.class));
		Class<?> c = TestSupport.define(FontRenderer.class.getName(), out);
		final Object font = c.getConstructor().newInstance();
		TestSupport.onThread("Render thread", () -> c.getMethod("drawSplitString", String.class, int.class, int.class, int.class, int.class)
				.invoke(font, "Frosty", 0, 0, 100, -1));
		assertEquals("Frosty".length(), c.getField("splitWidth").get(font), "no room for a badge nobody draws");
		assertTrue(legacy.drawn.isEmpty());
		assertEquals("Frosty".length() + BadgeArt.advance(true), (int) TestSupport.onThread("Render thread",
				() -> (Integer) c.getMethod("getStringWidth", String.class).invoke(font, "Frosty")), "the same name measured to draw is wider");
	}

	@Test
	void typedTextLeavesEveryOtherDrawAlone() throws Exception {
		hooks.legacy = new FakeLegacy();
		hooks.names.put("Frosty", arctic.getId());
		TestSupport.onThread("Render thread", () -> {
			hooks.editing(true);
			hooks.editing(true);
			hooks.editing(false);
			return null;
		});
		assertEquals(0, (int) TestSupport.onThread("Render thread", () -> {
			hooks.text("Frosty");
			return hooks.width(0);
		}));
		TestSupport.onThread("Render thread", () -> {
			hooks.editing(false);
			hooks.editing(false);
			return null;
		});
		assertEquals(11, (int) TestSupport.onThread("Render thread", () -> {
			hooks.text("Frosty");
			return hooks.width(0);
		}), "never below zero");
		TestSupport.onThread("Worker", () -> {
			hooks.editing(true);
			return null;
		});
		assertEquals(11, (int) TestSupport.onThread("Render thread", () -> {
			assertEquals("Frosty", hooks.text("Frosty"), "the text is never changed");
			return hooks.width(0);
		}), "render thread only");
	}

	@Test
	void classesWithoutHookPointsAreLeftAlone() throws Exception {
		assertNull(transformer.transform(null, "net/minecraft/fake/StringTag", null, null, TestSupport.classBytes(StringTag.class)));
		assertNull(transformer.transform(null, "com/mojang/authlib/GameProfile", null, null, TestSupport.classBytes(GameProfile.class)));
		assertNull(transformer.transform(null, "org/example/Thing", null, null, TestSupport.classBytes(Player.class)), "mods' classes");
		assertNull(transformer.transform(null, "net/minecraft/Broken", null, null, new byte[] {1, 2, 3}), "unreadable: unchanged");
	}

	private static byte[] code(byte[] cls, String method) {
		ClassNode cn = new ClassNode();
		new ClassReader(cls).accept(cn, ClassReader.SKIP_DEBUG);
		for (MethodNode m : cn.methods) {
			if (m.name.equals(method)) {
				org.objectweb.asm.ClassWriter w = new org.objectweb.asm.ClassWriter(0);
				w.visit(52, 0, "X", null, "java/lang/Object", null);
				m.accept(w);
				return w.toByteArray();
			}
		}
		throw new AssertionError(method);
	}
}
