package com.arcticlauncher.client.looks;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** Tiny blocking HTTP client (Java 8, no dependencies). */
public final class Http {
	private static final int CONNECT_MS = 8000;
	private static final int READ_MS = 10000;
	private static final int MAX_BYTES = 4 * 1024 * 1024;
	/** The launcher's bridge on this PC answers with whole pictures (a 1024 px PNG in base64 can pass 4 MiB). */
	static final int MAX_LOCAL_BYTES = 16 * 1024 * 1024;
	/** A server that refused or could not be found is left alone briefly, doubling per failure up to a low maximum. */
	static final long DOWN_BASE_MS = 2000;
	static final long DOWN_MAX_MS = 6000;

	/** Through the user's proxy when one is set. */
	private static volatile java.net.Proxy proxy = java.net.Proxy.NO_PROXY;

	private Http() {}

	/** The server answered, but not with a 2xx. */
	public static final class Failed extends IOException {
		private static final long serialVersionUID = 1L;
		public final int status;

		Failed(int status, String message) {
			super(message);
			this.status = status;
		}
	}

	/** The request was not sent: this server could not be connected to a moment ago (no internet, say). */
	public static final class Unreachable extends IOException {
		private static final long serialVersionUID = 1L;

		Unreachable(String message) {
			super(message);
		}
	}

	/** Host to {untilMillis, failures}. */
	private static final java.util.concurrent.ConcurrentHashMap<String, long[]> DOWN = new java.util.concurrent.ConcurrentHashMap<String, long[]>();

	/** This PC (the launcher's bridge) is never held back: it is not the internet. */
	private static boolean local(URL u) {
		String h = u.getHost();
		return "127.0.0.1".equals(h) || "localhost".equals(h) || "[::1]".equals(h);
	}

	/** Refuses at once while the host is in its back-off, so a missing connection costs no waiting and no repeated errors. */
	static void checkReachable(URL u, long now) throws IOException {
		if (local(u)) {
			return;
		}
		long[] state = DOWN.get(u.getHost());
		if (state != null && now < state[0]) {
			throw new Unreachable(u.getHost() + " is unreachable (no connection); trying again in " + ((state[0] - now + 999) / 1000) + " s");
		}
	}

	/** True for a failure to reach the host at all (DNS or connect failure; never a timeout, a slow link, or an HTTP error). */
	static boolean noConnection(IOException e) {
		return e instanceof java.net.UnknownHostException || e instanceof java.net.ConnectException
				|| e instanceof java.net.NoRouteToHostException;
	}

	static void noteFailure(URL u, IOException e, long now) {
		if (local(u) || !noConnection(e)) {
			return;
		}
		long[] old = DOWN.get(u.getHost());
		int failures = old == null ? 0 : (int) Math.min(old[1] + 1, 10);
		DOWN.put(u.getHost(), new long[] {now + Math.min(DOWN_MAX_MS, DOWN_BASE_MS << failures), failures});
	}

	/** Any success means the connection works: every back-off ends. */
	static void noteSuccess(URL u) {
		if (!DOWN.isEmpty() && !local(u)) {
			DOWN.clear();
		}
	}

	/** Forget every back-off (a test, or the connection came back). */
	static void resetBackoff() {
		DOWN.clear();
	}

	/** Send requests through this proxy (null = directly). */
	/** The route requests take (the proxy setting, or direct). */
	public static java.net.Proxy proxy() {
		return proxy;
	}

	public static void useProxy(com.arcticlauncher.client.config.ProxyConfig p) {
		proxy = p == null ? java.net.Proxy.NO_PROXY
				: new java.net.Proxy(p.isHttp() ? java.net.Proxy.Type.HTTP : java.net.Proxy.Type.SOCKS, java.net.InetSocketAddress.createUnresolved(p.host(), p.port));
	}

	static byte[] get(String url, String token) throws IOException {
		return request("GET", url, token, null, null);
	}

	/** A download (e.g. a chat screenshot). */
	public static byte[] getBytes(String url, String token) throws IOException {
		return get(url, token);
	}

	/** Upload raw bytes (e.g. a PNG); returns the answer's text. */
	public static String postBytes(String url, String token, byte[] body, String contentType) throws IOException {
		return new String(request("POST", url, token, body, contentType), StandardCharsets.UTF_8);
	}

	public static String getText(String url, String token) throws IOException {
		return new String(get(url, token), StandardCharsets.UTF_8);
	}

	public static String send(String method, String url, String token, String json) throws IOException {
		byte[] body = json == null ? null : json.getBytes(StandardCharsets.UTF_8);
		return new String(request(method, url, token, body, "application/json"), StandardCharsets.UTF_8);
	}

	/** HTTPS trusts the system's certificates too (see {@link OsTrust}). */
	private static void trust(HttpURLConnection c) {
		if (c instanceof javax.net.ssl.HttpsURLConnection) {
			javax.net.ssl.SSLSocketFactory f = OsTrust.factory();
			if (f != null) {
				((javax.net.ssl.HttpsURLConnection) c).setSSLSocketFactory(f);
			}
		}
	}

