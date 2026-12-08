package com.arcticlauncher.mod;

import java.util.Random;
import net.minecraft.client.Minecraft;
//#if MC >= 1.14
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
//#endif

/** Spawns customizable client-side kill particles and lightning bolts across Fabric versions. */
final class KillEffectRenderer {
	private static final Random RNG = new Random();
	//#if MC >= 1.16 && MC < 1.20.2
	private static int nextBoltId = -2_100_000;
	//#endif

	private KillEffectRenderer() {}

	static void spawn(int kind, int argb, int intensityPercent, double x, double y, double z, double height) {
		//#if MC >= 1.14
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null) {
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
		//#endif
	}

	//#if MC >= 1.14
	private static void lightning(Minecraft mc, int argb, double scale, double x, double y, double cy, double z) {
		//#if MC >= 26.2
		net.minecraft.world.entity.LightningBolt bolt =
				net.minecraft.world.entity.EntityTypes.LIGHTNING_BOLT.create(mc.level, net.minecraft.world.entity.EntitySpawnReason.COMMAND);
		//#elif MC >= 1.21.2
		net.minecraft.world.entity.LightningBolt bolt =
				net.minecraft.world.entity.EntityType.LIGHTNING_BOLT.create(mc.level, net.minecraft.world.entity.EntitySpawnReason.COMMAND);
		//#elif MC >= 1.16
		net.minecraft.world.entity.LightningBolt bolt =
				net.minecraft.world.entity.EntityType.LIGHTNING_BOLT.create(mc.level);
		//#else
		net.minecraft.world.entity.global.LightningBolt bolt =
				new net.minecraft.world.entity.global.LightningBolt(mc.level, x, y, z, true);
		mc.level.addLightning(bolt);
		//#endif
		//#if MC >= 1.16
		if (bolt != null) {
			bolt.setVisualOnly(true);
			//#if MC >= 1.21.5
			bolt.snapTo(x, y, z, 0f, 0f);
			//#else
			bolt.moveTo(x, y, z, 0f, 0f);
			//#endif
			//#if MC >= 1.20.2
			mc.level.addEntity(bolt);
			//#else
			mc.level.putNonPlayerEntity(nextBoltId--, bolt);
			//#endif
		}
		//#endif
		int count = (int) Math.round(28 * scale);
		ParticleOptions sparkDust = dust(argb, 1.3f);
		for (int i = 0; i < count; i++) {
			double a = RNG.nextDouble() * Math.PI * 2.0;
			double speed = (0.12 + RNG.nextDouble() * 0.28) * scale;
			mc.level.addParticle(i % 2 == 0 ? ParticleTypes.END_ROD : ParticleTypes.CRIT,
					x, cy, z, Math.cos(a) * speed, 0.1 + RNG.nextDouble() * 0.35, Math.sin(a) * speed);
			if (i % 3 == 0) {
				mc.level.addParticle(sparkDust, x + jitter(0.45), cy + jitter(0.6), z + jitter(0.45), 0, 0.08, 0);
			}
		}
	}

	private static void confetti(Minecraft mc, int argb, double scale, double x, double cy, double z) {
		int count = (int) Math.round(48 * scale);
		int[] palette = {argb, 0xFFFF595E, 0xFFFFCA3A, 0xFF8AC926, 0xFF1982C4, 0xFF9B5DE5};
		for (int i = 0; i < count; i++) {
			double theta = RNG.nextDouble() * Math.PI * 2.0;
			double vy = (0.15 + RNG.nextDouble() * 0.45) * scale;
			double hSpeed = (0.08 + RNG.nextDouble() * 0.32) * scale;
			mc.level.addParticle(i % 4 == 0 ? ParticleTypes.FIREWORK : ParticleTypes.ENCHANT,
					x, cy, z, Math.cos(theta) * hSpeed, vy, Math.sin(theta) * hSpeed);
			ParticleOptions colorDust = dust(palette[i % palette.length], 1.4f);
			mc.level.addParticle(colorDust, x + jitter(0.55 * scale), cy + jitter(0.55 * scale), z + jitter(0.55 * scale), 0, 0.04, 0);
		}
	}

