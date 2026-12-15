package com.arcticlauncher.client.packs;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Modrinth descriptions are markdown with some HTML. This turns one into plain
 * blocks (paragraphs, headings, list items) to draw as text: tags are removed
 * (never run), images dropped, links keep only their label.
 */
public final class MarkdownText {
	public enum Kind { HEADING, PARAGRAPH, ITEM }

	public static final class Block {
		public final Kind kind;
		public final String text;

		Block(Kind kind, String text) {
			this.kind = kind;
			this.text = text;
		}
	}

	private static final int MAX_CHARS = 30000;
	private static final int MAX_BLOCKS = 300;
	private static final Pattern COMMENT = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
	private static final Pattern SCRIPT = Pattern.compile("<(script|style)\\b.*?</\\1\\s*>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
	private static final Pattern BREAK = Pattern.compile("<\\s*(br|/p|/div|/h[1-6]|/li)\\b[^>]*>", Pattern.CASE_INSENSITIVE);
	private static final Pattern TAG = Pattern.compile("</?[A-Za-z!][^>]*>");
	private static final Pattern IMAGE = Pattern.compile("!\\[[^\\]]*\\]\\([^)]*\\)");
	private static final Pattern LINK = Pattern.compile("\\[([^\\]]*)\\]\\([^)]*\\)");
	private static final Pattern HEADING = Pattern.compile("^\\s{0,3}#{1,6}\\s+(.*?)\\s*#*\\s*$");
	private static final Pattern ITEM = Pattern.compile("^\\s*(?:[-*+]|\\d{1,3}[.)])\\s+(.*)$");
	private static final Pattern RULE = Pattern.compile("^\\s*([-*_])(\\s*\\1){2,}\\s*$");

	private MarkdownText() {}

	public static List<Block> parse(String markdown) {
		List<Block> out = new ArrayList<Block>();
		if (markdown == null) {
			return out;
		}
		String s = markdown.length() > MAX_CHARS ? markdown.substring(0, MAX_CHARS) : markdown;
		s = s.replace("\r\n", "\n").replace('\r', '\n');
		s = COMMENT.matcher(s).replaceAll("");
		s = SCRIPT.matcher(s).replaceAll("");
		s = BREAK.matcher(s).replaceAll("\n");
		s = TAG.matcher(s).replaceAll("");
		StringBuilder paragraph = new StringBuilder();
		boolean fence = false;
		for (String raw : s.split("\n", -1)) {
			if (out.size() >= MAX_BLOCKS) {
				break;
			}
			String line = raw.replace('\t', ' ');
			if (line.trim().startsWith("```") || line.trim().startsWith("~~~")) {
				flush(out, paragraph);
				fence = !fence;
				continue;
			}
			if (fence) {
				add(out, Kind.PARAGRAPH, line);
				continue;
			}
			if (line.trim().isEmpty() || RULE.matcher(line).matches()) {
				flush(out, paragraph);
				continue;
			}
			java.util.regex.Matcher m = HEADING.matcher(line);
			if (m.matches()) {
				flush(out, paragraph);
				add(out, Kind.HEADING, m.group(1));
				continue;
			}
			m = ITEM.matcher(line);
			if (m.matches()) {
				flush(out, paragraph);
				add(out, Kind.ITEM, m.group(1));
				continue;
			}
			String text = line.trim();
			while (text.startsWith(">")) {
				text = text.substring(1).trim();
			}
			if (paragraph.length() > 0) {
				paragraph.append(' ');
			}
			paragraph.append(text);
		}
		flush(out, paragraph);
		return out;
	}

	private static void flush(List<Block> out, StringBuilder paragraph) {
		if (paragraph.length() > 0) {
			add(out, Kind.PARAGRAPH, paragraph.toString());
			paragraph.setLength(0);
		}
	}

	private static void add(List<Block> out, Kind kind, String text) {
		String clean = inline(text);
		if (!clean.isEmpty() && out.size() < MAX_BLOCKS) {
			out.add(new Block(kind, clean));
		}
	}

	/** Emphasis marks, images, links, entities and formatting codes out of one line. */
	static String inline(String text) {
		String s = IMAGE.matcher(text).replaceAll("");
		s = LINK.matcher(s).replaceAll("$1");
		s = s.replace("`", "").replace("**", "").replace("~~", "").replace("§", "");
		s = s.replaceAll("(?<![\\w])__(.+?)__(?![\\w])", "$1").replaceAll("(?<![\\w*])\\*(?!\\s)(.+?)(?<!\\s)\\*(?![\\w*])", "$1");
		s = s.replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
				.replace("&amp;", "&");
		return s.replaceAll("[\\p{Cntrl}&&[^\\n]]", " ").replaceAll(" {2,}", " ").trim();
	}
}
