package com.arcticlauncher.agent;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.minecraft.fake.IoSupplier;
import net.minecraft.fake.Location;
import net.minecraft.fake.NewVanillaPack;
import net.minecraft.fake.NewVanillaPackBuilder;
import net.minecraft.fake.OldVanillaPack;
import net.minecraft.fake.PackType;

class BadgeTest {
	static final String OLD_FONT = "{\n  \"providers\": [\n    {\"type\": \"bitmap\", \"file\": \"minecraft:font/ascii.png\", \"ascent\": 7, \"chars\": [\"a\"]}\n  ]\n}";
	static final String NEW_FONT = "{\"providers\":[{\"type\":\"reference\",\"id\":\"minecraft:include/space\"}]}";

	@BeforeEach
	void setUp() {
		Agent.reset();
	}

	// ---- the pictures --------------------------------------------------------------------------

	@Test
	void theMastersAreTheClientsBadgePictures() throws Exception {
		for (int v = 0; v < BadgeArt.variants(); v++) {
			assertEquals(BadgeArt.MASTER * BadgeArt.MASTER, BadgeArt.master(v).length);
		}
		assertEquals(0, BadgeArt.master(0)[0] >>> 24, "the snowflake's corner is clear");
		int[] plain = BadgeArt.master(BadgeArt.variant(0, 0));
		int[] admin = BadgeArt.master(BadgeArt.variant(0, BadgeArt.role("admin")));
		int centre = BadgeArt.MASTER / 2 * BadgeArt.MASTER + BadgeArt.MASTER / 2;
		assertEquals(plain[centre] >>> 24, admin[centre] >>> 24, "roles change colours, never the shape");
		assertNotEquals(plain[centre] & 0xffffff, admin[centre] & 0xffffff);
		assertTrue(red(admin) > blue(admin), "admin is red");
		assertTrue(blue(plain) > red(plain), "the plain badge is Arctic blue");
	}

	private static long red(int[] px) {
		long sum = 0;
		for (int p : px) {
			sum += (p >>> 16 & 255) * (p >>> 24);
		}
		return sum;
	}

	private static long blue(int[] px) {
		long sum = 0;
		for (int p : px) {
			sum += (p & 255) * (p >>> 24);
		}
		return sum;
	}

	@Test
	void stylesAndRolesMapLikeTheClient() {
		assertEquals(0, BadgeArt.style(null));
		assertEquals(2, BadgeArt.style(2.0));
		assertEquals(1, BadgeArt.style(1));
		assertEquals(0, BadgeArt.style(1.5), "fractions are the default");
		assertEquals(0, BadgeArt.style(7.0), "unknown styles are the default");
		assertEquals(0, BadgeArt.style("2"), "strings are the default");
		assertEquals(2, BadgeArt.role("dev"));
		assertEquals(0, BadgeArt.role("DEV"));
		assertEquals(0, BadgeArt.role("../../etc"));
		assertEquals(0, BadgeArt.variant(0, 0));
		assertEquals(BadgeArt.variants() - 1, BadgeArt.variant(2, 5));
		assertEquals(0, BadgeArt.variant(9, -1));
		assertEquals(10, BadgeArt.advance(false), "name tags: 8 + 2, as the client");
		assertEquals(11, BadgeArt.advance(true), "player list: 9 + 2");
	}

	@Test
	void looksCarryTheBadgeVariant() throws Exception {
		String id = "0123456789abcdef0123456789abcdef";
		Map<UUID, Looks.Look> found = Looks.parsePlayers("{\"" + id + "\":{\"arctic\":true,\"badge_style\":1,\"badge_role\":\"mod\"},"
				+ "\"" + id.replace('0', 'f') + "\":{\"arctic\":true}}");
		assertEquals(BadgeArt.variant(1, 4), found.get(Looks.uuid(id)).badge);
		assertEquals(0, found.get(Looks.uuid(id.replace('0', 'f'))).badge, "no style or role: the default badge");
	}

