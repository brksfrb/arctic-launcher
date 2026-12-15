package com.arcticlauncher.mod;

/** The fixed look direction the fog's sunset tint uses while a panorama renders: straight up, at a right angle to the sun's path (east-west), so the tint is zero on every face. */
public final class PanoramaFog {
	private PanoramaFog() {}

	//#if MC >= 1.19.3
	public static org.joml.Vector3f look(org.joml.Vector3f vanilla) {
		return PanoramaRender.capturing ? new org.joml.Vector3f(0.0F, 1.0F, 0.0F) : vanilla;
	}
	//#elif MC >= 1.15
	public static com.mojang.math.Vector3f look(com.mojang.math.Vector3f vanilla) {
		return PanoramaRender.capturing ? new com.mojang.math.Vector3f(0.0F, 1.0F, 0.0F) : vanilla;
	}
	//#else
	public static net.minecraft.world.phys.Vec3 look(net.minecraft.world.phys.Vec3 vanilla) {
		return PanoramaRender.capturing ? new net.minecraft.world.phys.Vec3(0.0D, 1.0D, 0.0D) : vanilla;
	}
	//#endif
}
