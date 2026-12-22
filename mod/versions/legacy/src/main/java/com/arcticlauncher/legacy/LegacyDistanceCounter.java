package com.arcticlauncher.legacy;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.DistanceCounter;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.Entity;
import net.minecraft.util.hit.BlockHitResult;
//#if MC >= 1.8
import net.minecraft.util.math.BlockPos;
//#endif
import org.lwjgl.opengl.GL11;

/**
 * Distance Counter on 1.7.10 - 1.12.2 (Fabric and Forge): the crosshair's block from the game's own pick, the action bar
 * note, and the marker box drawn in the world after the terrain and before the weather as one cached display list
 * (compiled again only when the box changes).
 */
public final class LegacyDistanceCounter {
	private static int list;
	private static int listVersion = -1;

	private LegacyDistanceCounter() {}

	/** The block under the crosshair as the game picked it (its own reach), or null for air, a creature or nothing. */
	static int[] targetedBlock() {
		MinecraftClient mc = MinecraftClient.getInstance();
		BlockHitResult hit = mc == null || mc.world == null ? null : mc.result;
		if (hit == null) {
			return null;
		}
		//#if MC >= 1.8
		if (hit.type != BlockHitResult.Type.BLOCK) {
			return null;
		}
		BlockPos pos = hit.getBlockPos();
		return pos == null ? null : new int[] {pos.getX(), pos.getY(), pos.getZ()};
		//#else
		if (hit.hitResult != net.minecraft.util.hit.HitResultType.BLOCK) {
			return null;
		}
		return new int[] {hit.x, hit.y, hit.z};
		//#endif
	}

	/** The note above the hotbar. */
	static void actionBar(String text) {
		MinecraftClient mc = MinecraftClient.getInstance();
		if (mc != null && mc.inGameHud != null) {
			mc.inGameHud.setOverlayMessage(text, false);
		}
	}

	/** Draw the box (the camera's rotation is set up, its position not: world coordinates are drawn relative to it). */
	public static void draw(float tickDelta) {
		ClientConfig c = ArcticClient.config();
		MinecraftClient mc = MinecraftClient.getInstance();
		Entity eye = mc == null ? null : mc.getCameraEntity();
		if (c == null || !c.distanceCounter || eye == null || mc.world == null) {
			return;
		}
		DistanceCounter.Mesh mesh = ArcticClient.distanceCounter().mesh();
		if (mesh == null || mesh.vertices == 0) {
			return;
		}
		if (list == 0) {
			list = GL11.glGenLists(1);
		}
		if (mesh.version != listVersion) {
			compile(mesh);
		}
		double camX = eye.prevTickX + (eye.x - eye.prevTickX) * tickDelta;
		double camY = eye.prevTickY + (eye.y - eye.prevTickY) * tickDelta;
		double camZ = eye.prevTickZ + (eye.z - eye.prevTickZ) * tickDelta;
		// Raw GL inside the attribute stack: everything changed is put back, so the game's cached GL state stays true.
		GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT | GL11.GL_POLYGON_BIT
				| GL11.GL_CURRENT_BIT | GL11.GL_LIGHTING_BIT | GL11.GL_FOG_BIT);
		GL11.glPushMatrix();
		GL11.glTranslated(mesh.originX - camX, mesh.originY - camY, mesh.originZ - camZ);
		GL11.glDisable(GL11.GL_TEXTURE_2D);
		GL11.glDisable(GL11.GL_LIGHTING);
		GL11.glDisable(GL11.GL_FOG);
		GL11.glDisable(GL11.GL_CULL_FACE);
		GL11.glDisable(GL11.GL_ALPHA_TEST);
		GL11.glShadeModel(GL11.GL_FLAT);
		GL11.glEnable(GL11.GL_DEPTH_TEST);
		GL11.glDepthFunc(GL11.GL_LEQUAL);
		GL11.glDepthMask(false);
		GL11.glEnable(GL11.GL_BLEND);
		GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
		GL11.glEnable(GL11.GL_POLYGON_OFFSET_FILL);
		GL11.glPolygonOffset(-1f, -2f);
		GL11.glCallList(list);
		GL11.glPopMatrix();
		GL11.glPopAttrib();
	}

	private static void compile(DistanceCounter.Mesh mesh) {
		GL11.glNewList(list, GL11.GL_COMPILE);
		GL11.glBegin(GL11.GL_QUADS);
		for (int v = 0; v < mesh.vertices; v++) {
			int argb = mesh.color[v];
			GL11.glColor4ub((byte) (argb >> 16), (byte) (argb >> 8), (byte) argb, (byte) (argb >>> 24));
			GL11.glVertex3f(mesh.pos[v * 3], mesh.pos[v * 3 + 1], mesh.pos[v * 3 + 2]);
		}
		GL11.glEnd();
		GL11.glEndList();
		listVersion = mesh.version;
	}
}
