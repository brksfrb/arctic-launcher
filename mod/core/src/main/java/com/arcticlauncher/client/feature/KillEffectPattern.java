package com.arcticlauncher.client.feature;

import java.util.Random;

/**
 * Shared particle and lightning geometry for kill effects across all Minecraft versions.
 */
public final class KillEffectPattern {
	public enum ParticleKind {
		SPARK,
		CRIT,
		FIREWORK,
		ENCHANT,
		HEART,
		SNOW,
		FLAME,
		DUST
	}

	/** Target sink implemented by version-specific Fabric and Legacy renderers. */
	public interface Sink {
		void bolt(double x, double y, double z);

		void particle(
				ParticleKind kind, int argb, float size,
				double x, double y, double z,
				double vx, double vy, double vz);
	}

	private static final int DEFAULT_CYAN = 0x5CE1E6;
	private static final int BLOOD_RED = 0xFFC81D25;
	private static final int DARK_BLOOD = 0xFF7A0C12;
	private static final int[] CONFETTI_PALETTE = {0xFFFF595E, 0xFFFFCA3A, 0xFF8AC926, 0xFF1982C4, 0xFF9B5DE5};

	private KillEffectPattern() {}

	/** Emit kill effect {@code kind} (`1..6`) at {@code (x, y, z)} for a target {@code height} blocks tall. */
	public static void emit(
			int kind, int argb, int intensityPercent,
			double x, double y, double z, double height,
			Random rng, Sink sink) {
		if (sink == null || rng == null) {
			return;
		}
		double scale = Math.max(0.5, Math.min(2.0, intensityPercent / 100.0));
		double cy = y + Math.max(0.6, height * 0.55);
		switch (kind) {
			case 1:
				lightning(sink, rng, argb, scale, x, y, cy, z);
				break;
			case 2:
				confetti(sink, rng, argb, scale, x, cy, z);
				break;
			case 3:
				blood(sink, rng, argb, scale, x, cy, z);
				break;
			case 4:
				hearts(sink, argb, scale, x, y, z, height);
				break;
			case 5:
				frost(sink, rng, argb, scale, x, y, z, height);
				break;
			case 6:
				flames(sink, argb, scale, x, y, z, height);
				break;
			default:
				break;
		}
	}

	private static void lightning(Sink sink, Random rng, int argb, double scale, double x, double y, double cy, double z) {
		sink.bolt(x, y, z);
		int count = (int) Math.round(28 * scale);
		for (int i = 0; i < count; i++) {
			double a = rng.nextDouble() * Math.PI * 2.0;
			double speed = (0.12 + rng.nextDouble() * 0.28) * scale;
			sink.particle(i % 2 == 0 ? ParticleKind.SPARK : ParticleKind.CRIT, argb, 1.0f,
					x, cy, z, Math.cos(a) * speed, 0.1 + rng.nextDouble() * 0.35, Math.sin(a) * speed);
			if (i % 3 == 0) {
				sink.particle(ParticleKind.DUST, argb, 1.3f,
						x + jitter(rng, 0.45), cy + jitter(rng, 0.6), z + jitter(rng, 0.45), 0, 0.08, 0);
			}
		}
	}

	private static void confetti(Sink sink, Random rng, int argb, double scale, double x, double cy, double z) {
		int count = (int) Math.round(48 * scale);
		for (int i = 0; i < count; i++) {
			double theta = rng.nextDouble() * Math.PI * 2.0;
			double vy = (0.15 + rng.nextDouble() * 0.45) * scale;
			double hSpeed = (0.08 + rng.nextDouble() * 0.32) * scale;
			sink.particle(i % 4 == 0 ? ParticleKind.FIREWORK : ParticleKind.ENCHANT, argb, 1.0f,
					x, cy, z, Math.cos(theta) * hSpeed, vy, Math.sin(theta) * hSpeed);
			int color = i % (CONFETTI_PALETTE.length + 1) == 0
					? argb
					: CONFETTI_PALETTE[(i - 1) % CONFETTI_PALETTE.length];
			sink.particle(ParticleKind.DUST, color, 1.4f,
					x + jitter(rng, 0.55 * scale), cy + jitter(rng, 0.55 * scale), z + jitter(rng, 0.55 * scale), 0, 0.04, 0);
		}
	}

