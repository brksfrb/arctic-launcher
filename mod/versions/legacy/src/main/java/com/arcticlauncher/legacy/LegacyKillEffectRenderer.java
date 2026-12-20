package com.arcticlauncher.legacy;
//#if MC >= 1.8
import com.arcticlauncher.client.feature.KillEffectPattern;
import com.arcticlauncher.client.feature.KillEffectPattern.ParticleKind;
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
		final MinecraftClient mc = MinecraftClient.getInstance();
		if (mc.world == null) {
			return;
		}
		KillEffectPattern.emit(kind, argb, intensityPercent, x, y, z, height, RNG, new KillEffectPattern.Sink() {
			@Override
			public void bolt(double bx, double by, double bz) {
				//#if MC >= 1.9
				LightningBoltEntity bolt = new LightningBoltEntity(mc.world, bx, by, bz, true);
				//#else
				LightningBoltEntity bolt = new LightningBoltEntity(mc.world, bx, by, bz);
				//#endif
				mc.world.addEntity(nextBoltId--, bolt);
			}

			@Override
			public void particle(
					ParticleKind type, int color, float size,
					double px, double py, double pz,
					double vx, double vy, double vz) {
				if (type == ParticleKind.DUST) {
					double[] rgb = dustRgb(color);
					mc.world.addParticle(ParticleType.REDSTONE, px, py, pz, rgb[0], rgb[1], rgb[2]);
				} else {
					mc.world.addParticle(toParticle(type), px, py, pz, vx, vy, vz);
				}
			}
		});
	}

	static ParticleType toParticle(ParticleKind type) {
		switch (type) {
			case SPARK:
			case FIREWORK:
				return ParticleType.FIREWORK_SPARK;
			case CRIT:
				return ParticleType.CRIT;
			case ENCHANT:
				return ParticleType.CRIT_MAGIC;
			case HEART:
				return ParticleType.HEART;
			case SNOW:
				return ParticleType.SNOW_SHOVEL;
			case FLAME:
				return ParticleType.FIRE;
			case DUST:
			default:
				return ParticleType.REDSTONE;
		}
	}

	/** Legacy REDSTONE interprets particle velocity as RGB; r=0 defaults to red 1.0 in vanilla if not nudged. */
	static double[] dustRgb(int argb) {
		double r = Math.max(0.004, ((argb >>> 16) & 0xFF) / 255.0);
		double g = ((argb >>> 8) & 0xFF) / 255.0;
		double b = (argb & 0xFF) / 255.0;
		return new double[] {r, g, b};
	}
}
//#else
import com.arcticlauncher.client.feature.KillEffectPattern;
import com.arcticlauncher.client.feature.KillEffectPattern.ParticleKind;
import java.util.Random;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.LightningBoltEntity;

/** Kill effects on 1.7.10, whose particles go by name (1.8's ParticleType has the same names). */
final class LegacyKillEffectRenderer {
	private static final Random RNG = new Random();
	private static int nextBoltId = -2_100_000;

	private LegacyKillEffectRenderer() {}

	static void spawn(int kind, int argb, int intensityPercent, double x, double y, double z, double height) {
		final MinecraftClient mc = MinecraftClient.getInstance();
		if (mc.world == null) {
			return;
		}
		KillEffectPattern.emit(kind, argb, intensityPercent, x, y, z, height, RNG, new KillEffectPattern.Sink() {
			@Override
			public void bolt(double bx, double by, double bz) {
				mc.world.addEntity(nextBoltId--, new LightningBoltEntity(mc.world, bx, by, bz));
			}

			@Override
			public void particle(
					ParticleKind type, int color, float size,
					double px, double py, double pz,
					double vx, double vy, double vz) {
				if (type == ParticleKind.DUST) {
					double[] rgb = dustRgb(color);
					mc.world.spawnParticle("reddust", px, py, pz, rgb[0], rgb[1], rgb[2]);
				} else {
					mc.world.spawnParticle(toParticle(type), px, py, pz, vx, vy, vz);
				}
			}
		});
	}

	static String toParticle(ParticleKind type) {
		switch (type) {
			case SPARK:
			case FIREWORK:
				return "fireworksSpark";
			case CRIT:
				return "crit";
			case ENCHANT:
				return "magicCrit";
			case HEART:
				return "heart";
			case SNOW:
				return "snowshovel";
			case FLAME:
				return "flame";
			case DUST:
			default:
				return "reddust";
		}
	}

	/** REDSTONE (reddust) takes its velocity as RGB, and a red of 0 as full red: nudged off 0. */
	static double[] dustRgb(int argb) {
		double r = Math.max(0.004, ((argb >>> 16) & 0xFF) / 255.0);
		double g = ((argb >>> 8) & 0xFF) / 255.0;
		double b = (argb & 0xFF) / 255.0;
		return new double[] {r, g, b};
	}
}
//#endif
