package com.arcticlauncher.client.looks;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class HttpOfflineTest {
	private static final long T0 = 1_000_000L;

	@AfterEach
	void reset() {
		Http.resetBackoff();
	}

	@Test
	void aMissingConnectionHoldsRequestsBackWithoutWaiting() throws Exception {
		URL api = new URL("https://api.example.invalid/v1/catalog");
		Http.noteFailure(api, new UnknownHostException("api.example.invalid"), T0);
		Http.Unreachable e = assertThrows(Http.Unreachable.class, () -> Http.checkReachable(api, T0 + 1000));
		assertTrue(e.getMessage().contains("api.example.invalid"));
		// After the back-off the host is tried again.
		assertDoesNotThrow(() -> Http.checkReachable(api, T0 + Http.DOWN_BASE_MS + 1));
	}

	@Test
	void backoffIsShortAndCapped() throws Exception {
		URL api = new URL("https://api.example.invalid/");
		for (int i = 0; i < 20; i++) {
			Http.noteFailure(api, new ConnectException("refused"), T0);
		}
		assertThrows(Http.Unreachable.class, () -> Http.checkReachable(api, T0 + Http.DOWN_MAX_MS - 1));
		assertDoesNotThrow(() -> Http.checkReachable(api, T0 + Http.DOWN_MAX_MS + 1));
	}

	@Test
	void aSuccessEndsEveryBackoff() throws Exception {
		URL api = new URL("https://api.example.invalid/");
		URL other = new URL("https://other.example.invalid/");
		Http.noteFailure(api, new ConnectException("refused"), T0);
		Http.noteSuccess(other);
		assertDoesNotThrow(() -> Http.checkReachable(api, T0 + 1));
	}

	@Test
	void slowAnswersAndHttpErrorsAreNotAMissingConnection() throws Exception {
		URL api = new URL("https://api.example.invalid/");
		Http.noteFailure(api, new SocketTimeoutException("Read timed out"), T0);
		Http.noteFailure(api, new IOException("HTTP 500"), T0);
		assertDoesNotThrow(() -> Http.checkReachable(api, T0 + 1));
		Http.noteFailure(api, new SocketTimeoutException("connect timed out"), T0);
		assertDoesNotThrow(() -> Http.checkReachable(api, T0 + 1));
		Http.noteFailure(api, new ConnectException("refused"), T0);
		assertThrows(Http.Unreachable.class, () -> Http.checkReachable(api, T0 + 1));
	}

	@Test
	void theLaunchersBridgeOnThisPcIsNeverHeldBack() throws Exception {
		URL bridge = new URL("http://127.0.0.1:40000/v1/skins");
		Http.noteFailure(bridge, new ConnectException("refused"), T0);
		assertDoesNotThrow(() -> Http.checkReachable(bridge, T0 + 1));
	}
}