	@Test
	void pngsReadBackAsWritten() throws Exception {
		int[] px = new int[9 * 9];
		for (int i = 0; i < px.length; i++) {
			px[i] = i * 0x01030507;
		}
		assertArrayEquals(px, BadgeArt.decode(BadgeArt.encode(px, 9, 9), 9));
	}

	@Test
	void downscalingKeepsTheSnowflake() throws Exception {
		int[] small = BadgeArt.downscale(BadgeArt.master(0), BadgeArt.MASTER, 18);
		assertEquals(18 * 18, small.length);
		assertTrue(small[9 * 18 + 9] >>> 24 > 128, "the middle is drawn");
		assertEquals(0, small[0] >>> 24, "the corner is clear");
	}

	@Test
	void theSheetHasOneCellPerVariantAndTheClientsAdvance() throws Exception {
		for (boolean tab : new boolean[] {false, true}) {
			int[] sheet = BadgeArt.sheet(tab);
			int w = BadgeArt.sheetWidth(tab);
			int h = BadgeArt.sheetHeight(tab);
			assertEquals(w * h, sheet.length);
			int cell = w / BadgeArt.variants();
			assertEquals(BadgeArt.size(tab) * BadgeArt.SHEET_SCALE, h, "the badge is as tall as the client's");
			for (int v = 0; v < BadgeArt.variants(); v++) {
				int lastColumn = -1;
				for (int x = 0; x < cell; x++) {
					for (int y = 0; y < h; y++) {
						if (sheet[y * w + v * cell + x] >>> 24 != 0) {
							lastColumn = x;
						}
					}
				}
				// The game: advance = (int) (0.5 + used width * scale) + 1.
				int advance = (int) (0.5 + (lastColumn + 1) * (BadgeArt.size(tab) / (double) h)) + 1;
				assertEquals(BadgeArt.advance(tab), advance);
			}
		}
	}

	@Test
	void theProjectionGivesPixelsPerUnit() {
		float[] ortho = new float[16];
		ortho[0] = 2f / 480;
		ortho[5] = -2f / 270;
		ortho[10] = -1;
		ortho[12] = -1;
		ortho[13] = 1;
		ortho[15] = 1;
		float[] identity = new float[16];
		identity[0] = identity[5] = identity[10] = identity[15] = 1;
		assertArrayEquals(ortho, LegacyBadge.mult(ortho, identity));
		assertEquals(4f, LegacyBadge.projected(ortho, 10, 10, 1920, 1080), 1e-3, "GUI scale 4");
	}

	// ---- the 1.13+ font ------------------------------------------------------------------------

	@Test
	void theDefaultFontGetsTheBadgeProvidersFirst() {
		String old = BadgeFont.addProviders(OLD_FONT);
		assertNotNull(old);
		assertTrue(old.indexOf(BadgeFont.TAG_SHEET) < old.indexOf("ascii.png"));
		assertTrue(old.contains("\"height\":8,\"ascent\":7"), "name tags as the client's font/badge.json");
		assertTrue(old.contains("\"height\":9,\"ascent\":8"), "player list as the client's font/badge_tab.json");
		assertTrue(old.contains("\\uf3a0"));
		assertTrue(old.contains("\\uf3c0"));
		assertEquals(old, BadgeFont.addProviders(old), "never twice");
		assertEquals("{\"providers\":[" + BadgeFont.provider(false) + "," + BadgeFont.provider(true) + "]}",
				BadgeFont.addProviders("{\"providers\":[]}"));
		assertTrue(BadgeFont.addProviders(NEW_FONT).endsWith("},{\"type\":\"reference\",\"id\":\"minecraft:include/space\"}]}"));
		assertNull(BadgeFont.addProviders("{\"something\":[]}"));
		assertNull(BadgeFont.addProviders("{\"providers\":{\"x\":[]}}"));
	}

