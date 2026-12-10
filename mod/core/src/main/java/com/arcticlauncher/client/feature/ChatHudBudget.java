package com.arcticlauncher.client.feature;

import java.util.List;
import java.util.function.Supplier;

/** A conservative character budget for the message list and its wrapped display lines. */
public final class ChatHudBudget {
	private static final int CHARS = 8 * 1024 * 1024;
	private static final int MIN_COST = 128;
	private int largest = MIN_COST;

	/** Use the largest retained component as an upper bound on the cost of each entry. */
	public boolean record(String plain, Supplier<String> component) {
		int chars = plain.length();
		if (chars <= ChatLog.MAX_LINE) chars = Math.max(chars, component.get().length());
		boolean oversized = chars > ChatLog.MAX_LINE;
		// If we drop the original component, the HUD only retains its capped plain-text replacement.
		if (oversized) chars = Math.min(plain.length(), ChatLog.MAX_LINE);
		largest = Math.max(largest, MIN_COST + chars);
		return oversized;
	}

	public int limit() {
		return CHARS / largest;
	}

	public void trim(List<?> messages, List<?> wrapped) {
		int limit = limit();
		if (messages.size() > limit) messages.subList(limit, messages.size()).clear();
		if (wrapped.size() > limit) wrapped.subList(limit, wrapped.size()).clear();
	}

	public void clear() {
		largest = MIN_COST;
	}
}
