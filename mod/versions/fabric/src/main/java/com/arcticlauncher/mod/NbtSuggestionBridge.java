package com.arcticlauncher.mod;

import com.arcticlauncher.client.nbt.NbtAutocomplete;
import com.mojang.brigadier.LiteralMessage;
import com.mojang.brigadier.context.StringRange;
import com.mojang.brigadier.suggestion.Suggestion;
import com.mojang.brigadier.suggestion.Suggestions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * NBT Autocomplete in the game's command suggestions: where vanilla has nothing to offer (inside a
 * command's SNBT), its empty suggestions are replaced by the NBT tags with their type as the tooltip.
 */
public final class NbtSuggestionBridge {
	private NbtSuggestionBridge() {}

	/**
	 * The future to use instead of vanilla's (null: leave vanilla's alone). If it is done when returned, ours
	 * are in it; if not, {@code show} runs once they are (to open the list, as vanilla does with its own).
	 */
	public static CompletableFuture<Suggestions> wrap(CompletableFuture<Suggestions> vanilla, String text, int cursor, boolean commandsOnly,
			final Runnable show) {
		if (vanilla == null || vanilla.isDone() && (vanilla.isCompletedExceptionally() || !vanilla.join().isEmpty())) {
			return null;
		}
		final List<NbtAutocomplete.Suggestion> ours = NbtAutocomplete.suggest(text, cursor, commandsOnly);
		if (ours.isEmpty()) {
			return null;
		}
		final boolean[] used = {false};
		CompletableFuture<Suggestions> merged = vanilla.thenApply(s -> {
			// Vanilla's own suggestions (an item's component names, ids) come first: only an empty list is replaced.
			if (s != null && !s.isEmpty()) {
				return s;
			}
			used[0] = true;
			return toSuggestions(ours);
		});
		merged.thenRun(() -> {
			if (used[0]) {
				show.run();
			}
		});
		return merged;
	}

	static Suggestions toSuggestions(List<NbtAutocomplete.Suggestion> list) {
		int start = Integer.MAX_VALUE;
		int end = 0;
		List<Suggestion> out = new ArrayList<Suggestion>(list.size());
		for (NbtAutocomplete.Suggestion s : list) {
			out.add(new Suggestion(StringRange.between(s.start, s.end), s.text, new LiteralMessage(s.label)));
			start = Math.min(start, s.start);
			end = Math.max(end, s.end);
		}
		return new Suggestions(StringRange.between(start, end), out);
	}
}
