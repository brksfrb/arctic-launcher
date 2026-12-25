package com.arcticlauncher.client.loading;

/** Small deterministic noise, so the scene is the same every time. */
final class Noise {
	private Noise() {}

	static float hash(int n) {
		n = n * 0x27d4eb2d ^ n >>> 15;
		n *= 0x85ebca6b;
		n ^= n >>> 13;
		n *= 0xc2b2ae35;
		n ^= n >>> 16;
		return (n & 0xFFFFFF) / (float) 0x1000000;
	}

	/** Smooth 1D value noise, 0 to 1. */
	static float at(float x, int seed) {
		int i = (int) Math.floor(x);
		float f = x - i;
		f = f * f * (3f - 2f * f);
		float a = hash(i + seed * 7919), b = hash(i + 1 + seed * 7919);
		return a + (b - a) * f;
	}

	/** Smooth 2D value noise, 0 to 1. */
	static float at(float x, float y, int seed) {
		int j = (int) Math.floor(y);
		float f = y - j;
		f = f * f * (3f - 2f * f);
		float a = at(x, seed + j * 131), b = at(x, seed + (j + 1) * 131);
		return a + (b - a) * f;
	}

	static float smooth(float from, float to, float x) {
		float t = Math.max(0f, Math.min(1f, (x - from) / (to - from)));
		return t * t * (3f - 2f * t);
	}
}
