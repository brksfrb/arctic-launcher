package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

/** Shared note names and nearby block search. Only remember positions: tuning a block or
 * replacing its support should change the text immediately, even between scans. */
public final class NoteBlocks {
	/** World units per font pixel. */
	public static final float LABEL_SCALE = 0.012f;

	private static final String[] NAMES = {"F#", "G", "G#", "A", "A#", "B", "C", "C#", "D", "D#", "E", "F"}; // i18n-ignore: scientific pitch notation
	private static final String[] NOTES = new String[25];
	private static final int RADIUS = 8;
	private static final long REFRESH_NS = 250_000_000L;

	static {
		for (int i = 0; i < NOTES.length; i++) {
			NOTES[i] = NAMES[i % 12] + (3 + (i + 6) / 12) + "  (" + i + ")";
		}
	}

	private NoteBlocks() {}

	public static String note(int pitch) {
		return pitch < 0 || pitch >= NOTES.length ? "?" : NOTES[pitch];
	}

	/** The four material overrides, and the five specific blocks added in 1.12. */
	public enum Support { OTHER, WOOD, STONE, SAND, GLASS, CLAY, GOLD, WOOL, PACKED_ICE, BONE }

	public static String legacyInstrument(Support support, boolean extended) {
		switch (support) {
			case WOOD: return "bass";
			case STONE: return "basedrum";
			case SAND: return "snare";
			case GLASS: return "hat";
			case CLAY: return extended ? "flute" : "harp";
			case GOLD: return extended ? "bell" : "harp";
			case WOOL: return extended ? "guitar" : "harp";
			case PACKED_ICE: return extended ? "chime" : "harp";
			case BONE: return extended ? "xylophone" : "harp";
			default: return "harp";
		}
	}

	/** Reuse the translated readouts while rendering, including in dense redstone builds. */
	private static final java.util.Map<String, String[]> LABELS = new java.util.HashMap<>();
	private static String language;

	public static String label(int pitch, String id) {
		if (!Lang.code().equals(language)) {
			language = Lang.code();
			LABELS.clear();
		}
		String[] labels = LABELS.computeIfAbsent(id, key -> new String[26]);
		int index = pitch >= 0 && pitch < NOTES.length ? pitch : NOTES.length;
		if (labels[index] == null) {
			String key = "mods.instrument_" + id;
			String name = Lang.t(key);
			labels[index] = note(pitch) + "  ·  " + (name.equals(key) ? id.replace('_', ' ') : name);
		}
		return labels[index];
	}

	public static boolean visible() {
		return ArcticClient.config() != null && ArcticClient.config().noteBlockDisplay
				&& !ArcticClient.platform().hudHidden() && !com.arcticlauncher.client.replay.Replays.watching();
	}

	/** Each adapter probes with a reusable mutable position and returns a stable position only on a hit. */
	public abstract static class Nearby<W, P> {
		private final List<P> blocks = new ArrayList<>();
		private WeakReference<W> lastWorld = new WeakReference<>(null);
		private long lastScan;

		protected abstract P find(W world, int x, int y, int z);

		public List<P> get(W world, double x, double y, double z) {
			long now = System.nanoTime();
			if (lastWorld.get() == world && now - lastScan < REFRESH_NS) {
				return blocks;
			}
			lastWorld = new WeakReference<>(world);
			lastScan = now;
			blocks.clear();
			int cx = (int) Math.floor(x), cy = (int) Math.floor(y), cz = (int) Math.floor(z);
			for (int dx = -RADIUS; dx <= RADIUS; dx++) {
				for (int dz = -RADIUS; dz <= RADIUS; dz++) {
					for (int dy = -RADIUS; dy <= RADIUS; dy++) {
						if (dx * dx + dy * dy + dz * dz > RADIUS * RADIUS) continue;
						P pos = find(world, cx + dx, cy + dy, cz + dz);
						if (pos != null) blocks.add(pos);
					}
				}
			}
			return blocks;
		}
	}
}
