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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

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

	private final String server;
	private final ServerSocket socket;
	private final ExecutorService pool;

	private LocalTextures(String server, ServerSocket socket) {
		this.server = server;
		this.socket = socket;
		this.pool = new ThreadPoolExecutor(1, 2, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>(64), new ThreadFactory() {
			@Override
			public Thread newThread(Runnable r) {
				Thread t = new Thread(r, "ArcticAgent textures");
				t.setDaemon(true);
				return t;
			}
		}, new ThreadPoolExecutor.DiscardPolicy());
	}

	/** Whether this Java's own downloads are turned away (Java 8 and older say "Java/1.x"). */
	static boolean needed() {
		return System.getProperty("java.specification.version", "").startsWith("1.");
	}

	/** Listening on 127.0.0.1, or null when that isn't possible (then the game asks the server directly). */
	static LocalTextures start(String server) {
		try {
			ServerSocket socket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
			final LocalTextures local = new LocalTextures(server, socket);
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

	private void acceptLoop() {
		while (!socket.isClosed()) {
			try {
				final Socket client = socket.accept();
				pool.execute(new Runnable() {
					@Override
					public void run() {
						serve(client);
					}
				});
			} catch (Throwable t) {
				if (socket.isClosed()) {
					return;
				}
			}
		}
	}

	private void serve(Socket client) {
		try {
			client.setSoTimeout(TIMEOUT_MS);
			String hash = requestedHash(readHead(client.getInputStream()));
			OutputStream out = client.getOutputStream();
			byte[] png = hash == null ? null : fetch(hash);
			if (png == null) {
				out.write(("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes(ASCII));
			} else {
				out.write(("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: " + png.length
						+ "\r\nConnection: close\r\n\r\n").getBytes(ASCII));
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

	private byte[] fetch(String hash) throws IOException {
		HttpURLConnection c = (HttpURLConnection) new URL(Looks.textureUrl(server, hash)).openConnection();
		c.setConnectTimeout(Looks.HttpSource.TIMEOUT_MS);
		c.setReadTimeout(Looks.HttpSource.TIMEOUT_MS);
		c.setInstanceFollowRedirects(false);
		c.setRequestProperty("User-Agent", "arctic-agent/1");
		try {
			if (c.getResponseCode() != 200) {
				return null;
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
