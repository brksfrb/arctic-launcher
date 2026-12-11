package com.arcticlauncher.legacy;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.LightOverlay;
import com.arcticlauncher.client.feature.SpawnSurface;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.Entity;
import net.minecraft.entity.mob.MobEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.world.LightType;
import net.minecraft.world.World;
import org.lwjgl.opengl.GL11;

/**
 * Light Overlay on 1.8.9 - 1.12.2 (and Forge 1.8.9): the world's light and the game's own spawn rule for the scan, and the finished mesh drawn
 * as one cached display list (rebuilt only when the scan's result changes), in the world after the terrain.
 */
public final class LegacyLightOverlay {
	private static int list;
	private static LightOverlay.Mesh listMesh;
	private static int listVersion = -1;
	private static final BlockPos.Mutable POS = new BlockPos.Mutable();

	/**
	 * The game's placement rule (solid top below, not bedrock/barrier, no normal cube or liquid at the feet) says
	 * nothing about glass, slabs, fences and the like in the mob's space, nor about liquid at its head: the game's
	 * last checks before a spawn are that its box touches no collision and no liquid, so those are checked too. Blocks
	 * only (the game also counts entities): a boat or minecart on a spot doesn't hide it, and no entity lists are read.
	 */
	private static final SpawnSurface.Grid GRID = new SpawnSurface.Grid() {
		@Override
		public boolean supports(int x, int y, int z) {
			POS.setPosition(x, y, z);
			return net.minecraft.entity.MobSpawnerHelper.isSpawnable(MobEntity.Location.ON_GROUND, MinecraftClient.getInstance().world, POS);
		}

		@Override
		public boolean roomFor(int x, int y, int z) {
			World w = MinecraftClient.getInstance().world;
			// One box for both queries (the game's boxes can't be changed in place, so one per candidate spot).
			Box box = new Box(x + 0.5 - SpawnSurface.HALF_WIDTH, y, z + 0.5 - SpawnSurface.HALF_WIDTH, x + 0.5 + SpawnSurface.HALF_WIDTH,
					y + SpawnSurface.HEIGHT, z + 0.5 + SpawnSurface.HALF_WIDTH);
			//#if MC >= 1.11
			boolean blocked = w.method_11488(box);
			//#else
			boolean blocked = !w.method_3608(box).isEmpty();
			//#endif
			return !blocked && !w.containsFluid(box);
		}
	};

	/** Hostile mobs spawn at a combined light of 7 or less here (the game compares block and sky light together). */
	static final LightOverlay.Probe PROBE = new LightOverlay.Probe() {
		@Override
		public boolean canSpawn(int x, int y, int z) {
			return MinecraftClient.getInstance().world != null && SpawnSurface.canStandAt(GRID, x, y, z);
		}

		@Override
		public double[] viewer() {
			Entity e = MinecraftClient.getInstance().getCameraEntity();
			return e == null ? null : new double[] {e.x, e.y, e.z};
		}

		@Override
		public int blockLight(int x, int y, int z) {
			POS.setPosition(x, y, z);
			return MinecraftClient.getInstance().world.getLightAtPos(LightType.BLOCK, POS);
		}

		@Override
		public int skyLight(int x, int y, int z) {
			POS.setPosition(x, y, z);
			return MinecraftClient.getInstance().world.getLightAtPos(LightType.SKY, POS);
		}

		@Override
		public int skyDarken() {
			// The client world sets its darkness only when it's created (the server keeps its own up to date), so at
			// night it would still read as day: work it out from the time and weather, as the server does.
			return MinecraftClient.getInstance().world.method_3597(1.0F);
		}

		@Override
		public int blockLimit() {
			return 7;
		}

		@Override
		public Object world() {
			return MinecraftClient.getInstance().world;
		}

		@Override
		public int minY() {
			return 0;
		}

		@Override
		public int maxY() {
			return 256;
		}
	};

	private LegacyLightOverlay() {}

	static LightOverlay.Probe probe() {
		MinecraftClient mc = MinecraftClient.getInstance();
		return mc != null && mc.world != null ? PROBE : null;
	}

	/** Draw the markers (the camera's rotation is set up, its position not: world coordinates are drawn relative to it). */
	public static void draw(float tickDelta) {
		ClientConfig c = ArcticClient.config();
		MinecraftClient mc = MinecraftClient.getInstance();
		Entity eye = mc == null ? null : mc.getCameraEntity();
		if (c == null || !c.lightOverlay || eye == null) {
			return;
		}
		LightOverlay.Mesh mesh = ArcticClient.lightOverlay().drawMesh(c);
		if (mesh == null) {
			return;
		}
		if (list == 0) {
			list = GL11.glGenLists(1);
		}
		if (mesh != listMesh || mesh.version != listVersion) {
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

	/** A block changed in the client's world: a placed torch is read again at once (kept up while off too). */
	public static void blockChanged(BlockPos pos) {
		ClientConfig c = ArcticClient.config();
		if (c != null) {
			ArcticClient.lightOverlay().blockChanged(pos.getX(), pos.getY(), pos.getZ());
		}
	}

	private static void compile(LightOverlay.Mesh mesh) {
		GL11.glNewList(list, GL11.GL_COMPILE);
		GL11.glBegin(GL11.GL_QUADS);
		for (int v = 0; v < mesh.vertices; v++) {
			int argb = mesh.color[v];
			GL11.glColor4f(((argb >> 16) & 0xFF) / 255f, ((argb >> 8) & 0xFF) / 255f, (argb & 0xFF) / 255f, ((argb >>> 24) & 0xFF) / 255f);
			GL11.glVertex3f(mesh.pos[v * 3], mesh.pos[v * 3 + 1], mesh.pos[v * 3 + 2]);
		}
		GL11.glEnd();
		GL11.glEndList();
		listMesh = mesh;
		listVersion = mesh.version;
	}
}