	private static void blood(Sink sink, Random rng, int argb, double scale, double x, double cy, double z) {
		int color = (argb & 0xFFFFFF) == DEFAULT_CYAN ? BLOOD_RED : argb;
		int count = (int) Math.round(44 * scale);
		for (int i = 0; i < count; i++) {
			double ox = jitter(rng, 0.5 * scale);
			double oy = jitter(rng, 0.55 * scale);
			double oz = jitter(rng, 0.5 * scale);
			sink.particle(ParticleKind.DUST, i % 3 == 0 ? DARK_BLOOD : color, i % 3 == 0 ? 1.25f : 1.55f,
					x + ox, cy + oy, z + oz, ox * 0.35, 0.06 + rng.nextDouble() * 0.14, oz * 0.35);
			if (i % 3 == 0) {
				sink.particle(ParticleKind.CRIT, argb, 1.0f,
						x, cy, z, ox * 0.65, 0.12 + rng.nextDouble() * 0.2, oz * 0.65);
			}
		}
	}

	private static void hearts(Sink sink, int argb, double scale, double x, double y, double z, double height) {
		int count = (int) Math.round(28 * scale);
		for (int i = 0; i < count; i++) {
			double a = (i / (double) count) * Math.PI * 4.0;
			double r = (0.35 + (i / (double) count) * 0.65) * scale;
			double py = y + 0.3 + (i / (double) count) * (height + 0.8);
			double px = x + Math.cos(a) * r;
			double pz = z + Math.sin(a) * r;
			if (i % 2 == 0) {
				sink.particle(ParticleKind.HEART, argb, 1.0f, px, py, pz, 0, 0.05, 0);
			} else {
				sink.particle(ParticleKind.ENCHANT, argb, 1.0f, px, py, pz, 0, 0.12, 0);
				sink.particle(ParticleKind.DUST, argb, 1.2f, px, py, pz, 0, 0.04, 0);
			}
		}
	}

	private static void frost(Sink sink, Random rng, int argb, double scale, double x, double y, double z, double height) {
		int ring = (int) Math.round(36 * scale);
		for (int i = 0; i < ring; i++) {
			double a = (i / (double) ring) * Math.PI * 2.0;
			double speed = 0.24 * scale;
			sink.particle(ParticleKind.SNOW, argb, 1.0f,
					x, y + 0.25, z, Math.cos(a) * speed, 0.08 + rng.nextDouble() * 0.2, Math.sin(a) * speed);
			sink.particle(ParticleKind.DUST, argb, 1.45f,
					x + Math.cos(a) * 0.6 * scale, y + rng.nextDouble() * height, z + Math.sin(a) * 0.6 * scale, 0, 0.03, 0);
		}
	}

	private static void flames(Sink sink, int argb, double scale, double x, double y, double z, double height) {
		int steps = (int) Math.round(42 * scale);
		for (int i = 0; i < steps; i++) {
			double t = i / (double) steps;
			double a = t * Math.PI * 6.0;
			double r = (0.3 + 0.55 * (1.0 - t)) * scale;
			double py = y + 0.15 + t * (height + 0.9);
			double px = x + Math.cos(a) * r;
			double pz = z + Math.sin(a) * r;
			sink.particle(ParticleKind.FLAME, argb, 1.0f, px, py, pz, -Math.sin(a) * 0.04, 0.04, Math.cos(a) * 0.04);
			if (i % 3 == 0) {
				sink.particle(ParticleKind.DUST, argb, 1.3f, px, py, pz, 0, 0.06, 0);
			}
		}
	}

	private static double jitter(Random rng, double span) {
		return (rng.nextDouble() * 2.0 - 1.0) * span;
	}
}
