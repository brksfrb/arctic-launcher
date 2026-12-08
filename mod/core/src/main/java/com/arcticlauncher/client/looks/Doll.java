package com.arcticlauncher.client.looks;

import com.google.gson.JsonParser;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * The stand-in player the Cosmetics screen shows: a player model built here from a skin (both
 * layers, classic or slim arms), a cape and the worn cosmetics, in an idle pose, drawn into a
 * {@link Raster}. It is not the in-world player and needs none: there is no entity and no world
 * behind it, so the title screen shows it as well as a server does, and every Minecraft version
 * draws the very same picture. The cosmetics are drawn by the same code that draws them in the
 * world ({@link CuboidModel}, {@link MeshDraw}); only the surface they are drawn on differs.
 */
public final class Doll {
	/** What to draw. */
	public static final class Outfit {
		/** The skin (64×64 layout), or null for none (an item's own picture). */
		public Pixels skin;
		public boolean slim;
		/** A flat cape (one or more stacked frames, 64×32 layout each), or null. */
		public Pixels cape;
		public int capeFrames = 1;
		public int capeFrame;
		public List<Worn> worn = Collections.emptyList();
	}

	/** One worn cosmetic, with its pictures decoded. */
	public static final class Worn {
		final Cosmetics.Item item;
		final Fit fit;
		/** Cuboid cosmetics: the texture and the glow (or null). */
		Pixels texture;
		Pixels glow;
		/** Sculpted cosmetics: one picture per embedded image (null entries: not decodable). */
		Pixels[] images;

		Worn(Cosmetics.Item item, Fit fit) {
			this.item = item;
			this.fit = fit == null ? Fit.NONE : fit;
		}
	}

	private static final float DEG = (float) (Math.PI / 180);
	private static final float UNIT = 1f / 16f;
	/** The model stands this far in front of the viewer: far enough that the view is as good as flat. */
	private static final float DISTANCE = 256f;
	/** The middle of the standing player (Java model space, blocks; the neck is y = 0, the feet 1.5). */
	public static final float MIDDLE_Y = 8f * UNIT;
	/** Head to feet, in blocks. */
	public static final float HEIGHT = 2f;
	/** The room kept across for the player and what sticks out to the sides, in blocks. */
	public static final float WIDTH = 1.3f;
	/** A flat cape hangs from here: just behind the body's back. */
	private static final float CAPE_Z = 2f * UNIT;
	/** Shade of a surface turned away from both lights. */
	private static final float AMBIENT = 0.58f;
	private static final float[] KEY_LIGHT = unit(0.30f, 0.70f, 0.65f);
	private static final float[] FILL_LIGHT = unit(-0.55f, 0.25f, 0.80f);

	/** The player's own boxes, [slim]: one piece per part. */
	private static final List<CuboidModel.Piece>[] BODY = bodies();
	private static final CuboidModel.Piece CAPE = CuboidModel.bake(Geometry.parse(new JsonParser().parse(capeJson())), null).get(0);

	/** Baked once per loaded item (the bake is the same every frame). */
	private final Map<Geometry, List<CuboidModel.Piece>> cuboids = new IdentityHashMap<Geometry, List<CuboidModel.Piece>>();
	private final Map<MeshModel, MeshDraw.Group[]> meshes = new IdentityHashMap<MeshModel, MeshDraw.Group[]>();
	private final Surface surface = new Surface();
	/** The view: the model's own space into the viewer's. */
	private final float[] view = new float[12];
	private final float[] part = new float[12];
	private final float[] scratch = new float[12];

