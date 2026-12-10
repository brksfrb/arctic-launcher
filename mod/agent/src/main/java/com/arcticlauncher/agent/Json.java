package com.arcticlauncher.agent;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Just enough JSON for the Arctic server's answers and texture payloads: objects as maps, arrays as
 * lists, strings, numbers as doubles, booleans and null. The agent can't count on the game's Gson
 * (each loader puts it somewhere else).
 */
final class Json {
	private static final int MAX_DEPTH = 32;
	private final String s;
	private int i;

	private Json(String s) {
		this.s = s;
	}

	static Object parse(String text) throws IOException {
		Json p = new Json(text);
		Object v = p.value(0);
		p.space();
		if (p.i != p.s.length()) {
			throw p.error("trailing text");
		}
		return v;
	}

	private Object value(int depth) throws IOException {
		if (depth > MAX_DEPTH) {
			throw error("too deep");
		}
		space();
		if (i >= s.length()) {
			throw error("end of text");
		}
		char c = s.charAt(i);
		switch (c) {
		case '{':
			return object(depth);
		case '[':
			return array(depth);
		case '"':
			return string();
		case 't':
			return word("true", Boolean.TRUE);
		case 'f':
			return word("false", Boolean.FALSE);
		case 'n':
			return word("null", null);
		default:
			return number();
		}
	}

	private Map<String, Object> object(int depth) throws IOException {
		Map<String, Object> out = new LinkedHashMap<String, Object>();
		i++;
		space();
		if (peek() == '}') {
			i++;
			return out;
		}
		while (true) {
			space();
			if (peek() != '"') {
				throw error("key expected");
			}
			String key = string();
			space();
			expect(':');
			out.put(key, value(depth + 1));
			space();
			char c = next();
			if (c == '}') {
				return out;
			}
			if (c != ',') {
				throw error("',' or '}' expected");
			}
		}
	}

	private List<Object> array(int depth) throws IOException {
		List<Object> out = new ArrayList<Object>();
		i++;
		space();
		if (peek() == ']') {
			i++;
			return out;
		}
		while (true) {
			out.add(value(depth + 1));
			space();
			char c = next();
			if (c == ']') {
				return out;
			}
			if (c != ',') {
				throw error("',' or ']' expected");
			}
		}
	}

	private String string() throws IOException {
		expect('"');
		StringBuilder out = new StringBuilder();
		while (true) {
			char c = next();
			if (c == '"') {
				return out.toString();
			}
			if (c != '\\') {
				out.append(c);
				continue;
			}
			char e = next();
			switch (e) {
			case 'b':
				out.append('\b');
				break;
			case 'f':
				out.append('\f');
				break;
			case 'n':
				out.append('\n');
				break;
			case 'r':
				out.append('\r');
				break;
			case 't':
				out.append('\t');
				break;
			case 'u':
				if (i + 4 > s.length()) {
					throw error("bad escape");
				}
				try {
					out.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
				} catch (NumberFormatException x) {
					throw error("bad escape");
				}
				i += 4;
				break;
			default:
				out.append(e);
			}
		}
	}

	private Object number() throws IOException {
		int start = i;
		while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) {
			i++;
		}
		if (start == i) {
			throw error("unexpected character");
		}
		try {
			return Double.valueOf(s.substring(start, i));
		} catch (NumberFormatException e) {
			throw error("bad number");
		}
	}

	private Object word(String w, Object v) throws IOException {
		if (!s.startsWith(w, i)) {
			throw error("unexpected word");
		}
		i += w.length();
		return v;
	}

	private void space() {
		while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
			i++;
		}
	}

	private char peek() throws IOException {
		if (i >= s.length()) {
			throw error("end of text");
		}
		return s.charAt(i);
	}

	private char next() throws IOException {
		char c = peek();
		i++;
		return c;
	}

	private void expect(char c) throws IOException {
		if (next() != c) {
			throw error("'" + c + "' expected");
		}
	}

	private IOException error(String what) {
		return new IOException("bad JSON at " + i + ": " + what);
	}
}
