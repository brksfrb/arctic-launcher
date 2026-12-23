package com.arcticlauncher.client.nbt;

import java.util.List;

/**
 * Tab in the chat line before 1.13 (no suggestion list there): inside a command's NBT, the first press puts
 * in the first matching tag, each press after it the next one, as the game cycles player names. Any other
 * edit starts over. Outside NBT it does nothing, so the game's own Tab completion runs.
 */
public final class NbtTabCompletion {
	/** The new line and cursor. */
	public static final class Result {
		public final String text;
		public final int cursor;

		Result(String text, int cursor) {
			this.text = text;
			this.cursor = cursor;
		}
	}

	/** What the line was before the first press of this cycle. */
	private String original;
	private List<NbtAutocomplete.Suggestion> cycle;
	private int index;
	/** The line and cursor this cycle last produced (a press on anything else starts a new cycle). */
	private String lastText;
	private int lastCursor = -1;

	/** Tab pressed: the completed line, or null to let the game handle the key. */
	public Result tab(String text, int cursor) {
		return tab(text, cursor, null);
	}

	/** For tests: suggestions from {@code source} instead of the client's own switch and version. */
	Result tab(String text, int cursor, Source source) {
		if (cycle != null && text.equals(lastText) && cursor == lastCursor) {
			index = (index + 1) % cycle.size();
		} else {
			List<NbtAutocomplete.Suggestion> found = source != null ? source.suggest(text, cursor) : NbtAutocomplete.suggest(text, cursor, false);
			if (found.isEmpty()) {
				reset();
				return null;
			}
			cycle = found;
			original = text;
			index = 0;
		}
		NbtAutocomplete.Suggestion s = cycle.get(index);
		lastText = s.apply(original);
		lastCursor = s.start + s.text.length();
		return new Result(lastText, lastCursor);
	}

	/** The suggestion the last press put in (for a hint of its type), or null. */
	public NbtAutocomplete.Suggestion current() {
		return cycle == null ? null : cycle.get(index);
	}

	/** How many suggestions the current cycle goes through (0 when none). */
	public int size() {
		return cycle == null ? 0 : cycle.size();
	}

	public void reset() {
		cycle = null;
		original = null;
		lastText = null;
		lastCursor = -1;
		index = 0;
	}

	interface Source {
		List<NbtAutocomplete.Suggestion> suggest(String text, int cursor);
	}
}
