package com.arcticlauncher.mod;

import com.arcticlauncher.client.feature.KillEffectPattern;
import com.arcticlauncher.client.feature.KillEffectPattern.ParticleKind;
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
		final Minecraft mc = Minecraft.getInstance();
		if (mc.level == null) {
			return;
		}
		KillEffectPattern.emit(kind, argb, intensityPercent, x, y, z, height, RNG, new KillEffectPattern.Sink() {
			@Override
			public void bolt(double bx, double by, double bz) {
				spawnBolt(mc, bx, by, bz);
			}

			@Override
			public void particle(
					ParticleKind type, int color, float size,
					double px, double py, double pz,
					double vx, double vy, double vz) {
				mc.level.addParticle(toParticle(type, color, size), px, py, pz, vx, vy, vz);
			}
		});
		//#endif
	}

	//#if MC >= 1.14
	private static void spawnBolt(Minecraft mc, double x, double y, double z) {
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
	}

	static ParticleOptions toParticle(ParticleKind type, int argb, float size) {
		switch (type) {
			case SPARK:
				return ParticleTypes.END_ROD;
			case CRIT:
				return ParticleTypes.CRIT;
			case FIREWORK:
				return ParticleTypes.FIREWORK;
			case ENCHANT:
				return ParticleTypes.ENCHANT;
			case HEART:
				return ParticleTypes.HEART;
			case SNOW:
				//#if MC >= 1.17
				return ParticleTypes.SNOWFLAKE;
				//#else
				return ParticleTypes.END_ROD;
				//#endif
			case FLAME:
				return ParticleTypes.FLAME;
			case DUST:
			default:
				return dust(argb, size);
		}
	}

	static DustParticleOptions dust(int argb, float scale) {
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
	//#endif
}