	/**
	 * Draw {@code outfit} turned by {@code yaw} (around the player, radians; 0 faces the viewer) and
	 * {@code pitch} (tipped toward the viewer), at {@code seconds} of its idle motion (below 0: at rest).
	 */
	public void draw(Raster raster, Outfit outfit, float yaw, float pitch, float seconds) {
		surface.raster = raster;
		view(yaw, pitch);
		float t = Math.max(0f, seconds);
		boolean still = seconds < 0f;
		if (outfit.skin != null) {
			raster.texture = outfit.skin;
			raster.vStart = 0f;
			raster.vSpan = 1f;
			surface.overlay = false;
			for (CuboidModel.Piece piece : BODY[outfit.slim ? 1 : 0]) {
				place(piece.attach, t, still);
				surface.use(part);
				piece.emit(surface, 0, null, 0f);
			}
		}
		boolean cape3d = false;
		for (Worn w : outfit.worn) {
			cape3d |= w.item.drawsCape();
		}
		float lift = still ? 6f : 8f + (float) Math.sin(t * 1.3f) * 3f;
		if (outfit.cape != null && !cape3d) {
			raster.texture = outfit.cape;
			int frames = Math.max(1, outfit.capeFrames);
			raster.vSpan = 1f / frames;
			raster.vStart = (outfit.capeFrame % frames) * raster.vSpan;
			surface.overlay = false;
			place(Attach.BODY, t, still);
			translate(part, 0f, 0f, CAPE_Z);
			turn(part, lift * DEG, 0f, 0f);
			surface.use(part);
			CAPE.emit(surface, 0, null, 0f);
			raster.vStart = 0f;
			raster.vSpan = 1f;
		}
		for (Worn w : outfit.worn) {
			MeshModel sculpted = w.item.meshModel;
			if (sculpted != null && w.images != null) {
				mesh(raster, sculpted, w, t, still, lift);
			} else if (w.item.geometry != null && w.texture != null) {
				cuboid(raster, w, t, still, lift);
			}
		}
	}

	private void cuboid(Raster raster, Worn w, float t, boolean still, float lift) {
		List<CuboidModel.Piece> pieces = cuboids.get(w.item.geometry);
		if (pieces == null) {
			pieces = CuboidModel.bake(w.item.geometry, w.item.idle);
			cuboids.put(w.item.geometry, pieces);
		}
		float clock = still ? 0f : CuboidModel.Piece.time();
		for (CuboidModel.Piece piece : pieces) {
			attach(piece.attach, w.fit, t, still, lift);
			surface.use(part);
			raster.texture = w.texture;
			surface.overlay = false;
			piece.emit(surface, 0, clock);
			if (w.glow != null) {
				raster.texture = w.glow;
				surface.overlay = true;
				piece.emit(surface, Xform.FULL_BRIGHT, clock);
				surface.overlay = false;
			}
		}
	}

	private void mesh(Raster raster, MeshModel sculpted, Worn w, float t, boolean still, float lift) {
		MeshDraw.Group[] groups = meshes.get(sculpted);
		if (groups == null) {
			groups = MeshDraw.groups(sculpted);
			meshes.put(sculpted, groups);
		}
		for (MeshDraw.Group group : groups) {
			attach(group.attach, w.fit, t, still, lift);
			surface.use(part);
			for (int primitive : group.primitives) {
				MeshModel.Primitive p = sculpted.primitives.get(primitive);
				MeshModel.Material material = p.material < 0 ? null : sculpted.materials.get(p.material);
				raster.texture = image(w, material == null ? -1 : material.texture, Pixels.WHITE);
				surface.overlay = false;
				MeshDraw.emit(sculpted, primitive, group.attach, !still, surface, 0, false);
				Pixels glow = image(w, material == null ? -1 : material.emissiveTexture, null);
				if (glow != null) {
					raster.texture = glow;
					surface.overlay = true;
					MeshDraw.emit(sculpted, primitive, group.attach, !still, surface, Xform.FULL_BRIGHT, true);
					surface.overlay = false;
				}
			}
		}
	}

	private static Pixels image(Worn w, int index, Pixels missing) {
		return index < 0 || index >= w.images.length || w.images[index] == null ? missing : w.images[index];
	}

