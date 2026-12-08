package com.arcticlauncher.legacy;

import java.util.Random;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.particle.ParticleType;
import net.minecraft.entity.LightningBoltEntity;

/** Spawns customizable client-side kill particles and lightning bolts on Legacy 1.8.9-1.12.2. */
final class LegacyKillEffectRenderer {
	private static final Random RNG = new Random();
	private static int nextBoltId = -2_100_000;

	private LegacyKillEffectRenderer() {}

	static void spawn(int kind, int argb, int intensityPercent, double x, double y, double z, double height) {
		MinecraftClient mc = MinecraftClient.getInstance();
		if (mc.world == null) {
			return;
		}
		double scale = Math.max(0.5, Math.min(2.0, intensityPercent / 100.0));
		double cy = y + Math.max(0.6, height * 0.55);
		switch (kind) {
			case 1:
				lightning(mc, argb, scale, x, y, cy, z);
				break;
			case 2:
				confetti(mc, argb, scale, x, cy, z);
				break;
			case 3:
				blood(mc, argb, scale, x, cy, z);
				break;
			case 4:
				hearts(mc, argb, scale, x, y, z, height);
				break;
			case 5:
				frost(mc, argb, scale, x, y, z, height);
				break;
			case 6:
				flames(mc, argb, scale, x, y, z, height);
				break;
			default:
				break;
		}
	}

	private static void lightning(MinecraftClient mc, int argb, double scale, double x, double y, double cy, double z) {
		//#if MC >= 1.9
		LightningBoltEntity bolt = new LightningBoltEntity(mc.world, x, y, z, true);
		//#else
		LightningBoltEntity bolt = new LightningBoltEntity(mc.world, x, y, z);
		//#endif
		mc.world.addEntity(nextBoltId--, bolt);
		int count = (int) Math.round(28 * scale);
		for (int i = 0; i < count; i++) {
			double a = RNG.nextDouble() * Math.PI * 2.0;
			double speed = (0.12 + RNG.nextDouble() * 0.28) * scale;
			mc.world.addParticle(i % 2 == 0 ? ParticleType.FIREWORK_SPARK : ParticleType.CRIT,
					x, cy, z, Math.cos(a) * speed, 0.1 + RNG.nextDouble() * 0.35, Math.sin(a) * speed);
			if (i % 3 == 0) {
				dust(mc, argb, x + jitter(0.45), cy + jitter(0.6), z + jitter(0.45));
			}
		}
	}

	private static void confetti(MinecraftClient mc, int argb, double scale, double x, double cy, double z) {
		int count = (int) Math.round(48 * scale);
		int[] palette = {argb, 0xFFFF595E, 0xFFFFCA3A, 0xFF8AC926, 0xFF1982C4, 0xFF9B5DE5};
		for (int i = 0; i < count; i++) {
			double theta = RNG.nextDouble() * Math.PI * 2.0;
			double vy = (0.15 + RNG.nextDouble() * 0.45) * scale;
			double hSpeed = (0.08 + RNG.nextDouble() * 0.32) * scale;
			mc.world.addParticle(i % 4 == 0 ? ParticleType.FIREWORK_SPARK : ParticleType.CRIT_MAGIC,
					x, cy, z, Math.cos(theta) * hSpeed, vy, Math.sin(theta) * hSpeed);
			dust(mc, palette[i % palette.length], x + jitter(0.55 * scale), cy + jitter(0.55 * scale), z + jitter(0.55 * scale));
		}
	}

	private static void blood(MinecraftClient mc, int argb, double scale, double x, double cy, double z) {
		int color = (argb & 0xFFFFFF) == 0x5CE1E6 ? 0xFFC81D25 : argb;
		int count = (int) Math.round(44 * scale);
		for (int i = 0; i < count; i++) {
			double ox = jitter(0.5 * scale);
			double oy = jitter(0.55 * scale);
			double oz = jitter(0.5 * scale);
			dust(mc, i % 3 == 0 ? 0xFF7A0C12 : color, x + ox, cy + oy, z + oz);
			if (i % 3 == 0) {
				mc.world.addParticle(ParticleType.CRIT, x, cy, z, ox * 0.65, 0.12 + RNG.nextDouble() * 0.2, oz * 0.65);
			}
		}
	}

	private static void hearts(MinecraftClient mc, int argb, double scale, double x, double y, double z, double height) {
		int count = (int) Math.round(28 * scale);
		for (int i = 0; i < count; i++) {
			double a = (i / (double) count) * Math.PI * 4.0;
			double r = (0.35 + (i / (double) count) * 0.65) * scale;
			double py = y + 0.3 + (i / (double) count) * (height + 0.8);
			double px = x + Math.cos(a) * r;
			double pz = z + Math.sin(a) * r;
			if (i % 2 == 0) {
				mc.world.addParticle(ParticleType.HEART, px, py, pz, 0, 0.05, 0);
			} else {
				mc.world.addParticle(ParticleType.ENCHANTMENT_TABLE, px, py, pz, 0, 0.12, 0);
				dust(mc, argb, px, py, pz);
			}
		}
	}

	private static void frost(MinecraftClient mc, int argb, double scale, double x, double y, double z, double height) {
		int ring = (int) Math.round(36 * scale);
		for (int i = 0; i < ring; i++) {
			double a = (i / (double) ring) * Math.PI * 2.0;
			double speed = 0.24 * scale;
			mc.world.addParticle(ParticleType.SNOW_SHOVEL, x, y + 0.25, z,
					Math.cos(a) * speed, 0.08 + RNG.nextDouble() * 0.2, Math.sin(a) * speed);
			dust(mc, argb, x + Math.cos(a) * 0.6 * scale, y + RNG.nextDouble() * height, z + Math.sin(a) * 0.6 * scale);
		}
	}

	private static void flames(MinecraftClient mc, int argb, double scale, double x, double y, double z, double height) {
		int steps = (int) Math.round(42 * scale);
		for (int i = 0; i < steps; i++) {
			double t = i / (double) steps;
			double a = t * Math.PI * 6.0;
			double r = (0.3 + 0.55 * (1.0 - t)) * scale;
			double py = y + 0.15 + t * (height + 0.9);
			double px = x + Math.cos(a) * r;
			double pz = z + Math.sin(a) * r;
			mc.world.addParticle(ParticleType.FIRE, px, py, pz, -Math.sin(a) * 0.04, 0.04, Math.cos(a) * 0.04);
			if (i % 3 == 0) {
				dust(mc, argb, px, py, pz);
			}
		}
	}

	private static void dust(MinecraftClient mc, int argb, double x, double y, double z) {
		// Legacy REDSTONE uses velocities as RGB; r=0 defaults to 1.0 red inside vanilla if not nudged.
		double r = Math.max(0.004, ((argb >>> 16) & 0xFF) / 255.0);
		double g = ((argb >>> 8) & 0xFF) / 255.0;
		double b = (argb & 0xFF) / 255.0;
		mc.world.addParticle(ParticleType.REDSTONE, x, y, z, r, g, b);
	}

	private static double jitter(double span) {
		return (RNG.nextDouble() * 2.0 - 1.0) * span;
	}
}
