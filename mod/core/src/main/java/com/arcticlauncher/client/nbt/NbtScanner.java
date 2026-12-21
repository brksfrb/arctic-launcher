package com.arcticlauncher.client.nbt;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads a command line once, left to right: its words, and every bracket it opens (an SNBT compound or
 * list, an entity selector's options, an item's components or a block's states). Quotes and escapes are
 * followed so a brace inside a string is text. Where the cursor is, it notes what is being typed there.
 * Malformed input (unclosed or stray brackets) is read leniently; nothing here throws.
 */
final class NbtScanner {
	/** An SNBT compound {@code {key:value}}. */
	static final int COMPOUND = 0;
	/** An SNBT list {@code [a,b]}. */
	static final int LIST = 1;
	/** An SNBT typed array {@code [I;1,2]}: no completion inside. */
	static final int ARRAY = 2;
	/** An entity selector's options {@code @e[type=zombie,nbt={...}]}. */
	static final int SELECTOR = 3;
	/** An item's components or a block's states {@code stone[a=b]}. */
	static final int IDLIST = 4;
	/** Anything else in brackets ({@code scores={...}}): skipped. */
	static final int OPAQUE = 5;

	static final int KEY_START = 0;
	static final int KEY = 1;
	static final int KEY_QUOTED = 2;
	static final int KEY_END = 3;
	static final int VALUE_START = 4;
	static final int VALUE = 5;
	static final int VALUE_QUOTED = 6;
	static final int VALUE_END = 7;

	static final class Frame {
		final int kind;
		final Frame parent;
		/** The key in the parent this is the value of (null for a list element or a top-level bracket). */
		final String key;
		/** For a top-level bracket: the word it opened in and that word's text before it ({@code diamond_sword}). */
		final int word;
		final String head;
		/** Keys and their values: a String (unquoted), a Map for a closed compound, or null. */
		final Map<String, Object> entries = new LinkedHashMap<String, Object>();
		/** Where each key starts, to tell the key being edited from keys already there. */
		final Map<String, Integer> keyStarts = new LinkedHashMap<String, Integer>();
		int state;
		String currentKey;
		int tokenStart = -1;
		final StringBuilder token = new StringBuilder();
		char quote;
		boolean escape;
		/** OPAQUE: brackets open inside it. */
		int depth;
		/** The text the selector's value started with (nbt=!{...}). */
		boolean negated;

		Frame(int kind, Frame parent, String key, int word, String head) {
			this.kind = kind;
			this.parent = parent;
			this.key = key;
			this.word = word;
			this.head = head;
			this.state = kind == COMPOUND || kind == SELECTOR || kind == IDLIST ? KEY_START : VALUE_START;
		}

		boolean keyed() {
			return kind == COMPOUND || kind == SELECTOR || kind == IDLIST;
		}

		char separator() {
			return kind == COMPOUND ? ':' : '=';
		}

		char close() {
			return kind == COMPOUND ? '}' : ']';
		}
	}

	/** What the cursor is in. */
	static final class Context {
		/** Innermost last. Empty when the cursor isn't inside any bracket. */
		final List<Frame> stack;
		final int state;
		/** Where the key or value being typed starts (its quote included), or -1. */
		final int tokenStart;
		/** What is typed of it before the cursor (without its quote). */
		final String typed;
		final String currentKey;
		final boolean quoted;

		Context(List<Frame> stack, int state, int tokenStart, String typed, String currentKey, boolean quoted) {
			this.stack = stack;
			this.state = state;
			this.tokenStart = tokenStart;
			this.typed = typed;
			this.currentKey = currentKey;
			this.quoted = quoted;
		}

		Frame top() {
			return stack.isEmpty() ? null : stack.get(stack.size() - 1);
		}
	}

	final String text;
	final int base;
	final int cursor;
	/** Top-level words (outside brackets), whole. */
	final List<String> words = new ArrayList<String>();
	/** Every top-level bracket, in order (an entity selector's options are read from its frame). */
	final List<Frame> tops = new ArrayList<Frame>();
	private final List<Frame> stack = new ArrayList<Frame>();
	private final StringBuilder word = new StringBuilder();
	/** The word's text before its first bracket. */
	private String wordHead;
	private Context context;

	private NbtScanner(String text, int base, int cursor) {
		this.text = text;
		this.base = base;
		this.cursor = cursor;
	}

	/** Reads {@code text} from {@code base} (after the slash) and notes the context at {@code cursor}. */
	static NbtScanner scan(String text, int base, int cursor) {
		NbtScanner s = new NbtScanner(text, base, cursor);
		s.run();
		return s;
	}

	Context context() {
		return context;
	}

	private void run() {
		boolean topQuote = false;
		char topQuoteChar = 0;
		boolean topEscape = false;
		for (int i = base; i <= text.length(); i++) {
			if (i == cursor) {
				snapshot();
			}
			if (i == text.length()) {
				break;
			}
			char c = text.charAt(i);
			if (!stack.isEmpty()) {
				step(c, i);
				if (stack.isEmpty()) {
					word.append(c);
				}
				continue;
			}
			// Top level: words, and brackets that open a frame.
			if (topQuote) {
				word.append(c);
				if (topEscape) {
					topEscape = false;
				} else if (c == '\\') {
					topEscape = true;
				} else if (c == topQuoteChar) {
					topQuote = false;
				}
				continue;
			}
			if (c == ' ') {
				endWord();
				continue;
			}
			if ((c == '"' || c == '\'') && word.length() == 0) {
				topQuote = true;
				topQuoteChar = c;
				word.append(c);
				continue;
			}
			if (c == '{' || c == '[') {
				if (wordHead == null) {
					wordHead = word.toString();
				}
				int kind = c == '{' ? COMPOUND : wordHead.startsWith("@") ? SELECTOR : IDLIST;
				Frame top = new Frame(kind, null, null, words.size(), wordHead);
				tops.add(top);
				stack.add(top);
				word.append(c);
				continue;
			}
			word.append(c);
		}
		if (context == null) {
			snapshot();
		}
		endWord();
	}

	private void endWord() {
		if (word.length() > 0 || wordHead != null) {
			words.add(word.toString());
		}
		word.setLength(0);
		wordHead = null;
	}

	private void snapshot() {
		Frame top = stack.isEmpty() ? null : stack.get(stack.size() - 1);
		if (top == null) {
			context = new Context(new ArrayList<Frame>(), -1, -1, "", null, false);
			return;
		}
		boolean inToken = top.state == KEY || top.state == KEY_QUOTED || top.state == VALUE || top.state == VALUE_QUOTED;
		context = new Context(new ArrayList<Frame>(stack), top.state, inToken ? top.tokenStart : -1, inToken ? top.token.toString() : "",
				top.currentKey, top.state == KEY_QUOTED || top.state == VALUE_QUOTED);
	}

	private void step(char c, int i) {
		Frame f = stack.get(stack.size() - 1);
		if (f.kind == OPAQUE) {
			opaque(f, c);
			return;
		}
		switch (f.state) {
			case KEY_START:
				if (Character.isWhitespace(c) || c == ',') {
					return;
				}
				if (closes(c)) {
					return;
				}
				if (c == '"' || c == '\'') {
					begin(f, i, KEY_QUOTED);
					f.quote = c;
					return;
				}
				begin(f, i, KEY);
				f.token.append(c);
				return;
			case KEY:
				if (c == f.separator()) {
					endKey(f);
					f.state = VALUE_START;
				} else if (Character.isWhitespace(c)) {
					endKey(f);
					f.state = KEY_END;
				} else if (c == ',') {
					endKey(f);
					f.entries.put(f.currentKey, null);
					f.state = KEY_START;
				} else if (!closes(c)) {
					f.token.append(c);
				}
				return;
			case KEY_QUOTED:
				if (quoted(f, c)) {
					endKey(f);
					f.state = KEY_END;
				}
				return;
			case KEY_END:
				if (c == f.separator()) {
					f.state = VALUE_START;
				} else if (c == ',') {
					f.state = KEY_START;
				} else if (!Character.isWhitespace(c)) {
					closes(c);
				}
				return;
			case VALUE_START:
				valueStart(f, c, i);
				return;
			case VALUE:
				if (c == ',') {
					endValue(f, f.token.toString());
					f.state = f.keyed() ? KEY_START : VALUE_START;
				} else if (Character.isWhitespace(c)) {
					endValue(f, f.token.toString());
					f.state = VALUE_END;
				} else if (c == ':' && f.kind == LIST && isDigits(f.token)) {
					// 1.8-1.11 lists may number their items ([0:"a",1:"b"]).
					f.token.setLength(0);
					f.state = VALUE_START;
				} else if (c == ';' && f.kind == LIST && f.token.length() == 1 && "BIL".indexOf(f.token.charAt(0)) >= 0) { // i18n-ignore (array type letters)
					stack.set(stack.size() - 1, retype(f, ARRAY));
				} else if (c == '{' || c == '[') {
					// A value glued to a bracket (an item id in a list of components, malformed SNBT): open it.
					endValue(f, f.token.toString());
					open(f, c, i);
				} else if (!closesAfter(f, c, f.token.toString())) {
					f.token.append(c);
				}
				return;
			case VALUE_QUOTED:
				if (quoted(f, c)) {
					endValue(f, f.token.toString());
					f.state = VALUE_END;
				}
				return;
			case VALUE_END:
			default:
				if (c == ',') {
					f.state = f.keyed() ? KEY_START : VALUE_START;
				} else if (!Character.isWhitespace(c)) {
					closes(c);
				}
		}
	}

	private void valueStart(Frame f, char c, int i) {
		if (Character.isWhitespace(c)) {
			return;
		}
		if (c == ',') {
			if (f.keyed()) {
				f.entries.put(f.currentKey, null);
				f.state = KEY_START;
			}
			return;
		}
		if (c == '!' && f.kind == SELECTOR) {
			f.negated = true;
			return;
		}
		if (c == '{' || c == '[') {
			open(f, c, i);
			return;
		}
		if (closes(c)) {
			return;
		}
		if (c == '"' || c == '\'') {
			begin(f, i, VALUE_QUOTED);
			f.quote = c;
			return;
		}
		begin(f, i, VALUE);
		f.token.append(c);
	}

	/** A bracket as a value: a child frame. */
	private void open(Frame f, char c, int i) {
		String key = f.keyed() ? f.currentKey : null;
		int kind;
		if (f.kind == SELECTOR) {
			kind = c == '{' && "nbt".equals(key) ? COMPOUND : OPAQUE;
		} else {
			kind = c == '{' ? COMPOUND : LIST;
		}
		f.state = VALUE_END;
		Frame child = new Frame(kind, f, key, f.word, null);
		if (f.negated && kind == COMPOUND) {
			child.negated = true;
		}
		f.negated = false;
		if (key != null) {
			f.entries.put(key, child.entries);
		}
		stack.add(child);
	}

	private void begin(Frame f, int i, int state) {
		f.state = state;
		f.tokenStart = i;
		f.token.setLength(0);
		f.escape = false;
	}

	/** One character of a quoted key or value; true when it closed the quote. */
	private static boolean quoted(Frame f, char c) {
		if (f.escape) {
			f.escape = false;
			f.token.append(c);
			return false;
		}
		if (c == '\\') {
			f.escape = true;
			return false;
		}
		if (c == f.quote) {
			return true;
		}
		f.token.append(c);
		return false;
	}

	private void endKey(Frame f) {
		f.currentKey = f.token.toString();
		f.keyStarts.put(f.currentKey, f.tokenStart);
		if (!f.entries.containsKey(f.currentKey)) {
			f.entries.put(f.currentKey, null);
		}
	}

	private void endValue(Frame f, String value) {
		if (f.keyed() && f.currentKey != null) {
			f.entries.put(f.currentKey, f.negated ? "!" + value : value);
		}
		f.negated = false;
	}

	/** A closing bracket ends the frame it matches (and any unclosed ones inside it); others are ignored. */
	private boolean closes(char c) {
		if (c != '}' && c != ']') {
			return false;
		}
		for (int k = stack.size() - 1; k >= 0; k--) {
			Frame f = stack.get(k);
			if (f.kind != OPAQUE && f.close() == c) {
				while (stack.size() > k) {
					stack.remove(stack.size() - 1);
				}
				return true;
			}
		}
		return true;
	}

	/** A closing bracket right after an unquoted value: the value ends, then the bracket closes. */
	private boolean closesAfter(Frame f, char c, String value) {
		if (c != '}' && c != ']') {
			return false;
		}
		endValue(f, value);
		f.state = VALUE_END;
		closes(c);
		return true;
	}

	private void opaque(Frame f, char c) {
		if (f.escape) {
			f.escape = false;
			return;
		}
		if (f.state == VALUE_QUOTED) {
			if (c == '\\') {
				f.escape = true;
			} else if (c == f.token.charAt(0)) {
				f.state = VALUE_START;
			}
			return;
		}
		if (c == '"' || c == '\'') {
			f.state = VALUE_QUOTED;
			f.token.setLength(0);
			f.token.append(c);
		} else if (c == '{' || c == '[') {
			f.depth++;
		} else if (c == '}' || c == ']') {
			if (f.depth == 0) {
				stack.remove(stack.size() - 1);
			} else {
				f.depth--;
			}
		}
	}

	private static Frame retype(Frame f, int kind) {
		Frame g = new Frame(kind, f.parent, f.key, f.word, f.head);
		g.state = VALUE_START;
		return g;
	}

	private static boolean isDigits(CharSequence s) {
		if (s.length() == 0) {
			return false;
		}
		for (int i = 0; i < s.length(); i++) {
			if (!Character.isDigit(s.charAt(i))) {
				return false;
			}
		}
		return true;
	}
}