	/** {@link #part} becomes the pose of the part a cosmetic hangs off, moved as its wearer fitted it. */
	private void attach(Attach attach, Fit fit, float t, boolean still, float lift) {
		place(attach == Attach.CAPE ? Attach.BODY : attach, t, still);
		if (attach == Attach.CAPE) {
			// As the game's layer does: the cape's lift, turned around the design's collar hinge.
			translate(part, 0f, 0f, Attach.CAPE_HINGE);
			turn(part, lift * DEG, 0f, 0f);
			translate(part, 0f, 0f, -Attach.CAPE_HINGE);
		}
		if (fit.moves()) {
			translate(part, 0f, fit.dy() * UNIT, fit.dz() * UNIT);
			if (fit.mirror) {
				for (int row = 0; row < 3; row++) {
					part[row * 4] = -part[row * 4];
				}
			}
		}
	}

	/** {@link #part} becomes view × the part's own pose: moved to its pivot, turned Z·Y·X as the game turns model parts. */
	private void place(Attach attach, float t, boolean still) {
		System.arraycopy(view, 0, part, 0, 12);
		translate(part, attach.x * UNIT, attach.y * UNIT, attach.z * UNIT);
		if (still) {
			return;
		}
		// The game's idle arm sway (age in ticks), and a slow look around.
		float age = t * 20f;
		float sway = (float) Math.cos(age * 0.09f) * 0.05f + 0.05f;
		float swing = (float) Math.sin(age * 0.067f) * 0.05f;
		switch (attach) {
			case HEAD:
				turn(part, (float) Math.sin(t * 0.43f) * 0.04f, (float) Math.sin(t * 0.6f) * 0.14f, 0f);
				break;
			case RIGHT_ARM:
				turn(part, swing, 0f, sway);
				break;
			case LEFT_ARM:
				turn(part, -swing, 0f, -sway);
				break;
			default:
				break;
		}
	}

	/** The view matrix: around the player's middle by yaw then pitch, then y up and the front toward the viewer. */
	private void view(float yaw, float pitch) {
		float sy = (float) Math.sin(yaw);
		float cy = (float) Math.cos(yaw);
		float sp = (float) Math.sin(pitch);
		float cp = (float) Math.cos(pitch);
		// Model space: x the player's left, y down, z behind them. Yaw around y, then pitch around x.
		float[] r = {
				cy, 0f, sy,
				sp * sy, cp, -sp * cy,
				-cp * sy, sp, cp * cy};
		for (int row = 0; row < 3; row++) {
			// Seen from the front: x stays, y and z flip (a half turn around x, so nothing is mirrored).
			float sign = row == 0 ? 1f : -1f;
			view[row * 4] = sign * r[row * 3];
			view[row * 4 + 1] = sign * r[row * 3 + 1];
			view[row * 4 + 2] = sign * r[row * 3 + 2];
			view[row * 4 + 3] = sign * -(r[row * 3 + 1] * MIDDLE_Y);
		}
		view[11] -= DISTANCE;
	}

	/** m = m × translate(x, y, z). */
	private static void translate(float[] m, float x, float y, float z) {
		for (int row = 0; row < 3; row++) {
			m[row * 4 + 3] += m[row * 4] * x + m[row * 4 + 1] * y + m[row * 4 + 2] * z;
		}
	}

	/** m = m × Rz·Ry·Rx (radians), the game's rotation order for model parts. */
	private void turn(float[] m, float rx, float ry, float rz) {
		float sx = (float) Math.sin(rx);
		float cx = (float) Math.cos(rx);
		float sy = (float) Math.sin(ry);
		float cy = (float) Math.cos(ry);
		float sz = (float) Math.sin(rz);
		float cz = (float) Math.cos(rz);
		float[] l = scratch;
		l[0] = cz * cy;
		l[1] = cz * sy * sx - sz * cx;
		l[2] = cz * sy * cx + sz * sx;
		l[3] = sz * cy;
		l[4] = sz * sy * sx + cz * cx;
		l[5] = sz * sy * cx - cz * sx;
		l[6] = -sy;
		l[7] = cy * sx;
		l[8] = cy * cx;
		for (int row = 0; row < 3; row++) {
			float a = m[row * 4];
			float b = m[row * 4 + 1];
			float c = m[row * 4 + 2];
			m[row * 4] = a * l[0] + b * l[3] + c * l[6];
			m[row * 4 + 1] = a * l[1] + b * l[4] + c * l[7];
			m[row * 4 + 2] = a * l[2] + b * l[5] + c * l[8];
		}
	}