	@Test
	void flatTextKeepsTheNamesColourAfterTheBadge() {
		String badge = BadgeFont.prefix(0, true);
		assertEquals("§c" + BadgeFont.MARKER + BadgeFont.glyph(0, true) + "§cFrosty§r", Hooks.flat("§c" + badge + "Frosty§r"));
		assertEquals("§c§l" + BadgeFont.MARKER + BadgeFont.glyph(0, true) + "§c§lFrosty", Hooks.flat("§c§l" + badge + "Frosty"));
		assertEquals(badge + "Frosty", Hooks.flat(badge + "Frosty"), "nothing before it: the reset is right");
		assertEquals("§r" + badge + "Frosty", Hooks.flat("§r" + badge + "Frosty"));
		assertEquals("§cplain§r text", Hooks.flat("§cplain§r text"));
		assertEquals("§c§fx§rFrosty", Hooks.flat("§c§fx§rFrosty"), "only after the badge");
		assertEquals("§a" + BadgeFont.MARKER + BadgeFont.glyph(1, false) + "§aA §b" + BadgeFont.MARKER + BadgeFont.glyph(2, false) + "§bB",
				Hooks.flat("§a" + BadgeFont.prefix(1, false) + "A §b" + BadgeFont.prefix(2, false) + "B"));
	}

	@Test
	void theOldVanillaPackServesTheBadgeFont() throws Exception {
		Transformer t = new Transformer();
		Hooks h = installed();
		byte[] out = t.transform(null, "net/minecraft/fake/OldVanillaPack", null, null, TestSupport.classBytes(OldVanillaPack.class));
		assertNotNull(out);
		Class<?> c = TestSupport.define(OldVanillaPack.class.getName(), out);
		Map<String, String> files = new HashMap<String, String>();
		files.put(BadgeFont.DEFAULT_FONT, OLD_FONT);
		files.put("minecraft:textures/font/ascii.png", "png");
		c.getField("files").set(null, files);
		Object pack = c.getConstructor().newInstance();
		java.lang.reflect.Method get = c.getMethod("getResource", PackType.class, Location.class);
		java.lang.reflect.Method has = c.getMethod("hasResource", PackType.class, Location.class);
		assertFalse(h.font.ready());
		String font = read((InputStream) get.invoke(pack, PackType.CLIENT_RESOURCES, new Location(BadgeFont.DEFAULT_FONT)));
		assertEquals(BadgeFont.addProviders(OLD_FONT), font, "patched once though two methods hand it out");
		assertEquals("png", read((InputStream) get.invoke(pack, PackType.CLIENT_RESOURCES, new Location("minecraft:textures/font/ascii.png"))));
		for (String sheet : new String[] {BadgeFont.TAG_SHEET, BadgeFont.TAB_SHEET}) {
			Location at = new Location("minecraft:textures/font/" + sheet + ".png");
			assertTrue((Boolean) has.invoke(pack, PackType.CLIENT_RESOURCES, at));
			byte[] png = BadgeArt.readAll((InputStream) get.invoke(pack, PackType.CLIENT_RESOURCES, at), 1 << 20);
			assertEquals((byte) 0x89, png[0]);
		}
		assertFalse((Boolean) has.invoke(pack, PackType.CLIENT_RESOURCES, new Location("minecraft:textures/font/other.png")));
		assertTrue(h.font.ready());
	}

