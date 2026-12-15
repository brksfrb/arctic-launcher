package com.arcticlauncher.client.packs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

class PackDetailTextTest {
	@Test
	void markdownBecomesPlainBlocks() {
		List<MarkdownText.Block> b = MarkdownText.parse("# Title\r\n\nSome **bold** and [a link](http://x.y) text\nsecond line.\n\n- one\n- two\n\n![shot](https://cdn.modrinth.com/a.png)\n");
		assertEquals(4, b.size());
		assertEquals(MarkdownText.Kind.HEADING, b.get(0).kind);
		assertEquals("Title", b.get(0).text);
		assertEquals("Some bold and a link text second line.", b.get(1).text);
		assertEquals(MarkdownText.Kind.ITEM, b.get(2).kind);
		assertEquals("two", b.get(3).text);
	}

	@Test
	void htmlIsStrippedNotRun() {
		List<MarkdownText.Block> b = MarkdownText.parse("<script>alert(1)</script><p align=\"center\"><img src=\"x\"><b>Hi</b> &amp; bye</p><!-- hidden -->§cred");
		assertEquals(1, b.size());
		assertEquals("Hi & bye cred", b.get(0).text);
	}

	@Test
	void hugeInputIsCapped() {
		StringBuilder big = new StringBuilder();
		for (int i = 0; i < 5000; i++) {
			big.append("line ").append(i).append("\n\n");
		}
		assertTrue(MarkdownText.parse(big.toString()).size() <= 300);
		assertTrue(MarkdownText.parse(null).isEmpty());
	}

	@Test
	void onlyModrinthsCdnOverHttps() {
		assertTrue(ModrinthUrls.allowed("https://cdn.modrinth.com/data/x/images/y.png"));
		assertFalse(ModrinthUrls.allowed("http://cdn.modrinth.com/a.png"));
		assertFalse(ModrinthUrls.allowed("https://cdn.modrinth.com.evil.com/a.png"));
		assertFalse(ModrinthUrls.allowed("https://evil.com/cdn.modrinth.com/a.png"));
		assertFalse(ModrinthUrls.allowed("https://cdn.modrinth.com@evil.com/a.png"));
		assertFalse(ModrinthUrls.allowed("https://user@cdn.modrinth.com/a.png"));
		assertFalse(ModrinthUrls.allowed("https://cdn.modrinth.com:8443/a.png"));
		assertFalse(ModrinthUrls.allowed("file:///etc/passwd"));
		assertFalse(ModrinthUrls.allowed(""));
		assertFalse(ModrinthUrls.allowed(null));
	}

	@Test
	void pngSizeReadsTheHeaderOnly() {
		byte[] png = new byte[33];
		png[0] = (byte) 0x89;
		png[1] = 'P';
		png[2] = 'N';
		png[3] = 'G';
		png[18] = 2;
		png[19] = (byte) 0x80; // 640
		png[22] = 1;
		png[23] = 0x68; // 360
		assertEquals(640, PackIcons.pngSize(png)[0]);
		assertEquals(360, PackIcons.pngSize(png)[1]);
		png[16] = 0x7f; // absurd width
		assertNull(PackIcons.pngSize(png));
		assertNull(PackIcons.pngSize(new byte[4]));
	}
}