	private static float[] unit(float x, float y, float z) {
		float len = (float) Math.sqrt(x * x + y * y + z * z);
		return new float[] {x / len, y / len, z / len};
	}

	/** How lit a surface facing {@code (nx, ny, nz)} (view space) is: the same two lights for everything drawn. */
	static float shade(float nx, float ny, float nz) {
		float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
		if (len < 1e-6f) {
			return 1f;
		}
		float key = Math.max(0f, (nx * KEY_LIGHT[0] + ny * KEY_LIGHT[1] + nz * KEY_LIGHT[2]) / len);
		float fill = Math.max(0f, (nx * FILL_LIGHT[0] + ny * FILL_LIGHT[1] + nz * FILL_LIGHT[2]) / len);
		return Math.min(1f, AMBIENT + key * 0.36f + fill * 0.14f);
	}

	/** Where the cosmetic drawers write: the pose in front, the raster behind. Quads arrive as four vertices. */
	private static final class Surface extends Xform {
		Raster raster;
		boolean overlay;
		private float[] m;
		private final float[] vx = new float[4];
		private final float[] vy = new float[4];
		private final float[] vz = new float[4];
		private final float[] vu = new float[4];
		private final float[] vv = new float[4];
		private final int[] vc = new int[4];
		private int count;

		void use(float[] pose) {
			m = pose;
			count = 0;
		}

		@Override
		public void position(float px, float py, float pz) {
			x = m[0] * px + m[1] * py + m[2] * pz + m[3];
			y = m[4] * px + m[5] * py + m[6] * pz + m[7];
			z = m[8] * px + m[9] * py + m[10] * pz + m[11];
		}

		@Override
		public void normal(float nx, float ny, float nz) {
			x = m[0] * nx + m[1] * ny + m[2] * nz;
			y = m[4] * nx + m[5] * ny + m[6] * nz;
			z = m[8] * nx + m[9] * ny + m[10] * nz;
		}

		@Override
		public void vertex(float px, float py, float pz, int argb, float u, float v, int light, float nx, float ny, float nz) {
			int i = count++;
			vx[i] = px;
			vy[i] = py;
			vz[i] = pz;
			vu[i] = u;
			vv[i] = v;
			float lit = light == FULL_BRIGHT ? 1f : shade(nx, ny, nz);
			vc[i] = lit >= 1f ? argb : (argb & 0xFF000000) | (int) ((argb >> 16 & 255) * lit) << 16
					| (int) ((argb >> 8 & 255) * lit) << 8 | (int) ((argb & 255) * lit);
			if (count < 4) {
				return;
			}
			count = 0;
			raster.triangle(vx[0], vy[0], vz[0], vu[0], vv[0], vc[0], vx[1], vy[1], vz[1], vu[1], vv[1], vc[1],
					vx[2], vy[2], vz[2], vu[2], vv[2], vc[2], overlay);
			// A triangle arrives with its last corner twice.
			if (vx[3] != vx[2] || vy[3] != vy[2] || vz[3] != vz[2]) {
				raster.triangle(vx[0], vy[0], vz[0], vu[0], vv[0], vc[0], vx[2], vy[2], vz[2], vu[2], vv[2], vc[2],
						vx[3], vy[3], vz[3], vu[3], vv[3], vc[3], overlay);
			}
		}
	}

	// ---- The player's own boxes ----------------------------------------------------------------

	@SuppressWarnings("unchecked")
	private static List<CuboidModel.Piece>[] bodies() {
		List<CuboidModel.Piece>[] out = new List[2];
		for (int slim = 0; slim < 2; slim++) {
			out[slim] = CuboidModel.bake(Geometry.parse(new JsonParser().parse(bodyJson(slim == 1))), null);
		}
		return out;
	}

