package com.arcticlauncher.mod;

//#if MC >= 1.13 && MC < 1.21.9
import net.minecraft.client.Minecraft;
//#if MC >= 1.14
import net.minecraft.client.Camera;
//#else
import net.minecraft.world.entity.Entity;
//#endif

/** What the Smooth Skies hooks need to know about the world and the camera, under this version's names. */
public final class SkyAccess {
	private SkyAccess() {}

	/** The lowest block of the world the player is in: 0 before 1.17, which has no taller or deeper worlds. */
	public static int minY() {
		//#if MC >= 1.17
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null) {
			return 0;
		}
		//#if MC >= 1.21.2
		return mc.level.getMinY();
		//#else
		return mc.level.getMinBuildHeight();
		//#endif
		//#else
		return 0;
		//#endif
	}

	/** Height of the camera (NaN when there is none, which every Smooth Skies check treats as "leave the vanilla value"). */
	public static double cameraY() {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) {
			return Double.NaN;
		}
		//#if MC >= 1.14
		Camera camera = mc.gameRenderer == null ? null : mc.gameRenderer.getMainCamera();
		if (camera == null) {
			return Double.NaN;
		}
		return camera.getPosition().y;
		//#else
		Entity eye = mc.getCameraEntity();
		return eye == null ? Double.NaN : eye.y + eye.getEyeHeight();
		//#endif
	}
}
//#endif
