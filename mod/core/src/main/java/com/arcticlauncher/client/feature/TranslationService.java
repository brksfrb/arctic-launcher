package com.arcticlauncher.client.feature;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Turns a line of chat into another language. Blocking: callers run it off the render and tick threads
 * ({@link ChatTranslate} does).
 *
 * <p>Two backends, switched by the endpoint setting:
 * <ul>
 * <li>empty: Google's keyless web endpoint, straight from the client (for testing before the server
 * route ships);</li>
 * <li>a URL: Arctic's own route. {@code POST <url>} with {@code {"text": "...", "target": "de"}},
 * answered with {@code {"text": "...", "source": "en"}} (HTTP 2xx), or {@code {"error": "..."}}.</li>
 * </ul>
 */
public interface TranslationService {
	/** Connect and read limit, each. */
	int TIMEOUT_MS = 5000;
	/** Longest line sent (chat lines are short; a server can still send a wall of text). */
	int MAX_CHARS = 1000;

	final class Result {
		public final String text;
		/** The detected language of the original (a code like "en"), or "" when unknown. */
		public final String source;

		public Result(String text, String source) {
			this.text = text;
			this.source = source == null ? "" : source;
		}
	}

	Result translate(String text, String target) throws IOException;

	/** HTTP 429 or 503: the service asks for a pause. {@link #retryAfterSec} is its Retry-After (0 when none). */
	final class RateLimited extends IOException {
		private static final long serialVersionUID = 1L;
		public final int retryAfterSec;

		public RateLimited(String message, int retryAfterSec) {
			super(message);
			this.retryAfterSec = Math.max(0, retryAfterSec);
		}
	}

	/** The backend for an endpoint setting: blank is Google's web endpoint, anything else Arctic's route. */
	static TranslationService forEndpoint(String endpoint) {
		String e = endpoint == null ? "" : endpoint.trim();
		return e.isEmpty() ? new Google(Google.URL) : new Arctic(e);
	}

	/** {@code translate.googleapis.com/translate_a/single?client=gtx}: no key, GET, a nested array back. */
	final class Google implements TranslationService {
		static final String URL = "https://translate.googleapis.com/translate_a/single";
		private final String base;

		public Google(String base) {
			this.base = base;
		}

		@Override
		public Result translate(String text, String target) throws IOException {
			return get(text, target);
		}

		private Result get(String text, String target) throws IOException {
			String url = base + "?client=gtx&sl=auto&tl=" + enc(target) + "&dt=t&q=" + enc(text);
			return parse(new String(Net.request("GET", url, null), StandardCharsets.UTF_8));
		}

		/** {@code [[["Hallo","Hello",null,null,10],...],null,"en",...]}: the pieces of [0], and [2] the source. */
		static Result parse(String body) throws IOException {
			try {
				JsonArray root = new JsonParser().parse(body).getAsJsonArray();
				StringBuilder out = new StringBuilder();
				JsonElement parts = root.get(0);
				if (parts != null && parts.isJsonArray()) {
					for (JsonElement part : parts.getAsJsonArray()) {
						if (part.isJsonArray() && part.getAsJsonArray().size() > 0 && part.getAsJsonArray().get(0).isJsonPrimitive()) {
							out.append(part.getAsJsonArray().get(0).getAsString());
						}
					}
				}
				String source = root.size() > 2 && root.get(2).isJsonPrimitive() ? root.get(2).getAsString() : "";
				if (out.length() == 0) {
					throw new IOException("empty translation");
				}
				return new Result(out.toString(), source);
			} catch (RuntimeException e) {
				throw new IOException("unreadable answer", e);
			}
		}
	}

	/** Arctic's server: {@code POST {text, target}} → {@code {text, source}}. */
	final class Arctic implements TranslationService {
		private final String url;

		public Arctic(String url) {
			this.url = url;
		}

		@Override
		public Result translate(String text, String target) throws IOException {
			JsonObject req = new JsonObject();
			req.addProperty("text", text);
			req.addProperty("target", target);
			String body = new String(Net.request("POST", url, req.toString().getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8);
			return parse(body);
		}

		static Result parse(String body) throws IOException {
			try {
				JsonObject o = new JsonParser().parse(body).getAsJsonObject();
				if (o.has("error") && !o.has("text")) {
					throw new IOException(o.get("error").getAsString());
				}
				String text = o.get("text").getAsString();
				if (text.isEmpty()) {
					throw new IOException("empty translation");
				}
				return new Result(text, o.has("source") && !o.get("source").isJsonNull() ? o.get("source").getAsString() : "");
			} catch (RuntimeException e) {
				throw new IOException("unreadable answer", e);
			}
		}
	}

	static String enc(String s) {
		try {
			return URLEncoder.encode(s, "UTF-8");
		} catch (java.io.UnsupportedEncodingException e) {
			throw new IllegalStateException(e);
		}
	}

	/** One request with the 5 s limits, through the client's proxy setting. */
	final class Net {
		private static final int MAX_BYTES = 256 * 1024;

		private Net() {}

		@SuppressWarnings("deprecation")
		static byte[] request(String method, String url, byte[] body) throws IOException {
			URL target = new URL(url);
			java.net.Proxy route = "127.0.0.1".equals(target.getHost()) || "localhost".equals(target.getHost())
					? java.net.Proxy.NO_PROXY : com.arcticlauncher.client.looks.Http.proxy();
			HttpURLConnection c = (HttpURLConnection) target.openConnection(route);
			try {
				c.setRequestMethod(method);
				c.setConnectTimeout(TIMEOUT_MS);
				c.setReadTimeout(TIMEOUT_MS);
				c.setRequestProperty("User-Agent", "arctic-client/1");
				c.setRequestProperty("Accept", "application/json");
				if (body != null) {
					c.setDoOutput(true);
					c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
					try (OutputStream out = c.getOutputStream()) {
						out.write(body);
					}
				}
				int status = c.getResponseCode();
				if (status / 100 != 2) {
					InputStream err = c.getErrorStream();
					String detail = "";
					if (err != null) {
						try {
							JsonObject o = new JsonParser().parse(new String(read(err), StandardCharsets.UTF_8)).getAsJsonObject();
							detail = o.has("error") ? ": " + o.get("error").getAsString() : "";
						} catch (RuntimeException | IOException ignored) {
							// The status alone.
						}
					}
					if (status == 429 || status == 503) {
						int wait = 0;
						try {
							wait = Integer.parseInt(c.getHeaderField("Retry-After").trim());
						} catch (RuntimeException ignored) {
							// No header, or a date: the caller's own backoff.
						}
						throw new RateLimited("HTTP " + status + detail, wait);
					}
					throw new IOException("HTTP " + status + detail);
				}
				return read(c.getInputStream());
			} finally {
				c.disconnect();
			}
		}

		private static byte[] read(InputStream in) throws IOException {
			try {
				ByteArrayOutputStream out = new ByteArrayOutputStream();
				byte[] buf = new byte[8192];
				int n;
				while ((n = in.read(buf)) != -1) {
					if (out.size() + n > MAX_BYTES) {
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
}