	private static void blood(Minecraft mc, int argb, double scale, double x, double cy, double z) {
		int color = (argb & 0xFFFFFF) == 0x5CE1E6 ? 0xFFC81D25 : argb;
		ParticleOptions mainDust = dust(color, 1.55f);
		ParticleOptions darkDust = dust(0xFF7A0C12, 1.25f);
		int count = (int) Math.round(44 * scale);
		for (int i = 0; i < count; i++) {
			double ox = jitter(0.5 * scale);
			double oy = jitter(0.55 * scale);
			double oz = jitter(0.5 * scale);
			mc.level.addParticle(i % 3 == 0 ? darkDust : mainDust, x + ox, cy + oy, z + oz, ox * 0.35, 0.06 + RNG.nextDouble() * 0.14, oz * 0.35);
			if (i % 3 == 0) {
				mc.level.addParticle(ParticleTypes.CRIT, x, cy, z, ox * 0.65, 0.12 + RNG.nextDouble() * 0.2, oz * 0.65);
			}
		}
	}

	private static void hearts(Minecraft mc, int argb, double scale, double x, double y, double z, double height) {
		int count = (int) Math.round(28 * scale);
		ParticleOptions glow = dust(argb, 1.2f);
		for (int i = 0; i < count; i++) {
			double a = (i / (double) count) * Math.PI * 4.0;
			double r = (0.35 + (i / (double) count) * 0.65) * scale;
			double py = y + 0.3 + (i / (double) count) * (height + 0.8);
			double px = x + Math.cos(a) * r;
			double pz = z + Math.sin(a) * r;
			if (i % 2 == 0) {
				mc.level.addParticle(ParticleTypes.HEART, px, py, pz, 0, 0.05, 0);
			} else {
				mc.level.addParticle(ParticleTypes.ENCHANT, px, py, pz, 0, 0.12, 0);
				mc.level.addParticle(glow, px, py, pz, 0, 0.04, 0);
			}
		}
	}

	private static void frost(Minecraft mc, int argb, double scale, double x, double y, double z, double height) {
		int ring = (int) Math.round(36 * scale);
		ParticleOptions frostDust = dust(argb, 1.45f);
		//#if MC >= 1.17
		ParticleOptions snow = ParticleTypes.SNOWFLAKE;
		//#else
		ParticleOptions snow = ParticleTypes.END_ROD;
		//#endif
		for (int i = 0; i < ring; i++) {
			double a = (i / (double) ring) * Math.PI * 2.0;
			double speed = 0.24 * scale;
			mc.level.addParticle(snow, x, y + 0.25, z, Math.cos(a) * speed, 0.08 + RNG.nextDouble() * 0.2, Math.sin(a) * speed);
			mc.level.addParticle(frostDust, x + Math.cos(a) * 0.6 * scale, y + RNG.nextDouble() * height, z + Math.sin(a) * 0.6 * scale, 0, 0.03, 0);
		}
	}

	private static void flames(Minecraft mc, int argb, double scale, double x, double y, double z, double height) {
		int steps = (int) Math.round(42 * scale);
		ParticleOptions ember = dust(argb, 1.3f);
		for (int i = 0; i < steps; i++) {
			double t = i / (double) steps;
			double a = t * Math.PI * 6.0;
			double r = (0.3 + 0.55 * (1.0 - t)) * scale;
			double py = y + 0.15 + t * (height + 0.9);
			double px = x + Math.cos(a) * r;
			double pz = z + Math.sin(a) * r;
			mc.level.addParticle(ParticleTypes.FLAME, px, py, pz, -Math.sin(a) * 0.04, 0.04, Math.cos(a) * 0.04);
			if (i % 3 == 0) {
				mc.level.addParticle(ember, px, py, pz, 0, 0.06, 0);
			}
		}
	}

	private static ParticleOptions dust(int argb, float scale) {
		//#if MC >= 1.21.2
		return new DustParticleOptions(argb & 0xFFFFFF, scale);
		//#else
		float r = ((argb >>> 16) & 0xFF) / 255f;
		float g = ((argb >>> 8) & 0xFF) / 255f;
		float b = (argb & 0xFF) / 255f;
		//#if MC >= 1.19.3
		return new DustParticleOptions(new org.joml.Vector3f(r, g, b), scale);
		//#elif MC >= 1.17
		return new DustParticleOptions(new com.mojang.math.Vector3f(r, g, b), scale);
		//#else
		return new DustParticleOptions(r, g, b, scale);
		//#endif
		//#endif
	}

	private static double jitter(double span) {
		return (RNG.nextDouble() * 2.0 - 1.0) * span;
	}
	//#endif
}
