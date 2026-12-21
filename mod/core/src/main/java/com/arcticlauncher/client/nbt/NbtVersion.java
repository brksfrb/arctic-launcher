package com.arcticlauncher.client.nbt;

/** Minecraft versions as numbers ("1.20.5" → {1, 20, 5}, "26.1-snapshot-3" → {26, 1}). */
final class NbtVersion {
	/** Unknown versions count as the newest. */
	static final int[] NEWEST = {Integer.MAX_VALUE};

	private NbtVersion() {}

	static int[] parse(String v) {
		if (v == null) {
			return NEWEST;
		}
		int end = 0;
		while (end < v.length() && (Character.isDigit(v.charAt(end)) || v.charAt(end) == '.')) {
			end++;
		}
		String[] parts = v.substring(0, end).split("\\.");
		int n = 0;
		int[] out = new int[parts.length];
		for (String p : parts) {
			if (p.isEmpty()) {
				break;
			}
			try {
				out[n++] = Integer.parseInt(p);
			} catch (NumberFormatException e) {
				break;
			}
		}
		if (n == 0) {
			return NEWEST;
		}
		int[] trimmed = new int[n];
		System.arraycopy(out, 0, trimmed, 0, n);
		return trimmed;
	}

	static int compare(int[] a, int[] b) {
		for (int i = 0; i < Math.max(a.length, b.length); i++) {
			int x = i < a.length ? a[i] : 0;
			int y = i < b.length ? b[i] : 0;
			if (x != y) {
				return x < y ? -1 : 1;
			}
		}
		return 0;
	}

	static boolean atLeast(int[] version, String than) {
		return compare(version, parse(than)) >= 0;
	}
}
