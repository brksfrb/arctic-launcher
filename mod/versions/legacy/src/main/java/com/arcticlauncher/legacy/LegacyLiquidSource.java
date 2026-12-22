package com.arcticlauncher.legacy;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.LiquidSource;
import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.Vec3d;
//#if MC >= 1.8
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
//#endif
import net.minecraft.world.World;
import org.lwjgl.opengl.GL11;

/**
 * Liquid Source on 1.7.10 - 1.12.2: liquids read from each block's material and metadata (0 is a source, 1 - 7 flowing,
 * 8 and up falling), the bucket's own ray (5 blocks, stopping at the first liquid, flowing or not), and the finished mesh
 * drawn in the world after the terrain and before the weather as one cached display list (rebuilt only when it changes).
 */
public final class LegacyLiquidSource {
	private static int list;
	private static LiquidSource.Mesh listMesh;
	private static int listVersion = -1;
	//#if MC >= 1.8
	private static final BlockPos.Mutable POS = new BlockPos.Mutable();
	//#endif
	private static final double[] LOOK = new double[3];
	/** The bucket's reach (Item's player ray in these versions). */
	private static final double REACH = 5.0;

	private LegacyLiquidSource() {}

	/** Which liquid a block is: water, lava or neither. */
	private static int type(Block block
			//#if MC >= 1.9
			, BlockState state
			//#endif
	) {
		//#if MC >= 1.9
		Material m = block.getMaterial(state);
		//#else
		Material m = block.getMaterial();
		//#endif
		return m == Material.WATER ? LiquidSource.WATER : m == Material.LAVA ? LiquidSource.LAVA : LiquidSource.NONE;
	}

	/** The fluid code of a block: its liquid and metadata. */
	static int code(World w, int x, int y, int z) {
		//#if MC >= 1.8
		POS.setPosition(x, y, z);
		BlockState state = w.getBlockState(POS);
		Block block = state.getBlock();
		//#if MC >= 1.9
		int type = type(block, state);
		//#else
		int type = type(block);
		//#endif
		return type == LiquidSource.NONE ? LiquidSource.NONE : LiquidSource.legacyCode(type, block.getData(state));
		//#else
		Block block = w.getBlock(x, y, z);
		int type = type(block);
		return type == LiquidSource.NONE ? LiquidSource.NONE : LiquidSource.legacyCode(type, w.getBlockData(x, y, z));
		//#endif
	}

	static final LiquidSource.Probe PROBE = new LiquidSource.Probe() {
		@Override
		public int fluid(int x, int y, int z) {
			World w = MinecraftClient.getInstance().world;
			return w == null ? LiquidSource.NONE : code(w, x, y, z);
		}

		@Override
		public boolean solid(int x, int y, int z) {
			World w = MinecraftClient.getInstance().world;
			if (w == null) {
				return false;
			}
			//#if MC >= 1.9
			POS.setPosition(x, y, z);
			BlockState state = w.getBlockState(POS);
			return state.getBlock().getMaterial(state).blocksMovement();
			//#elif MC >= 1.8
			POS.setPosition(x, y, z);
			return w.getBlockState(POS).getBlock().getMaterial().blocksMovement();
			//#else
			return w.getBlock(x, y, z).getMaterial().blocksMovement();
			//#endif
		}

		@Override
		public boolean flow(int x, int y, int z, float[] out) {
			// Worked out from the neighbours in core, the way these versions' liquid blocks do.
			return false;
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

	static LiquidSource.Probe probe() {
		MinecraftClient mc = MinecraftClient.getInstance();
		return mc != null && mc.world != null ? PROBE : null;
	}

	/** What an empty bucket would hit now: the game's player ray (eyes, 5 blocks, liquids included), as a fluid code. */
	static int aimed() {
		MinecraftClient mc = MinecraftClient.getInstance();
		PlayerEntity p = mc == null ? null : mc.player;
		World w = mc == null ? null : mc.world;
		if (p == null || w == null) {
			return LiquidSource.NONE;
		}
		double[] look = LOOK;
		LiquidSource.look(p.yaw, p.pitch, look);
		//#if MC >= 1.8
		double eyeY = p.y + p.getEyeHeight();
		Vec3d from = new Vec3d(p.x, eyeY, p.z);
		Vec3d to = new Vec3d(p.x + look[0] * REACH, eyeY + look[1] * REACH, p.z + look[2] * REACH);
		BlockHitResult hit = w.rayTrace(from, to, true);
		if (hit == null || hit.type != BlockHitResult.Type.BLOCK) {
			return LiquidSource.NONE;
		}
		BlockPos at = hit.getBlockPos();
		return code(w, at.getX(), at.getY(), at.getZ());
		//#else
		// 1.7.10's client player stands with its y at eye level (1.62 above its feet, its height offset).
		double eyeY = p.y + 1.62 - p.heightOffset;
		Vec3d from = Vec3d.of(p.x, eyeY, p.z);
		Vec3d to = Vec3d.of(p.x + look[0] * REACH, eyeY + look[1] * REACH, p.z + look[2] * REACH);
		BlockHitResult hit = w.rayTrace(from, to, true);
		if (hit == null || hit.hitResult != net.minecraft.util.hit.HitResultType.BLOCK) {
			return LiquidSource.NONE;
		}
		return code(w, hit.x, hit.y, hit.z);
		//#endif
	}

	/** The note above the hotbar. */
	static void actionBar(String text) {
		MinecraftClient mc = MinecraftClient.getInstance();
		if (mc != null && mc.inGameHud != null) {
			mc.inGameHud.setOverlayMessage(text, false);
		}
	}

	/** Draw the highlight and arrows (the camera's rotation is set up, its position not: world coordinates are drawn relative to it). */
	public static void draw(float tickDelta) {
		ClientConfig c = ArcticClient.config();
		MinecraftClient mc = MinecraftClient.getInstance();
		Entity eye = mc == null ? null : mc.getCameraEntity();
		if (c == null || !c.liquidSource || eye == null || mc.world == null) {
			return;
		}
		LiquidSource.Mesh mesh = ArcticClient.liquidSource().mesh();
		if (mesh.vertices == 0) {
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

	private static void compile(LiquidSource.Mesh mesh) {
		GL11.glNewList(list, GL11.GL_COMPILE);
		GL11.glBegin(GL11.GL_QUADS);
		for (int v = 0; v < mesh.vertices; v++) {
			int argb = mesh.color[v];
			GL11.glColor4ub((byte) (argb >> 16), (byte) (argb >> 8), (byte) argb, (byte) (argb >>> 24));
			GL11.glVertex3f(mesh.pos[v * 3], mesh.pos[v * 3 + 1], mesh.pos[v * 3 + 2]);
		}
		GL11.glEnd();
		GL11.glEndList();
		listMesh = mesh;
		listVersion = mesh.version;
	}
}
