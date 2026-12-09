package com.arcticlauncher.agent;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Arctic textures for games on Java 8 (Minecraft 1.8.9-1.16.5), served from {@code 127.0.0.1}.
 *
 * <p>The game downloads skins itself, and Java 8 says {@code Java/1.8.0_…} as its User-Agent,
 * which the Arctic server's firewall turns away. So on Java 8 the game is given
 * {@code http://127.0.0.1:<port>/<hash>.png}, and this fetches the texture from the Arctic server
 * the way the agent does its lookups. Only texture hashes are served, nothing else is forwarded;
 * nothing listens on other addresses.
 */
final class LocalTextures {
	private static final Charset ASCII = Charset.forName("US-ASCII");
	private static final int MAX_TEXTURE = 4 << 20;
	private static final int TIMEOUT_MS = 5000;
	/** At most this many textures fetched at once; idle threads end after {@link #IDLE_S}. */
	static final int THREADS = 4;
	/** Requests waiting for a thread; more than that are answered 503 at once. */
	static final int QUEUE = 16;
	private static final long IDLE_S = 30;

	/** Where texture bytes come from: the Arctic server, or a fake in tests. */
	interface Fetcher {
		/** The PNG, or null when there is none. Throws when the server can't be asked. */
		byte[] fetch(String hash) throws IOException;
	}

	private final ServerSocket socket;
	private final Fetcher fetcher;
	/** Whether the agent's lookups are backing off from a failing server (then no texture is asked for either). */
	private final BooleanSupplier backingOff;
	private final ThreadPoolExecutor pool;
	/** After a failed texture fetch nothing is asked until then (same pause as lookups). */
	private volatile long failedUntil;

	private LocalTextures(ServerSocket socket, Fetcher fetcher, BooleanSupplier backingOff) {
		this.socket = socket;
		this.fetcher = fetcher;
		this.backingOff = backingOff;
		this.pool = new ThreadPoolExecutor(THREADS, THREADS, IDLE_S, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>(QUEUE),
				new ThreadFactory() {
					@Override
					public Thread newThread(Runnable r) {
						Thread t = new Thread(r, "ArcticAgent textures");
						t.setDaemon(true);
						return t;
					}
				}, new RejectedExecutionHandler() {
					@Override
					public void rejectedExecution(Runnable r, ThreadPoolExecutor executor) {
						// Never left open: the game would wait for its read timeout.
						if (r instanceof Request) {
							answer(((Request) r).client, "503 Service Unavailable", null);
						}
					}
				});
		this.pool.allowCoreThreadTimeOut(true);
	}

	/** Whether this Java's own downloads are turned away (Java 8 and older say "Java/1.x"). */
	static boolean needed() {
		return System.getProperty("java.specification.version", "").startsWith("1.");
	}

	/** Listening on 127.0.0.1, or null when that isn't possible (then the game asks the server directly). */
	static LocalTextures start(final String server, final Looks looks) {
		return start(new Fetcher() {
			@Override
			public byte[] fetch(String hash) throws IOException {
				return download(server, hash);
			}
		}, new BooleanSupplier() {
			@Override
			public boolean getAsBoolean() {
				return looks.backingOff();
			}
		});
	}

	static LocalTextures start(Fetcher fetcher, BooleanSupplier backingOff) {
		try {
			ServerSocket socket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
			final LocalTextures local = new LocalTextures(socket, fetcher, backingOff);
			Thread accept = new Thread(new Runnable() {
				@Override
				public void run() {
					local.acceptLoop();
				}
			}, "ArcticAgent textures (127.0.0.1:" + socket.getLocalPort() + ")");
			accept.setDaemon(true);
			accept.start();
			return local;
		} catch (IOException e) {
			Log.info("textures on Java 8: no local port (" + e + "); the game asks the Arctic server itself");
			return null;
		}
	}

	String url(String hash) {
		return "http://127.0.0.1:" + socket.getLocalPort() + "/" + hash + ".png";
	}

	/** Tests only. */
	void close() {
		try {
			socket.close();
		} catch (IOException e) {
			// closed anyway
		}
		pool.shutdownNow();
	}

	private void acceptLoop() {
		while (!socket.isClosed()) {
			try {
				pool.execute(new Request(socket.accept()));
			} catch (Throwable t) {
				if (socket.isClosed()) {
					return;
				}
			}
		}
	}

	private final class Request implements Runnable {
		final Socket client;

		Request(Socket client) {
			this.client = client;
		}

		@Override
		public void run() {
			serve(client);
		}
	}

	private void serve(Socket client) {
		byte[] png = null;
		try {
			client.setSoTimeout(TIMEOUT_MS);
			String hash = requestedHash(readHead(client.getInputStream()));
			if (hash != null && !backingOff.getAsBoolean() && System.currentTimeMillis() >= failedUntil) {
				try {
					png = fetcher.fetch(hash);
				} catch (IOException e) {
					failedUntil = System.currentTimeMillis() + Looks.BACKOFF_MS;
				}
			}
		} catch (Throwable t) {
			// The game shows the normal skin.
		}
		answer(client, png == null ? "404 Not Found" : "200 OK", png);
	}

	/** Answers and closes the connection, whatever happens. */
	static void answer(Socket client, String status, byte[] png) {
		try {
			OutputStream out = client.getOutputStream();
			out.write(("HTTP/1.1 " + status + "\r\n" + (png != null ? "Content-Type: image/png\r\n" : "") + "Content-Length: "
					+ (png != null ? png.length : 0) + "\r\nConnection: close\r\n\r\n").getBytes(ASCII));
			if (png != null) {
				out.write(png);
			}
			out.flush();
		} catch (Throwable t) {
			// The game shows the normal skin.
		} finally {
			try {
				client.close();
			} catch (IOException e) {
				// closed anyway
			}
		}
	}

	/** The request line and headers, up to 8 KB. */
	static String readHead(InputStream in) throws IOException {
		ByteArrayOutputStream head = new ByteArrayOutputStream();
		int last = 0;
		while (head.size() < 8192) {
			int b = in.read();
			if (b < 0) {
				break;
			}
			head.write(b);
			last = (last << 8) | b;
			if (last == 0x0d0a0d0a || (last & 0xffff) == 0x0a0a) {
				break;
			}
		}
		return new String(head.toByteArray(), ASCII);
	}

	/** {@code GET /<40 hex>.png …} → the hash; anything else → null. */
	static String requestedHash(String head) {
		int end = head.indexOf('\r');
		String line = end < 0 ? head : head.substring(0, end);
		if (!line.startsWith("GET /") || !line.endsWith(" HTTP/1.1") && !line.endsWith(" HTTP/1.0")) {
			return null;
		}
		String path = line.substring(5, line.lastIndexOf(' '));
		if (!path.endsWith(".png")) {
			return null;
		}
		return Looks.hash(path.substring(0, path.length() - 4));
	}

	private static byte[] download(String server, String hash) throws IOException {
		HttpURLConnection c = (HttpURLConnection) new URL(Looks.textureUrl(server, hash)).openConnection();
		c.setConnectTimeout(Looks.HttpSource.CONNECT_TIMEOUT_MS);
		c.setReadTimeout(Looks.HttpSource.READ_TIMEOUT_MS);
		c.setInstanceFollowRedirects(false);
		c.setRequestProperty("User-Agent", "arctic-agent/1");
		try {
			int code = c.getResponseCode();
			if (code == 404) {
				return null;
			}
			if (code != 200) {
				throw new IOException("HTTP " + code);
			}
			InputStream in = c.getInputStream();
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			byte[] buf = new byte[8192];
			int r;
			while ((r = in.read(buf)) >= 0) {
				out.write(buf, 0, r);
				if (out.size() > MAX_TEXTURE) {
					return null;
				}
			}
			in.close();
			return out.toByteArray();
		} finally {
			c.disconnect();
		}
	}
}
