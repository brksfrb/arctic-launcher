package com.arcticlauncher.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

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
		Looks looks = new Looks(new TestSupport.FakeSource(), Looks.SYSTEM_CLOCK, false);
		LocalTextures local = LocalTextures.start(TestSupport.SERVER, looks);
		try {
			Hooks hooks = new Hooks(looks, TestSupport.SERVER, local);
			String url = hooks.textureUrl(TestSupport.SKIN);
			assertEquals(true, url.startsWith("http://127.0.0.1:") && url.endsWith("/" + TestSupport.SKIN + ".png"), url);
		} finally {
			local.close();
		}
	}

	@Test
	void texturesAreServedAndMissingOnesAre404() throws Exception {
		final byte[] png = {(byte) 0x89, 'P', 'N', 'G'};
		LocalTextures local = LocalTextures.start(new LocalTextures.Fetcher() {
			@Override
			public byte[] fetch(String hash) {
				return hash.equals(TestSupport.SKIN) ? png : null;
			}
		}, never());
		try {
			Socket a = request(local, TestSupport.SKIN);
			String head = status(a);
			assertTrue(head.startsWith("HTTP/1.1 200 OK"), head);
			assertTrue(head.contains("Content-Length: 4"), head);
			assertEquals("404", status(request(local, TestSupport.CAPE)).substring(9, 12));
		} finally {
			local.close();
		}
	}

	@Test
	void busyRequestsGet503AndAreClosedNotDropped() throws Exception {
		final CountDownLatch release = new CountDownLatch(1);
		final AtomicInteger asked = new AtomicInteger();
		LocalTextures local = LocalTextures.start(new LocalTextures.Fetcher() {
			@Override
			public byte[] fetch(String hash) throws IOException {
				asked.incrementAndGet();
				try {
					release.await(10, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					throw new IOException(e);
				}
				return new byte[] {1};
			}
		}, never());
		try {
			int extra = 3;
			List<Socket> sockets = new ArrayList<Socket>();
			for (int i = 0; i < LocalTextures.THREADS + LocalTextures.QUEUE + extra; i++) {
				sockets.add(request(local, TestSupport.SKIN));
			}
			// The ones past the threads and the queue are answered at once, while the others wait.
			int busy = 0;
			for (Socket s : sockets.subList(LocalTextures.THREADS + LocalTextures.QUEUE, sockets.size())) {
				String head = status(s);
				assertTrue(head.startsWith("HTTP/1.1 503 "), head);
				busy++;
			}
			assertEquals(extra, busy);
			assertTrue(asked.get() <= LocalTextures.THREADS, "at most " + LocalTextures.THREADS + " fetches at once: " + asked.get());
			release.countDown();
			for (Socket s : sockets.subList(0, LocalTextures.THREADS + LocalTextures.QUEUE)) {
				String head = status(s);
				assertTrue(head.startsWith("HTTP/1.1 200 OK"), head);
			}
		} finally {
			release.countDown();
			local.close();
		}
	}

	@Test
	void whileLookupsBackOffTexturesAre404AtOnce() throws Exception {
		final AtomicInteger asked = new AtomicInteger();
		LocalTextures local = LocalTextures.start(new LocalTextures.Fetcher() {
			@Override
			public byte[] fetch(String hash) {
				asked.incrementAndGet();
				return new byte[] {1};
			}
		}, new BooleanSupplier() {
			@Override
			public boolean getAsBoolean() {
				return true;
			}
		});
		try {
			long start = System.nanoTime();
			assertTrue(status(request(local, TestSupport.SKIN)).startsWith("HTTP/1.1 404 "));
			assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2));
			assertEquals(0, asked.get());
		} finally {
			local.close();
		}
	}

	@Test
	void aFailedFetchPausesFetchingToo() throws Exception {
		final AtomicInteger asked = new AtomicInteger();
		LocalTextures local = LocalTextures.start(new LocalTextures.Fetcher() {
			@Override
			public byte[] fetch(String hash) throws IOException {
				asked.incrementAndGet();
				throw new IOException("down");
			}
		}, never());
		try {
			assertTrue(status(request(local, TestSupport.SKIN)).startsWith("HTTP/1.1 404 "));
			assertTrue(status(request(local, TestSupport.SKIN)).startsWith("HTTP/1.1 404 "));
			assertEquals(1, asked.get());
		} finally {
			local.close();
		}
	}

	@Test
	void backingOffFollowsTheLookups() throws Exception {
		TestSupport.ManualClock clock = new TestSupport.ManualClock();
		TestSupport.FakeSource source = new TestSupport.FakeSource();
		Looks looks = new Looks(source, clock, false);
		assertFalse(looks.backingOff());
		source.failing = true;
		looks.peek(java.util.UUID.randomUUID());
		looks.runOnce(false);
		assertTrue(looks.backingOff());
		clock.now += Looks.BACKOFF_MS;
		assertFalse(looks.backingOff());
	}

	private static BooleanSupplier never() {
		return new BooleanSupplier() {
			@Override
			public boolean getAsBoolean() {
				return false;
			}
		};
	}

	private static Socket request(LocalTextures local, String hash) throws IOException {
		URL url = new URL(local.url(hash));
		Socket s = new Socket("127.0.0.1", url.getPort());
		s.setSoTimeout(10000);
		OutputStream out = s.getOutputStream();
		out.write(("GET " + url.getPath() + " HTTP/1.1\r\nHost: 127.0.0.1\r\nUser-Agent: Java/1.8.0_51\r\n\r\n").getBytes("US-ASCII"));
		out.flush();
		return s;
	}

	/** The whole answer's head; the connection must be closed by the other side after it. */
	private static String status(Socket s) throws IOException {
		try {
			InputStream in = s.getInputStream();
			String head = LocalTextures.readHead(in);
			int len = Integer.parseInt(head.replaceAll("(?s).*Content-Length: (\\d+).*", "$1"));
			for (int i = 0; i < len; i++) {
				assertTrue(in.read() >= 0);
			}
			assertEquals(-1, in.read(), "closed after the answer");
			return head;
		} finally {
			s.close();
		}
	}
}