	/**
	 * Stream a download into a file (for big files like resource packs);
	 * returns its SHA-1 (hex). The file is removed when anything fails.
	 */
	@SuppressWarnings("deprecation")
	public static String downloadTo(String url, java.io.File file, long maxBytes) throws IOException {
		URL target = new URL(url);
		checkReachable(target, System.currentTimeMillis());
		HttpURLConnection c = (HttpURLConnection) target.openConnection(proxy);
		trust(c);
		java.security.MessageDigest sha1;
		try {
			sha1 = java.security.MessageDigest.getInstance("SHA-1");
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IOException(e);
		}
		boolean done = false;
		try {
			c.setConnectTimeout(CONNECT_MS);
			c.setReadTimeout(READ_MS);
			c.setRequestProperty("User-Agent", "arctic-client/1");
			int status;
			try {
				status = c.getResponseCode();
			} catch (IOException e) {
				noteFailure(target, e, System.currentTimeMillis());
				throw e;
			}
			noteSuccess(target);
			if (status / 100 != 2) {
				throw new IOException("HTTP " + status);
			}
			try (InputStream in = c.getInputStream(); OutputStream out = new java.io.FileOutputStream(file)) {
				byte[] buf = new byte[65536];
				long total = 0;
				int n;
				while ((n = in.read(buf)) != -1) {
					total += n;
					if (total > maxBytes) {
						throw new IOException("the file is too big");
					}
					sha1.update(buf, 0, n);
					out.write(buf, 0, n);
				}
			}
			done = true;
		} finally {
			c.disconnect();
			if (!done) {
				file.delete();
			}
		}
		StringBuilder hex = new StringBuilder();
		for (byte b : sha1.digest()) {
			hex.append(String.format("%02x", b));
		}
		return hex.toString();
	}

	// new URL(String) is deprecated on new Javas but is what Java 8 has.
	@SuppressWarnings("deprecation")
	private static byte[] request(String method, String url, String token, byte[] body, String contentType)
			throws IOException {
		URL target = new URL(url);
		return request(method, target, token, body, contentType, CONNECT_MS, READ_MS);
	}

	/** Send JSON with a caller-specified timeout for this request. */
	@SuppressWarnings("deprecation")
	public static String send(String method, String url, String token, String json, int timeoutMillis) throws IOException {
		byte[] body = json.getBytes(StandardCharsets.UTF_8);
		return new String(request(method, new URL(url), token, body, "application/json",
				Math.min(CONNECT_MS, timeoutMillis), timeoutMillis), StandardCharsets.UTF_8);
	}

	/** Send raw request bytes with a custom Content-Type (such as multipart/form-data). */
	public static String sendBytes(String method, String url, String token, byte[] body, String contentType)
			throws IOException {
		return new String(request(method, url, token, body, contentType), StandardCharsets.UTF_8);
	}

	private static byte[] request(String method, URL target, String token, byte[] body, String contentType,
			int connectMillis, int readMillis) throws IOException {
		// This PC (the launcher's bridge) is never reached through the proxy.
		java.net.Proxy route = "127.0.0.1".equals(target.getHost()) ? java.net.Proxy.NO_PROXY : proxy;
		checkReachable(target, System.currentTimeMillis());
		HttpURLConnection c = (HttpURLConnection) target.openConnection(route);
		trust(c);
		try {
			c.setRequestMethod(method);
			c.setConnectTimeout(connectMillis);
			c.setReadTimeout(readMillis);
			c.setRequestProperty("User-Agent", "arctic-client/1");
			if (token != null) {
				c.setRequestProperty("Authorization", "Bearer " + token);
			}
			int status;
			try {
				if (body != null) {
					c.setDoOutput(true);
					c.setRequestProperty("Content-Type", contentType);
					OutputStream out = c.getOutputStream();
					try {
						out.write(body);
					} finally {
						out.close();
					}
				}
				status = c.getResponseCode();
			} catch (IOException e) {
				noteFailure(target, e, System.currentTimeMillis());
				throw e;
			}
			noteSuccess(target);
			if (status / 100 != 2) {
				throw new Failed(status, errorOf(c, status));
			}
			return read(c.getInputStream(), maxBytes(target));
		} finally {
			c.disconnect();
		}
	}

	/** The server's own words ({@code {"error": "..."}}), or the status. */
	private static String errorOf(HttpURLConnection c, int status) {
		try {
			InputStream err = c.getErrorStream();
			if (err != null) {
				String text = new String(read(err, MAX_BYTES), StandardCharsets.UTF_8);
				com.google.gson.JsonObject o = new com.google.gson.Gson().fromJson(text, com.google.gson.JsonObject.class);
				if (o != null && o.has("error")) {
					return o.get("error").getAsString();
				}
			}
		} catch (Exception ignored) {
			// Fall back to the status.
		}
		return "HTTP " + status;
	}

	static int maxBytes(URL u) {
		return local(u) ? MAX_LOCAL_BYTES : MAX_BYTES;
	}

	private static byte[] read(InputStream in, int max) throws IOException {
		try {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			byte[] buf = new byte[8192];
			int n;
			while ((n = in.read(buf)) != -1) {
				if (out.size() + n > max) {
					throw new IOException("response too large");
				}
				out.write(buf, 0, n);
			}
			return out.toByteArray();
		} finally {
			in.close();
		}
	}
}