	@Test
	void theNewVanillaPackServesTheBadgeFont() throws Exception {
		Transformer t = new Transformer();
		Hooks h = installed();
		Map<String, byte[]> classes = new HashMap<String, byte[]>();
		byte[] builder = t.transform(null, "net/minecraft/fake/NewVanillaPackBuilder", null, null,
				TestSupport.classBytes(NewVanillaPackBuilder.class));
		assertNull(builder, "the builder is only read");
		byte[] pack = t.transform(null, "net/minecraft/fake/NewVanillaPack", null, null, TestSupport.classBytes(NewVanillaPack.class));
		assertNotNull(pack);
		classes.put(NewVanillaPack.class.getName(), pack);
		classes.put(NewVanillaPackBuilder.class.getName(), TestSupport.classBytes(NewVanillaPackBuilder.class));
		ClassLoader loader = TestSupport.defineAll(classes);
		Class<?> b = Class.forName(NewVanillaPackBuilder.class.getName(), true, loader);
		Map<String, String> files = new HashMap<String, String>();
		files.put(BadgeFont.DEFAULT_FONT, NEW_FONT);
		files.put(BadgeFont.UNIFORM_FONT, NEW_FONT);
		files.put("minecraft:font/include/space.json", "{}");
		Object p = b.getMethod("build", Map.class).invoke(b.getConstructor().newInstance(), files);
		Class<?> c = p.getClass();
		final Map<String, Object> listed = new HashMap<String, Object>();
		NewVanillaPack.ResourceOutput output = new NewVanillaPack.ResourceOutput() {
			@Override
			public void accept(Location at, IoSupplier<InputStream> supplier) {
				listed.put(at.toString(), supplier);
			}
		};
		c.getMethod("listResources", PackType.class, String.class, String.class, NewVanillaPack.ResourceOutput.class)
				.invoke(p, PackType.CLIENT_RESOURCES, "minecraft", "font", output);
		assertEquals(3, listed.size());
		assertEquals(BadgeFont.addProviders(NEW_FONT), read(((IoSupplier<?>) listed.get(BadgeFont.DEFAULT_FONT)).get()));
		assertFalse(h.font.ready(), "the uniform font is listed but not read yet");
		assertEquals(BadgeFont.addProviders(NEW_FONT), read(((IoSupplier<?>) listed.get(BadgeFont.UNIFORM_FONT)).get()),
				"Force Unicode Font: the same badge providers in the uniform font");
		assertEquals("{}", read(((IoSupplier<?>) listed.get("minecraft:font/include/space.json")).get()));
		java.lang.reflect.Method get = c.getMethod("getResource", PackType.class, Location.class);
		for (String sheet : new String[] {BadgeFont.TAG_SHEET, BadgeFont.TAB_SHEET}) {
			IoSupplier<?> s = (IoSupplier<?>) get.invoke(p, PackType.CLIENT_RESOURCES, new Location("minecraft:textures/font/" + sheet + ".png"));
			assertNotNull(s);
			byte[] png = BadgeArt.readAll((InputStream) s.get(), 1 << 20);
			assertEquals('P', png[1]);
		}
		assertNull(get.invoke(p, PackType.CLIENT_RESOURCES, new Location("minecraft:textures/font/other.png")));
		assertTrue(h.font.ready());
	}

	@Test
	void everyFontTheGameCanUseIsPatchedBeforeTheBadgeIsShown() throws Exception {
		BadgeFont font = new BadgeFont();
		java.util.function.BiFunction<String, Boolean, Object> read = (at, ignored) -> {
			try {
				return font.resource(new ByteArrayInputStream(NEW_FONT.getBytes(StandardCharsets.UTF_8)), new Location(at), BadgeFont.STREAM);
			} catch (RuntimeException e) {
				throw e;
			}
		};
		font.resource(null, new Location("minecraft:textures/font/" + BadgeFont.TAG_SHEET + ".png"), BadgeFont.STREAM);
		font.resource(null, new Location("minecraft:textures/font/" + BadgeFont.TAB_SHEET + ".png"), BadgeFont.STREAM);
		assertFalse(font.ready());
		read.apply(BadgeFont.DEFAULT_FONT, false);
		assertTrue(font.ready(), "a game without a uniform font file (1.13-1.15)");
		// 1.16+: the uniform font asked for but not patched (supplier type unknown): no badge glyph, no box.
		Object supplier = new Object();
		assertSame(supplier, font.resource(supplier, new Location(BadgeFont.UNIFORM_FONT), BadgeFont.SUPPLIER));
		assertFalse(font.ready());
		assertNull(font.why(), "still loading: nothing to say yet");
		BadgeFont uniformOnly = new BadgeFont();
		read = (at, ignored) -> uniformOnly.resource(new ByteArrayInputStream(NEW_FONT.getBytes(StandardCharsets.UTF_8)), new Location(at), BadgeFont.STREAM);
		read.apply(BadgeFont.UNIFORM_FONT, true);
		assertFalse(uniformOnly.ready(), "the default font is needed too");
	}

