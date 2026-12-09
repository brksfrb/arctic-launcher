package com.arcticlauncher.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.ByteArrayInputStream;

import org.junit.jupiter.api.Test;

class LocalTexturesTest {
	@Test
	void onlyTextureHashesAreServed() {
		assertEquals(TestSupport.SKIN, LocalTextures.requestedHash("GET /" + TestSupport.SKIN + ".png HTTP/1.1\r\nHost: x\r\n\r\n"));
		assertNull(LocalTextures.requestedHash("GET /v1/players?uuids=x HTTP/1.1\r\n\r\n"));
		assertNull(LocalTextures.requestedHash("GET /../../etc/passwd.png HTTP/1.1\r\n\r\n"));
		assertNull(LocalTextures.requestedHash("POST /" + TestSupport.SKIN + ".png HTTP/1.1\r\n\r\n"));
		assertNull(LocalTextures.requestedHash("GET http://evil/" + TestSupport.SKIN + ".png HTTP/1.1\r\n\r\n"));
		assertNull(LocalTextures.requestedHash(""));
	}

	@Test
	void theRequestHeadEndsAtTheBlankLine() throws Exception {
		String head = "GET /a.png HTTP/1.1\r\nUser-Agent: Java/1.8.0_51\r\n\r\n";
		assertEquals(head, LocalTextures.readHead(new ByteArrayInputStream((head + "body").getBytes("US-ASCII"))));
	}

	@Test
	void javaEightGamesAreServedLocally() {
		Hooks direct = new Hooks(new Looks(new TestSupport.FakeSource(), Looks.SYSTEM_CLOCK, false), TestSupport.SERVER);
		assertEquals(TestSupport.SERVER + "/v1/textures/" + TestSupport.SKIN + ".png", direct.textureUrl(TestSupport.SKIN));
		LocalTextures local = LocalTextures.start(TestSupport.SERVER);
		Hooks hooks = new Hooks(new Looks(new TestSupport.FakeSource(), Looks.SYSTEM_CLOCK, false), TestSupport.SERVER, local);
		String url = hooks.textureUrl(TestSupport.SKIN);
		assertEquals(true, url.startsWith("http://127.0.0.1:") && url.endsWith("/" + TestSupport.SKIN + ".png"), url);
	}
}
