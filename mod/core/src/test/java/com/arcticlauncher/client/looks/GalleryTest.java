package com.arcticlauncher.client.looks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

class GalleryTest {
	private static final String A = "0123456789abcdef0123456789abcdef01234567";
	private static final String B = "89abcdef0123456789abcdef0123456789abcdef";

	@Test
	void browseUrlsMatchTheLaunchers() {
		assertEquals("https://x.io/v1/gallery?sort=popular&q=ice%20knight&category=&offset=0&limit=48",
				Gallery.browseUrl("https://x.io", false, false, "  ice knight ", 0));
		assertEquals("https://x.io/v1/cape-gallery?sort=new&q=&offset=96&limit=48", Gallery.browseUrl("https://x.io", true, true, "", 96));
		assertEquals("https://x.io/v1/gallery?sort=popular&q=a%26b%3D%C3%BC&category=&offset=0&limit=48",
				Gallery.browseUrl("https://x.io", false, false, "a&b=ü", -5));
		assertEquals("https://x.io/v1/cape-gallery/ab%2F%2E%2E%2Fc/use", Gallery.useUrl("https://x.io", true, "ab/../c"));
		assertEquals("https://x.io/v1/gallery/abc/use", Gallery.useUrl("https://x.io", false, "abc"));
	}

	@Test
	void onlyHttpsOrThisPc() {
		assertTrue(Gallery.secure("https://cosmetics.example.com"));
		assertTrue(Gallery.secure("http://127.0.0.1:18990"));
		assertFalse(Gallery.secure("http://cosmetics.example.com"));
		assertFalse(Gallery.secure("ftp://x"));
		assertFalse(Gallery.secure(null));
		assertFalse(Gallery.secure("not a url"));
	}

	@Test
	void skinPagesAreReadAndBadItemsLeftOut() {
		String json = "{\"items\":[{\"id\":\"s1\",\"name\":\"Ice Knight\",\"texture\":\"" + A + "\",\"model\":\"slim\",\"category\":\"\",\"author\":\"Frost\",\"downloads\":12},"
				+ "{\"id\":\"s2\",\"name\":\"No texture\",\"texture\":\"../etc\",\"model\":\"classic\",\"author\":\"x\"},"
				+ "{\"name\":\"No id\",\"texture\":\"" + A + "\"},"
				+ "{\"id\":\"s3\",\"name\":\"A name much longer than thirty-two letters\",\"texture\":\"" + B + "\",\"model\":\"classic\",\"author\":\"Y\"}],\"total\":7}";
		Gallery.Page page = Gallery.parse(json, false);
		assertEquals(2, page.items.size());
		assertEquals(7, page.total);
		Gallery.Item first = page.items.get(0);
		assertEquals("s1", first.id);
		assertEquals("Ice Knight", first.name);
		assertEquals(A, first.texture);
		assertTrue(first.slim);
		assertEquals("Frost", first.author);
		assertEquals(12, first.downloads);
		Gallery.Item second = page.items.get(1);
		assertFalse(second.slim);
		assertEquals(32, second.name.length());
		assertEquals(0, second.downloads);
	}

	@Test
	void capePagesHaveNoArmModel() {
		Gallery.Page page = Gallery.parse("{\"items\":[{\"id\":\"c1\",\"name\":\"Wing\",\"texture\":\"" + B + "\",\"model\":\"slim\",\"author\":\"Z\",\"created\":5}],\"total\":1}", true);
		assertEquals(1, page.items.size());
		assertFalse(page.items.get(0).slim);
	}

	@Test
	void notAGalleryAnswerIsAnError() {
		assertThrows(IllegalArgumentException.class, () -> Gallery.parse("[]", false));
		assertThrows(IllegalArgumentException.class, () -> Gallery.parse("{\"error\":\"x\"}", false));
		assertThrows(IllegalArgumentException.class, () -> Gallery.parse("<html>", false));
		assertEquals(0, Gallery.parse("{\"items\":[]}", false).total);
	}

	@Test
	void useAnswerGivesTheTexture() {
		assertEquals(A, Gallery.parseUse("{\"texture\":\"" + A + "\"}"));
		assertThrows(IllegalArgumentException.class, () -> Gallery.parseUse("{\"texture\":\"nope\"}"));
		assertThrows(IllegalArgumentException.class, () -> Gallery.parseUse("oops"));
	}

	@Test
	void nextPagesJoinWithoutRepeats() {
		Gallery.Item a = new Gallery.Item("a", "A", A, false, "x", 0);
		Gallery.Item b = new Gallery.Item("b", "B", B, false, "x", 0);
		Gallery.Item a2 = new Gallery.Item("a", "A again", A, false, "x", 0);
		List<Gallery.Item> joined = Gallery.append(Arrays.asList(a), Arrays.asList(a2, b));
		assertEquals(2, joined.size());
		assertEquals("A", joined.get(0).name);
		assertEquals("b", joined.get(1).id);
	}

	@Test
	void pageCountsWhatTheServerSent() {
		String json = "{\"items\":[{\"id\":\"a\",\"texture\":\"" + A + "\"},{\"id\":\"\",\"texture\":\"x\"},5],\"total\":9}";
		Gallery.Page page = Gallery.parse(json, false);
		assertEquals(1, page.items.size());
		assertEquals(3, page.returned);
		assertEquals(0, Gallery.parse("{\"items\":[],\"total\":9}", false).returned);
	}

	@Test
	void downloadNamesAreSafe() {
		assertEquals("Ice_Knight.png", Gallery.fileName("Ice Knight", "skin"));
		assertEquals("etcpasswd.png", Gallery.fileName("../../etc/passwd", "skin"));
		assertEquals("skin.png", Gallery.fileName(" ... ", "skin"));
		assertEquals("cape.png", Gallery.fileName(null, "cape"));
	}
}