	@Test
	void forceUnicodeFontOn113To115ShowsNoBoxInsteadOfTheBadge() throws Exception {
		java.io.File options = java.io.File.createTempFile("options", ".txt");
		try {
			java.nio.file.Files.write(options.toPath(), "guiScale:2\nforceUnicodeFont:true\n".getBytes(StandardCharsets.UTF_8));
			BadgeFont font = new BadgeFont();
			font.options = options;
			font.resource(new ByteArrayInputStream(OLD_FONT.getBytes(StandardCharsets.UTF_8)), new Location(BadgeFont.DEFAULT_FONT), BadgeFont.STREAM);
			font.resource(null, new Location("minecraft:textures/font/" + BadgeFont.TAG_SHEET + ".png"), BadgeFont.STREAM);
			font.resource(null, new Location("minecraft:textures/font/" + BadgeFont.TAB_SHEET + ".png"), BadgeFont.STREAM);
			assertFalse(font.ready(), "the game would draw missing-glyph boxes");
			assertNotNull(font.why());
			java.nio.file.Files.write(options.toPath(), "forceUnicodeFont:false\n".getBytes(StandardCharsets.UTF_8));
			Thread.sleep(3100);
			assertTrue(font.ready(), "turned off again");
		} finally {
			options.delete();
		}
	}

	@Test
	void noReasonIsGivenBeforeTheGameHasLoadedItsFonts() {
		BadgeFont font = new BadgeFont();
		Hooks.packHooked = true;
		assertNull(font.why());
		assertFalse(font.ready());
		Hooks.packHooked = false;
		assertNotNull(new BadgeFont().why(), "no pack hooked at all: a real reason");
	}

	@Test
	void onlyTheFontListingIsWrapped() {
		BadgeFont font = new BadgeFont();
		BiConsumer<Object, Object> out = (a, b) -> { };
		assertSame(out, font.listing(out, "lang"));
		assertSame(out, font.listing(out, null));
	}

	@Test
	void proxiesNeverThrowForInterfaceDefaultMethods() throws Exception {
		BadgeFont font = new BadgeFont();
		final int[] seen = {0};
		NewVanillaPack.ResourceOutput original = (at, supplier) -> seen[0]++;
		font.resource(new Object(), new Location("minecraft:other"), BadgeFont.SUPPLIER);
		IoSupplier<InputStream> learnt = () -> new ByteArrayInputStream(new byte[0]);
		font.resource(learnt, new Location("minecraft:textures/font/x.png"), BadgeFont.SUPPLIER);
		@SuppressWarnings("unchecked")
		BiConsumer<Object, Object> wrapped = (BiConsumer<Object, Object>) font.listing(original, "font");
		assertNotNull(wrapped);
		BiConsumer<Object, Object> both = wrapped.andThen((a, b) -> seen[0] += 10);
		both.accept(new Location("minecraft:font/other.json"), learnt);
		assertEquals(11, seen[0], "andThen is the game's own default method: delegated");
		assertTrue(wrapped.toString().startsWith("ArcticAgent("));
	}

	@Test
	void flatTextWithoutABadgeIsReturnedAsIs() {
		String plain = "§cFrosty §lbold§r and §a" + "x";
		assertSame(plain, Hooks.flat(plain));
		String noCodes = "Frosty";
		assertSame(noCodes, Hooks.flat(noCodes));
		String glyphNoCodes = "" + BadgeFont.glyph(0, true) + "Frosty";
		assertEquals("Frosty", Hooks.flat(glyphNoCodes), "a typed badge character is dropped");
	}

