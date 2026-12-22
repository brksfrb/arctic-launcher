package com.arcticlauncher.client.looks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URL;

import org.junit.jupiter.api.Test;

class HttpLimitTest {
	@Test
	void theLocalBridgeMayAnswerWithABigPicture() throws Exception {
		assertEquals(Http.MAX_LOCAL_BYTES, Http.maxBytes(new URL("http://127.0.0.1:5000/v1/icon")));
		assertTrue(Http.MAX_LOCAL_BYTES > Http.maxBytes(new URL("https://example.com/x")));
		// A 1024 px picture as PNG (up to ~4 MB worst case) in base64 plus JSON fits.
		assertTrue(4 * 1024 * 1024 * 4 / 3 + 64 < Http.MAX_LOCAL_BYTES);
	}
}
