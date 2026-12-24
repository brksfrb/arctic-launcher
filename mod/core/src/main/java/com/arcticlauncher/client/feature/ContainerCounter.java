package com.arcticlauncher.client.feature;

import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Style;

/**
 * Chest Counter: summarizes total item counts inside the currently open container
 * (chest, barrel, shulker box, hopper, ender chest, etc.) in an Arctic-styled side panel.
 */
public final class ContainerCounter {
	private static final int MAX_ROWS = 10;
	private static final int ROW_H = 18;
	private static final int PAD = 6;
	private static final int HEADER_H = 14;
	private static final int GAP = 6;

	private ContainerCounter() {}

	public static final class Entry {
		public final String key;
		public final Object icon;
		public final int total;
		public final int maxStack;

		public Entry(String key, Object icon, int total, int maxStack) {
			this.key = key;
			this.icon = icon;
			this.total = total;
			this.maxStack = Math.max(1, maxStack);
		}
	}

	public static final class Summary {
		public final List<Entry> entries;
		public final int totalItems;
		public final int filledSlots;
		public final int totalSlots;

		public Summary(List<Entry> entries, int totalItems, int filledSlots, int totalSlots) {
			this.entries = entries;
			this.totalItems = totalItems;
			this.filledSlots = filledSlots;
			this.totalSlots = totalSlots;
		}
	}

	/** Builder for aggregating container slots by item key. */
	public static final class Collector {
		private static final class Acc {
			final String key;
			final Object icon;
			final int maxStack;
			int total;

			Acc(String key, Object icon, int maxStack) {
				this.key = key;
				this.icon = icon;
				this.maxStack = Math.max(1, maxStack);
			}
		}

		private final Map<String, Acc> byKey = new LinkedHashMap<>();
		private int totalItems;
		private int filledSlots;
		private int totalSlots;

		public void slot(String key, Object icon, int count, int maxStack) {
			totalSlots++;
			if (key == null || count <= 0) {
				return;
			}
			filledSlots++;
			totalItems += count;
			Acc acc = byKey.get(key);
			if (acc == null) {
				acc = new Acc(key, icon, maxStack);
				byKey.put(key, acc);
			}
			acc.total += count;
		}

		public Summary build() {
			List<Entry> list = new ArrayList<>(byKey.size());
			for (Acc a : byKey.values()) {
				list.add(new Entry(a.key, a.icon, a.total, a.maxStack));
			}
			Collections.sort(list, Comparator
					.comparingInt((Entry e) -> e.total).reversed()
					.thenComparing(e -> e.key));
			return new Summary(list, totalItems, filledSlots, totalSlots);
		}
	}

	/** Format a count as plain grouped digits (e.g. {@code 3,456}) or stacks (e.g. {@code 54s}, {@code 54s+12}). */
	public static String formatCount(int total, int maxStack, boolean stacks) {
		if (stacks && maxStack > 1 && total >= maxStack) {
			int full = total / maxStack;
			int rem = total % maxStack;
			return rem == 0 ? full + "s" : full + "s+" + rem; // i18n-ignore
		}
		return NumberFormat.getIntegerInstance(Locale.US).format(total);
	}

	public static void draw(Gfx g, int anchorRightX, int anchorLeftX, int topY, Summary summary, boolean stacks) {
		if (g == null || summary == null || summary.entries.isEmpty()) {
			return;
		}
		Style s = ArcticClient.style();
		int panelBg = s != null ? s.panel : 0xD80D1520;
		int border = s != null ? s.border : 0x667DD3FC;
		int accent = s != null ? s.accent : 0xFF7DD3FC;
		int text = s != null ? s.text : 0xFFEAF2FA;
		int muted = s != null ? s.muted : 0xFF94A3B8;
		int radius = 6;

		int shown = Math.min(MAX_ROWS, summary.entries.size());
		int overflow = summary.entries.size() - shown;

		String header = summary.filledSlots + "/" + summary.totalSlots + " · " // i18n-ignore
				+ NumberFormat.getIntegerInstance(Locale.US).format(summary.totalItems);
		String[] labels = new String[shown];
		int maxRowW = g.textWidth(header);
		for (int i = 0; i < shown; i++) {
			Entry e = summary.entries.get(i);
			labels[i] = formatCount(e.total, e.maxStack, stacks);
			int rw = 20 + g.textWidth(labels[i]);
			if (rw > maxRowW) {
				maxRowW = rw;
			}
		}
		String moreText = overflow > 0 ? Lang.t("mods.chest_counter_more", overflow) : null;
		if (moreText != null) {
			maxRowW = Math.max(maxRowW, g.textWidth(moreText));
		}

		int w = Math.max(76, maxRowW + PAD * 2);
		int h = PAD + HEADER_H + shown * ROW_H + (moreText != null ? 12 : 0) + PAD;

		int x = anchorRightX + GAP;
		if (x + w > g.width() - 4) {
			x = anchorLeftX - w - GAP;
		}
		x = Math.max(4, Math.min(g.width() - w - 4, x));
		int y = Math.max(4, Math.min(g.height() - h - 4, topY));

		g.newLayer();
		Draw.round(g, x, y, x + w, y + h, radius, panelBg);
		Draw.outline(g, x, y, x + w, y + h, radius, border);

		// Header: filled/total slots · total item count
		g.text(header, x + PAD, y + PAD + 1, accent, false);
		g.fill(x + PAD, y + PAD + HEADER_H - 3, x + w - PAD, y + PAD + HEADER_H - 2, border);

		int ry = y + PAD + HEADER_H;
		for (int i = 0; i < shown; i++) {
			Entry e = summary.entries.get(i);
			if (e.icon != null) {
				g.itemIcon(e.icon, x + PAD, ry + 1);
			}
			String count = labels[i];
			int tx = x + w - PAD - g.textWidth(count);
			g.text(count, Math.max(x + PAD + 20, tx), ry + 5, text, true);
			ry += ROW_H;
		}
		if (moreText != null) {
			g.text(moreText, x + PAD, ry + 2, muted, false);
		}
	}
}