	@Test
	void badgeCharactersNotMadeByTheAgentAreDropped() {
		String ours = BadgeFont.prefix(2, true);
		assertSame("hello", Hooks.clean("hello"));
		String same = ours + "Frosty";
		assertSame(same, Hooks.clean(same), "the agent's own badge is kept, same string");
		assertSame(null, Hooks.clean(null));
		assertEquals("hi there", Hooks.clean("hi " + BadgeFont.glyph(0, false) + "there"), "tag glyph typed");
		assertEquals("hi there", Hooks.clean("hi " + BadgeFont.glyph(0, true) + "there"), "tab glyph typed");
		StringBuilder every = new StringBuilder("<x> ");
		for (char c = BadgeFont.TAG_BASE - 4; c < BadgeFont.TAB_BASE + BadgeArt.variants() + 4; c++) {
			every.append(c);
		}
		String cleaned = (String) Hooks.clean(every.toString());
		for (int i = 0; i < cleaned.length(); i++) {
			assertFalse(BadgeFont.isGlyph(cleaned.charAt(i)));
		}
		assertEquals(ours + "A", Hooks.clean(ours + BadgeFont.glyph(1, false) + "A"), "a second glyph after ours is not ours");
		assertEquals("§c" + "A", Hooks.clean("§c" + BadgeFont.glyph(1, false) + "A"), "other codes don't count");
		assertEquals("A" + ours + "B", Hooks.clean(BadgeFont.glyph(1, true) + "A" + ours + BadgeFont.glyph(1, true) + "B"));
		Agent.stop("test");
		String typed = "x" + BadgeFont.glyph(0, false);
		assertSame(typed, Hooks.clean(typed), "agent stopped: text is left alone");
	}

	@Test
	void forgedMarkersAreStripped() {
		char g = BadgeFont.glyph(1, true);
		String marker = BadgeFont.MARKER;
		assertEquals(14, marker.length());
		assertTrue(marker.endsWith("§f"));
		// Only the glyph goes; colour codes stay (zero width).
		assertEquals("§fA", Hooks.clean("§f" + g + "A"), "a plain §f, which servers make from &f");
		assertEquals("§FA", Hooks.clean("§F" + g + "A"));
		assertEquals("A", Hooks.clean(g + "A"), "no codes at all");
		assertEquals("§c§fA", Hooks.clean("§c§f" + g + "A"));
		char[] wrong = marker.toCharArray();
		wrong[1] = wrong[1] == '0' ? '1' : '0';
		assertEquals(new String(wrong) + "A", Hooks.clean(new String(wrong) + g + "A"), "a guessed marker with one wrong digit");
		assertEquals(marker.toUpperCase() + "A", Hooks.clean(marker.toUpperCase() + g + "A"), "case-sensitive");
		assertEquals(marker.substring(2) + "A", Hooks.clean(marker.substring(2) + g + "A"), "marker without its first code");
		assertEquals(marker + g + "A", Hooks.clean(marker + g + "A"), "the session marker");
		assertEquals("x" + marker + g + "A", Hooks.clean("x" + marker + g + "A"));
		assertEquals("§1" + marker + g + "A", Hooks.clean("§1" + marker + g + "A"), "other codes in front are fine");
		assertEquals("A" + marker + g, Hooks.clean(g + "A" + marker + g), "only the glyph that follows it stays");
		assertEquals(marker + g + "§f" + "B", Hooks.clean(marker + g + "§f" + BadgeFont.glyph(2, true) + "B"));
		assertEquals("§fA", Hooks.flat("§f" + g + "A"), "flat text too");
		assertSame("plain", Hooks.clean("plain"));
	}

	@Test
	void aBrokenFontTurnsTheBadgeOffOnce() throws Exception {
		BadgeFont font = new BadgeFont();
		Object stream = font.resource(new ByteArrayInputStream("{\"nothing\":1}".getBytes(StandardCharsets.UTF_8)),
				new Location(BadgeFont.DEFAULT_FONT), BadgeFont.STREAM);
		assertEquals("{\"nothing\":1}", read((InputStream) stream));
		assertFalse(font.ready());
		assertNotNull(font.why());
		Object later = new Object();
		assertSame(later, font.resource(later, new Location(BadgeFont.DEFAULT_FONT), BadgeFont.SUPPLIER), "off: everything as it was");
		BiConsumer<Object, Object> out = (a, b) -> { };
		assertSame(out, font.listing(out, "font"));
	}

	private static Hooks installed() {
		Hooks h = new Hooks(new Looks(new TestSupport.FakeSource(), new TestSupport.ManualClock(), false), TestSupport.SERVER);
		Hooks.install(h);
		return h;
	}

	static String read(Object in) throws Exception {
		return new String(BadgeArt.readAll((InputStream) in, 1 << 20), StandardCharsets.UTF_8);
	}
}
