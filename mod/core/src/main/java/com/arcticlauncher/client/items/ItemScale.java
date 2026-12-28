package com.arcticlauncher.client.items;

import com.arcticlauncher.client.config.ClientConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Dropped item scale: scales dropped items globally (0.5x..3.0x) and optionally per-item via
 * comma-separated rules such as {@code netherite=2.5, totem_of_undying=2.0}.
 */
public final class ItemScale {
	public static final float MIN = 0.5f;
	public static final float MAX = 3.0f;

	private static final class Rule {
		final String pattern;
		final float scale;

		Rule(String pattern, float scale) {
			this.pattern = pattern;
			this.scale = scale;
		}
	}

	private static volatile String cachedSpec;
	private static volatile Rule[] cachedRules = new Rule[0];

	private ItemScale() {
	}

	public static float clamp(double value) {
		if (Double.isNaN(value) || Double.isInfinite(value)) {
			return 1.0f;
		}
		return (float) Math.max(MIN, Math.min(MAX, value));
	}

	/** Effective scale for one dropped item ({@code itemId} may be {@code "minecraft:netherite_helmet"} or {@code "netherite_helmet"}). */
	public static float scaleFor(ClientConfig config, String itemId) {
		if (config == null || !config.itemScale) {
			return 1.0f;
		}
		float base = clamp(config.itemScaleFactor);
		String spec = config.itemScaleCustom;
		if (spec == null || spec.isEmpty() || itemId == null || itemId.isEmpty()) {
			return base;
		}
		Rule[] rules = parseRules(spec);
		if (rules.length == 0) {
			return base;
		}
		String id = normalizeId(itemId);
		float partial = -1f;
		for (Rule rule : rules) {
			if (id.equals(rule.pattern)) {
				return rule.scale;
			}
			if (partial < 0f && id.contains(rule.pattern)) {
				partial = rule.scale;
			}
		}
		return partial >= 0f ? partial : base;
	}

	private static String normalizeId(String raw) {
		String s = raw.trim().toLowerCase(Locale.ROOT);
		if (s.startsWith("minecraft:")) {
			s = s.substring("minecraft:".length());
		}
		return s;
	}

	private static Rule[] parseRules(String spec) {
		if (spec.equals(cachedSpec)) {
			return cachedRules;
		}
		List<Rule> list = new ArrayList<>();
		for (String part : spec.split("[,;\n]+")) {
			String trimmed = part.trim();
			if (trimmed.isEmpty()) {
				continue;
			}
			int sep = trimmed.indexOf('=');
			if (sep < 0) {
				sep = trimmed.indexOf(':');
				// Allow "minecraft:diamond=2" without splitting on the namespace colon.
				if (sep >= 0 && trimmed.startsWith("minecraft:")) {
					sep = trimmed.indexOf(':', "minecraft:".length());
				}
			}
			if (sep <= 0 || sep >= trimmed.length() - 1) {
				continue;
			}
			String pattern = normalizeId(trimmed.substring(0, sep));
			if (pattern.isEmpty()) {
				continue;
			}
			String valStr = trimmed.substring(sep + 1).trim();
			if (valStr.endsWith("x") || valStr.endsWith("X")) {
				valStr = valStr.substring(0, valStr.length() - 1).trim();
			}
			valStr = valStr.replace(',', '.');
			try {
				double parsed = Double.parseDouble(valStr);
				list.add(new Rule(pattern, clamp(parsed)));
			} catch (NumberFormatException ignored) {
			}
		}
		Rule[] arr = list.toArray(new Rule[0]);
		cachedSpec = spec;
		cachedRules = arr;
		return arr;
	}
}