	/**
	 * The player model as a Blockbench geometry (y up from the feet), every part with its outer layer,
	 * textured from the 64×64 skin layout: the boxes and texture offsets of the game's own model.
	 */
	static String bodyJson(boolean slim) {
		int arm = slim ? 3 : 4;
		StringBuilder bones = new StringBuilder();
		bone(bones, "head", 0, 24, box(-4, 24, -4, 8, 8, 8, 0, 0, 0f) + "," + box(-4, 24, -4, 8, 8, 8, 32, 0, 0.5f));
		bone(bones, "body", 0, 24, box(-4, 12, -2, 8, 12, 4, 16, 16, 0f) + "," + box(-4, 12, -2, 8, 12, 4, 16, 32, 0.25f));
		bone(bones, "rightArm", Attach.RIGHT_ARM.x, 24 - Attach.RIGHT_ARM.y,
				box(-4 - arm, 12, -2, arm, 12, 4, 40, 16, 0f) + "," + box(-4 - arm, 12, -2, arm, 12, 4, 40, 32, 0.25f));
		bone(bones, "leftArm", Attach.LEFT_ARM.x, 24 - Attach.LEFT_ARM.y,
				box(4, 12, -2, arm, 12, 4, 32, 48, 0f) + "," + box(4, 12, -2, arm, 12, 4, 48, 48, 0.25f));
		bone(bones, "rightLeg", Attach.RIGHT_LEG.x, 24 - Attach.RIGHT_LEG.y,
				box(-3.9f, 0, -2, 4, 12, 4, 0, 16, 0f) + "," + box(-3.9f, 0, -2, 4, 12, 4, 0, 32, 0.25f));
		bone(bones, "leftLeg", Attach.LEFT_LEG.x, 24 - Attach.LEFT_LEG.y,
				box(-0.1f, 0, -2, 4, 12, 4, 16, 48, 0f) + "," + box(-0.1f, 0, -2, 4, 12, 4, 0, 48, 0.25f));
		return "{\"minecraft:geometry\":[{\"description\":{\"texture_width\":64,\"texture_height\":64},\"bones\":["
				+ bones.substring(1) + "]}]}";
	}

	/** A flat cape, 10×16×1, hanging from the shoulders: the outside from (1, 1) of the 64×32 layout, the lining from (12, 1). */
	static String capeJson() {
		String faces = face("south", 1, 1, 10, 16) + "," + face("north", 12, 1, 10, 16) + "," + face("east", 0, 1, 1, 16) + ","
				+ face("west", 11, 1, 1, 16) + "," + face("up", 1, 0, 10, 1) + "," + face("down", 11, 0, 10, 1);
		return "{\"minecraft:geometry\":[{\"description\":{\"texture_width\":64,\"texture_height\":32},\"bones\":["
				+ "{\"name\":\"body\",\"pivot\":[0,24,0],\"cubes\":[{\"origin\":[-5,8,0],\"size\":[10,16,1],\"uv\":{" + faces + "}}]}]}]}";
	}

	private static void bone(StringBuilder out, String name, float pivotX, float pivotY, String cubes) {
		out.append(",{\"name\":\"").append(name).append("\",\"pivot\":[").append(pivotX).append(',').append(pivotY)
				.append(",0],\"cubes\":[").append(cubes).append("]}");
	}

	/** A box whose faces are laid out the way the game unwraps a box at texture offset (u, v). */
	private static String box(float x, float y, float z, int w, int h, int d, int u, int v, float inflate) {
		return "{\"origin\":[" + x + "," + y + "," + z + "],\"size\":[" + w + "," + h + "," + d + "],\"inflate\":" + inflate + ",\"uv\":{"
				+ face("north", u + d, v + d, w, h) + "," + face("south", u + 2 * d + w, v + d, w, h) + ","
				+ face("east", u, v + d, d, h) + "," + face("west", u + d + w, v + d, d, h) + ","
				+ face("up", u + d, v, w, d) + "," + face("down", u + d + w, v, w, d) + "}}";
	}

	private static String face(String name, int u, int v, int w, int h) {
		return "\"" + name + "\":{\"uv\":[" + u + "," + v + "],\"uv_size\":[" + w + "," + h + "]}";
	}
}
