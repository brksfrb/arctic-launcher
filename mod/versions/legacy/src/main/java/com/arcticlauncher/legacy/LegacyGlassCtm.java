package com.arcticlauncher.legacy;
//#if MC >= 1.8
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.ctm.GlassTiles;
import java.util.AbstractList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.world.BlockView;
import net.minecraft.client.render.model.BakedQuad;
import net.minecraft.client.texture.Sprite;

/** Terrain-only CTM context. Each meshing thread owns its scratch positions and neighbour cache. */
public final class LegacyGlassCtm {
	public static volatile com.arcticlauncher.client.ctm.GlassPacks packs = com.arcticlauncher.client.ctm.GlassPacks.EMPTY;
	private static final boolean CONTINUITY = FabricLoader.getInstance().isModLoaded("continuity");
	private static volatile Map<Sprite, Sprite[]> sprites = new IdentityHashMap<>();
	private static boolean lastEnabled = true;
	private static final ThreadLocal<Context> LOCAL = ThreadLocal.withInitial(Context::new);
	private LegacyGlassCtm() {}

	public static boolean available() { return !CONTINUITY; }
	private static volatile int atlasTileCount = GlassTiles.COUNT;
	public static int tileCount() { return atlasTileCount; }
	public static void reloading() { lastEnabled = enabled(); atlasTileCount = lastEnabled ? GlassTiles.COUNT : 1; }
	public static boolean enabled() { return available() && (ArcticClient.config() == null || ArcticClient.config().connectedGlass); }

	public static void tick() {
		// The line level (clarity of the glass texture) is part of the tiles: stitching the atlas again also rebuilds every chunk.
		if (available() && com.arcticlauncher.client.ctm.GlassLines.due(available())) { lastEnabled = enabled(); MinecraftClient.getInstance().reloadResources(); return; }
		boolean on = enabled();
		if (lastEnabled != on) {
			lastEnabled = on;
			// An atlas stitched with Connected Glass off holds only the unjoined tile: enabling it needs the tiles.
			if (on && tileCount() < GlassTiles.COUNT) { MinecraftClient.getInstance().reloadResources(); return; }
			if (MinecraftClient.getInstance().world == null) return;
			MinecraftClient.getInstance().worldRenderer.reload();
		}
	}

	public static void bind(Map<?, Sprite> atlas) {
		Map<String, Sprite> names = new java.util.HashMap<>();
		for (Map.Entry<?, Sprite> e : atlas.entrySet()) names.put(e.getKey().toString(), e.getValue());
		Map<Sprite, Sprite[]> found = new IdentityHashMap<>();
		for (Map.Entry<String, Sprite> e : names.entrySet()) {
			if (GlassTiles.paneEdge(e.getKey())) { found.put(e.getValue(), new Sprite[]{e.getValue()}); continue; }
			if (!GlassTiles.glass(e.getKey())) continue;
			Sprite[] variants = new Sprite[GlassTiles.COUNT];
			boolean complete = true;
			for (int i = 0; i < variants.length; i++) {
				variants[i] = names.get(GlassTiles.variant(e.getKey(), i < tileCount() ? i : 0));
				complete &= variants[i] != null;
			}
			if (complete) found.put(e.getValue(), variants);
		}
		sprites = found;
		ArcticLegacy.LOG.info("[startup] CTM atlas bound: {} source sprites, {} tiles per face", found.size(), tileCount());
	}

	public static void begin(BlockView world, BlockState block, BlockPos pos) {
		Context c = LOCAL.get();
		c.active = false;
		// With Connected Glass off the glass still takes our texture (lone tile, clarity applied), it just joins to nothing.
		if (c.damageDepth != 0 || !available()) return;
		c.joined = enabled();
		Integer type = c.blocks.get(block.getBlock());
		if (type == null) {
			String id = Block.REGISTRY.getIdentifier(block.getBlock()).toString();
			boolean glass = id.equals("minecraft:stained_glass") || id.equals("minecraft:stained_glass_pane") || id.equals("minecraft:glass_pane") || id.endsWith("_stained_glass_pane") || GlassTiles.glass(id);
			type = glass ? (id.endsWith("pane") ? 2 : 1) : 0;
			c.blocks.put(block.getBlock(), type);
		}
		if (type == 0) return;
		c.pane = type == 2;
		c.world = world; c.block = block.getBlock(); c.data = c.block.getData(block);
		c.x = pos.getX(); c.y = pos.getY(); c.z = pos.getZ();
		c.checked = 0; c.connected = 0; c.faces = 0; c.viewIndex = 0; c.active = true;
		//#if DEV_SCENES
		//#if MC < 1.9
		if (GlassBordersTest.watching(pos)) GlassBordersTest.observe(pos, c.mask(Direction.DOWN) << 8 | c.mask(Direction.SOUTH));
		//#endif
		GlassFramesTest.meshing(c.x, c.y, c.z);
		//#endif
	}

	/** Damage rendering shares the terrain renderer, but must retain vanilla crack textures. */
	public static void beginDamage() { LOCAL.get().damageDepth++; end(); }
	public static void endDamage() { LOCAL.get().damageDepth--; end(); }
	//#if DEV_SCENES
	/** The masks a block gets from a view: down << 8 | south. */
	static int masks(BlockView world, BlockState block, BlockPos pos) {
		begin(world, block, pos);
		Context c = LOCAL.get();
		int masks = c.active ? c.mask(Direction.DOWN) << 8 | c.mask(Direction.SOUTH) : -1;
		end();
		return masks;
	}
	//#endif

	//#if DEV_SCENES
	/** The mask one face of a block gets from a view; -1 when Connected Glass leaves the block alone. */
	static int mask(BlockView world, BlockState block, BlockPos pos, Direction face) {
		begin(world, block, pos);
		Context c = LOCAL.get();
		int mask = c.active ? c.mask(face) : -1;
		end();
		return mask;
	}
	//#endif

	public static void end() { Context c = LOCAL.get(); c.active = false; c.world = null; }

	public static List<BakedQuad> quads(List<BakedQuad> original) {
		Context c = LOCAL.get();
		if (!c.active || original.isEmpty() || original.size() > 128) return original;
		// Consumers finish each face list before asking for the next. Separate slots also cover
		// multipart models that collect several face lists before emitting their vertices.
		if (c.viewIndex == c.views.length) c.viewIndex = 0;
		QuadList list = c.views[c.viewIndex++];
		list.source = original;
		list.count = 0;
		for (int i = 0; i < original.size(); i++) {
			Variants variants = ((GlassQuad) (Object) original.get(i)).arctic$ctm();
			if (!c.hide(variants)) list.indices[list.count++] = i;
		}
		return list;
	}

	/** A meshing view that knows which of its chunk columns the server has not sent yet. */
	public interface Chunks { boolean arctic$missing(int chunkX, int chunkZ); }

	private static final class Context {
		boolean active, pane, joined;
		int damageDepth;
		int data, x, y, z, checked, connected, faces, viewIndex;
		Block block;
		BlockView world;
		final BlockPos.Mutable scratch = new BlockPos.Mutable();
		final int[] masks = new int[6];
		final IdentityHashMap<Block, Integer> blocks = new IdentityHashMap<>();
		final QuadList[] views = new QuadList[32];
		Context() { for (int i = 0; i < views.length; i++) views[i] = new QuadList(this); }
		boolean same(int dx, int dy, int dz) {
			int bit = 1 << ((dy + 1) * 9 + (dz + 1) * 3 + dx + 1);
			if ((checked & bit) == 0) {
				scratch.setPosition(x + dx, y + dy, z + dz);
				BlockState other = world.getBlockState(scratch);
				if (other.getBlock() == block && block.getData(other) == data) connected |= bit;
				checked |= bit;
			}
			return (connected & bit) != 0;
		}
		/** Same glass, or a chunk that has not arrived yet: its load rebuilds this section with what is really there. */
		boolean joins(int dx, int dy, int dz) {
			return same(dx, dy, dz) || (dx != 0 || dz != 0) && GlassTiles.crossesChunk(x, z, dx, dz)
					&& world instanceof Chunks && ((Chunks) world).arctic$missing((x + dx) >> 4, (z + dz) >> 4);
		}
		boolean hide(Variants variants) {
			if (!joined || !pane || variants == null || !variants.edge || !variants.boundary) return false;
			Direction face = variants.direction;
			return same(face == Direction.EAST ? 1 : face == Direction.WEST ? -1 : 0,
					face == Direction.UP ? 1 : face == Direction.DOWN ? -1 : 0,
					face == Direction.SOUTH ? 1 : face == Direction.NORTH ? -1 : 0);
		}
		int mask(Direction face) {
			int index = face.ordinal();
			if ((faces & (1 << index)) != 0) return masks[index];
			if (!joined) { faces |= 1 << index; return masks[index] = 0; }
			// Face-local right and bottom in vanilla's UV orientation.
			int rx = 0, rz = 0, by = -1, bz = 0;
			switch (face) {
				case NORTH: rx = -1; break;
				case SOUTH: rx = 1; break;
				case WEST: rz = 1; break;
				case EAST: rz = -1; break;
				case UP: rx = 1; by = 0; bz = 1; break;
				case DOWN: rx = 1; by = 0; bz = -1; break;
			}
			int mask = 0;
			if (joins(-rx, 0, -rz)) mask |= 1;
			if (joins(0, by, bz)) mask |= 4;
			if (joins(rx, 0, rz)) mask |= 16;
			if (joins(0, -by, -bz)) mask |= 64;
			if ((mask & 5) == 5 && joins(-rx, by, -rz + bz)) mask |= 2;
			if ((mask & 20) == 20 && joins(rx, by, rz + bz)) mask |= 8;
			if ((mask & 80) == 80 && joins(rx, -by, rz - bz)) mask |= 32;
			if ((mask & 65) == 65 && joins(-rx, -by, -rz - bz)) mask |= 128;
			faces |= 1 << index;
			//#if DEV_SCENES
			GlassFramesTest.observe(x, y, z, index, mask);
			//#endif
			return masks[index] = mask;
		}
	}

	private static final class QuadList extends AbstractList<BakedQuad> implements RandomAccess {
		final Context context;
		List<BakedQuad> source;
		int count;
		final int[] indices = new int[128];
		QuadList(Context context) { this.context = context; }
		@Override public int size() { return count; }
		@Override public BakedQuad get(int index) {
			BakedQuad quad = source.get(indices[index]);
			Variants variants = ((GlassQuad) (Object) quad).arctic$ctm();
			if (variants == null || variants.edge) return quad;
			int tile = GlassTiles.index(GlassTiles.orient(context.mask(variants.direction), variants.orientation));
			return variants.quads[tile];
		}
	}

	private static Sprite spriteOf(BakedQuad quad) {
		//#if MC >= 1.9
		return quad.method_12351();
		//#else
		int[] data = quad.getVertexData();
		int stride = data.length / 4;
		float u = 0, v = 0;
		for (int i = 0; i < 4; i++) {
			u += Float.intBitsToFloat(data[i * stride + 4]) * 0.25f;
			v += Float.intBitsToFloat(data[i * stride + 5]) * 0.25f;
		}
		for (Sprite sprite : sprites.keySet()) {
			if (u >= sprite.getMinU() && u <= sprite.getMaxU() && v >= sprite.getMinV() && v <= sprite.getMaxV()) return sprite;
		}
		return null;
		//#endif
	}

	/** Called while models bake, after their atlas is stitched. Selection never allocates. */
	public static Variants prepare(BakedQuad quad) {
		// Called from BakedQuad's constructor, before subclass fields are initialized.
		// Forge's UnpackedBakedQuad overrides getVertexData(); even reading its UVs here
		// would crash. Leave all subclass quads (including damage overlays) unchanged.
		if (quad.getClass() != BakedQuad.class) return null;
		if (!available() || sprites.isEmpty()) return null;
		Sprite sprite = spriteOf(quad);
		Sprite[] tiles = sprites.get(sprite);
		return tiles == null ? null : new Variants(quad, sprite, tiles);
	}

	public static final class Variants {
		final BakedQuad[] quads;
		final boolean edge, boundary;
		final Direction direction;
		final int orientation;
		Variants(BakedQuad quad, Sprite sprite, Sprite[] tiles) {
			direction = quad.getFace();
			edge = tiles.length == 1;
			int axis = direction == Direction.UP || direction == Direction.DOWN ? 1 : direction == Direction.NORTH || direction == Direction.SOUTH ? 2 : 0;
			float plane = coordinate(quad, 0, axis);
			boundary = Math.abs(plane) < 0.00001f || Math.abs(plane - 1) < 0.00001f;
			orientation = orientation(quad, direction);
			if (edge) { quads = new BakedQuad[]{quad}; return; }
			quads = new BakedQuad[GlassTiles.COUNT];
			for (int i = 0; i < quads.length; i++) quads[i] = remap(quad, sprite, tiles[i]);
		}
	}

	private static int orientation(BakedQuad quad, Direction face) {
		int u = 2, v = 1;
		for (int i = 0; i < 4; i++) {
			int j = (i + 1) & 3;
			float du = coordinate(quad, j, 3) - coordinate(quad, i, 3);
			float dv = coordinate(quad, j, 4) - coordinate(quad, i, 4);
			float dx = coordinate(quad, j, 0) - coordinate(quad, i, 0);
			float dy = coordinate(quad, j, 1) - coordinate(quad, i, 1);
			float dz = coordinate(quad, j, 2) - coordinate(quad, i, 2);
			float right = face == Direction.NORTH ? -dx : face == Direction.WEST ? dz : face == Direction.EAST ? -dz : dx;
			float bottom = face == Direction.UP ? dz : face == Direction.DOWN ? -dz : -dy;
			if (Math.abs(du) > Math.abs(dv) * 100 + 0.000001f) u = axis(right / du, bottom / du);
			if (Math.abs(dv) > Math.abs(du) * 100 + 0.000001f) v = axis(right / dv, bottom / dv);
		}
		return u | (v << 2);
	}
	private static int axis(float right, float bottom) {
		return Math.abs(right) > Math.abs(bottom) ? (right > 0 ? 2 : 0) : (bottom > 0 ? 1 : 3);
	}
	private static float coordinate(BakedQuad quad, int vertex, int coordinate) {
		int[] data = quad.getVertexData();
		return Float.intBitsToFloat(data[vertex * (data.length / 4) + (coordinate < 3 ? coordinate : coordinate + 1)]);
	}

	private static float u(float value, Sprite from, Sprite to) {
		return to.getMinU() + (value - from.getMinU()) * (to.getMaxU() - to.getMinU()) / (from.getMaxU() - from.getMinU());
	}
	private static float v(float value, Sprite from, Sprite to) {
		return to.getMinV() + (value - from.getMinV()) * (to.getMaxV() - to.getMinV()) / (from.getMaxV() - from.getMinV());
	}
	private static BakedQuad remap(BakedQuad quad, Sprite from, Sprite to) {
		int[] data = quad.getVertexData().clone();
		int stride = data.length / 4;
		for (int i = 0; i < 4; i++) {
			data[i * stride + 4] = Float.floatToRawIntBits(u(Float.intBitsToFloat(data[i * stride + 4]), from, to));
			data[i * stride + 5] = Float.floatToRawIntBits(v(Float.intBitsToFloat(data[i * stride + 5]), from, to));
		}
		//#if MC >= 1.9
		return new BakedQuad(data, quad.getColorIndex(), quad.getFace(), to);
		//#else
		return new BakedQuad(data, quad.getColorIndex(), quad.getFace());
		//#endif
	}
}
//#else
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.ctm.GlassTiles;
import java.util.IdentityHashMap;
import java.util.Map;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.Block;
import net.minecraft.block.GlassBlock;
import net.minecraft.block.PaneBlock;
import net.minecraft.block.StainedGlassBlock;
import net.minecraft.block.material.Material;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.Texture;
import net.minecraft.client.render.Tessellator;
import net.minecraft.client.texture.Sprite;
import net.minecraft.world.BlockView;

/**
 * Connected glass on 1.7.10, which has no baked models: the block renderer asks a glass block for its texture face
 * by face, and draws a glass pane's sheet from one texture with its own vertices. The glass textures get their 47
 * tiles in the block atlas as on 1.8; a glass face is given the tile its neighbours call for, and a pane's sheet
 * vertices are moved onto it. The tile is chosen in the directions the renderer lays the texture out in, so no
 * orientation step is needed.
 */
public final class LegacyGlassCtm {
	public static volatile com.arcticlauncher.client.ctm.GlassPacks packs = com.arcticlauncher.client.ctm.GlassPacks.EMPTY;
	private static final boolean CONTINUITY = FabricLoader.getInstance().isModLoaded("continuity");
	private static volatile Map<Sprite, Sprite[]> sprites = new IdentityHashMap<>();
	private static boolean lastEnabled = true;
	private static final ThreadLocal<Context> LOCAL = ThreadLocal.withInitial(Context::new);
	/** Per block side (0 down, 1 up, 2 north, 3 south, 4 west, 5 east): where the texture's u and v grow, {ux, uy, uz, vx, vy, vz}. */
	static final int[][] SIDES = {
			{1, 0, 0, 0, 0, 1}, {1, 0, 0, 0, 0, 1}, {-1, 0, 0, 0, -1, 0}, {1, 0, 0, 0, -1, 0}, {0, 0, 1, 0, -1, 0}, {0, 0, -1, 0, -1, 0}};
	private LegacyGlassCtm() {}

	public static boolean available() { return !CONTINUITY; }
	private static volatile int atlasTileCount = GlassTiles.COUNT;
	public static int tileCount() { return atlasTileCount; }
	public static void reloading() { lastEnabled = enabled(); atlasTileCount = lastEnabled ? GlassTiles.COUNT : 1; }
	public static boolean enabled() { return available() && (ArcticClient.config() == null || ArcticClient.config().connectedGlass); }

	public static void tick() {
		// The line level (clarity of the glass texture) is part of the tiles: stitching the atlas again also rebuilds every chunk.
		if (available() && com.arcticlauncher.client.ctm.GlassLines.due(available())) { lastEnabled = enabled(); MinecraftClient.getInstance().reloadResources(); return; }
		boolean on = enabled();
		if (lastEnabled != on) {
			lastEnabled = on;
			// An atlas stitched with Connected Glass off holds only the unjoined tile: enabling it needs the tiles.
			if (on && tileCount() < GlassTiles.COUNT) { MinecraftClient.getInstance().reloadResources(); return; }
			if (MinecraftClient.getInstance().world == null) return;
			MinecraftClient.getInstance().worldRenderer.reload();
		}
	}

	/** 1.7.10's block textures have bare names ("glass_red"); the shared rules know them as "minecraft:glass_red". */
	public static String id(String spriteName) { return spriteName.indexOf(':') < 0 ? "minecraft:" + spriteName : spriteName; }

	public static void bind(Map<?, Sprite> atlas) {
		Map<String, Sprite> names = new java.util.HashMap<>();
		for (Map.Entry<?, Sprite> e : atlas.entrySet()) names.put(id(e.getKey().toString()), e.getValue());
		Map<Sprite, Sprite[]> found = new IdentityHashMap<>();
		for (Map.Entry<String, Sprite> e : names.entrySet()) {
			if (GlassTiles.paneEdge(e.getKey())) { found.put(e.getValue(), new Sprite[]{e.getValue()}); continue; }
			if (!GlassTiles.glass(e.getKey())) continue;
			Sprite[] variants = new Sprite[GlassTiles.COUNT];
			boolean complete = true;
			for (int i = 0; i < variants.length; i++) {
				variants[i] = names.get(GlassTiles.variant(e.getKey(), i < tileCount() ? i : 0));
				complete &= variants[i] != null;
			}
			if (complete) found.put(e.getValue(), variants);
		}
		sprites = found;
		ArcticLegacy.LOG.info("[startup] CTM atlas bound: {} source sprites, {} tiles per face", found.size(), tileCount());
	}

	/** A glass block's face texture, as the block renderer asks for it with the block's position: the joined tile. */
	public static Texture face(BlockView world, Block block, int x, int y, int z, int side, Texture original) {
		if (world == null || side < 0 || side > 5 || !(block instanceof GlassBlock || block instanceof StainedGlassBlock)) return original;
		Sprite[] tiles = tiles(original);
		if (tiles == null) return original;
		Context c = LOCAL.get();
		c.at(world, block, x, y, z);
		int[] d = SIDES[side];
		Sprite tile = tiles[GlassTiles.index(enabled() ? mask(c, d[0], d[1], d[2], d[3], d[4], d[5]) : 0)];
		c.world = null;
		return tile;
	}

	private static Sprite[] tiles(Texture texture) {
		if (!(texture instanceof Sprite) || !available()) return null;
		Sprite[] tiles = sprites.get(texture);
		return tiles == null || tiles.length == 1 ? null : tiles;
	}

	/** A glass pane is about to be drawn with its own texture (not as a breaking overlay). */
	public static void beginPane(BlockView world, Block block, int x, int y, int z) {
		Context c = LOCAL.get();
		c.pane = null;
		c.queued = 0;
		if (world == null || !(block instanceof PaneBlock) || block.getMaterial() != Material.GLASS) return;
		// The texture the renderer takes for the sheet (a stained pane turns its data into the color itself).
		Texture sheet = block.getTexture(0, world.getBlockData(x, y, z));
		Sprite[] tiles = tiles(sheet);
		if (tiles == null) return;
		c.at(world, block, x, y, z);
		c.sheet = (Sprite) sheet;
		c.pane = tiles;
	}

	/** One of the pane's vertices: each quad is held until it is complete, then drawn (a sheet with its joined tile). */
	public static void paneVertex(Tessellator t, double x, double y, double z, double u, double v) {
		Context c = LOCAL.get();
		if (c.pane == null) { t.vertex(x, y, z, u, v); return; }
		double[] q = c.quad[c.queued++];
		q[0] = x; q[1] = y; q[2] = z; q[3] = u; q[4] = v;
		if (c.queued == 4) flush(t, c);
	}

	public static void endPane(Tessellator t) {
		Context c = LOCAL.get();
		if (c.pane != null) {
			for (int i = 0; i < c.queued; i++) t.vertex(c.quad[i][0], c.quad[i][1], c.quad[i][2], c.quad[i][3], c.quad[i][4]);
		}
		c.pane = null;
		c.queued = 0;
		c.world = null;
	}

	private static void flush(Tessellator t, Context c) {
		double[][] q = c.quad;
		c.queued = 0;
		Sprite to = sheetTile(c, q);
		Sprite from = c.sheet;
		for (int i = 0; i < 4; i++) {
			double u = q[i][3], v = q[i][4];
			if (to != null) {
				u = remap(u, from.getMinU(), from.getMaxU(), to.getMinU(), to.getMaxU());
				v = remap(v, from.getMinV(), from.getMaxV(), to.getMinV(), to.getMaxV());
			}
			t.vertex(q[i][0], q[i][1], q[i][2], u, v);
		}
	}

	/** The tile for one of the pane's quads, or null to leave the quad as it is (the narrow ends, the top strip). */
	private static Sprite sheetTile(Context c, double[][] q) {
		Sprite s = c.sheet;
		float e = 1e-5f;
		for (double[] p : q) {
			if (p[3] < s.getMinU() - e || p[3] > s.getMaxU() + e || p[4] < s.getMinV() - e || p[4] > s.getMaxV() + e) return null;
		}
		int along = sheetAxis(q);
		if (along < 0) return null;
		int[] d = sheetDirections(q, along);
		if (d == null) return null;
		int mask = enabled() ? mask(c, d[0], d[1], d[2], d[3], d[4], d[5]) : 0;
		return c.pane[GlassTiles.index(mask)];
	}

	/**
	 * The horizontal axis (0 x, 2 z) an upright sheet quad runs along, or -1: a sheet stands with z (or x) constant
	 * and is at least half a block wide (the narrow ends of a pane are an eighth).
	 */
	static int sheetAxis(double[][] q) {
		boolean alongX = flat(q, 2), alongZ = flat(q, 0);
		if (alongX == alongZ) return -1;
		int h = alongX ? 0 : 2;
		double min = q[0][h], max = q[0][h];
		for (double[] p : q) { min = Math.min(min, p[h]); max = Math.max(max, p[h]); }
		return max - min < 0.4 ? -1 : h;
	}

	/** Where a sheet quad's u and v grow, {ux, uy, uz, vx, vy, vz}, from its vertices; null if it does not say. */
	static int[] sheetDirections(double[][] q, int along) {
		int us = 0, vs = 0;
		for (int i = 0; i < 4; i++) {
			double[] a = q[i], b = q[(i + 1) & 3];
			if (us == 0 && Math.abs(b[along] - a[along]) > 1e-4 && Math.abs(b[3] - a[3]) > 1e-9) us = (b[3] - a[3]) / (b[along] - a[along]) > 0 ? 1 : -1;
			if (vs == 0 && Math.abs(b[1] - a[1]) > 1e-4 && Math.abs(b[4] - a[4]) > 1e-9) vs = (b[4] - a[4]) / (b[1] - a[1]) > 0 ? 1 : -1;
		}
		if (us == 0 || vs == 0) return null;
		return new int[] {along == 0 ? us : 0, 0, along == 2 ? us : 0, 0, vs, 0};
	}

	private static boolean flat(double[][] q, int axis) {
		for (double[] p : q) if (Math.abs(p[axis] - q[0][axis]) > 1e-4) return false;
		return true;
	}

	static double remap(double value, float fromMin, float fromMax, float toMin, float toMax) {
		return toMin + (value - fromMin) * (toMax - toMin) / (fromMax - fromMin);
	}

	/** Whether the neighbour at an offset joins this glass. */
	interface Neighbours { boolean joins(int dx, int dy, int dz); }

	/**
	 * The 8-neighbour mask (GlassTiles' bits, clockwise from W: W, SW, S, SE, E, NE, N, NW) of a face whose texture
	 * grows rightwards along (ux, uy, uz) and downwards along (vx, vy, vz).
	 */
	static int mask(Neighbours n, int ux, int uy, int uz, int vx, int vy, int vz) {
		int mask = 0;
		if (n.joins(-ux, -uy, -uz)) mask |= 1;
		if (n.joins(vx, vy, vz)) mask |= 4;
		if (n.joins(ux, uy, uz)) mask |= 16;
		if (n.joins(-vx, -vy, -vz)) mask |= 64;
		if ((mask & 5) == 5 && n.joins(vx - ux, vy - uy, vz - uz)) mask |= 2;
		if ((mask & 20) == 20 && n.joins(ux + vx, uy + vy, uz + vz)) mask |= 8;
		if ((mask & 80) == 80 && n.joins(ux - vx, uy - vy, uz - vz)) mask |= 32;
		if ((mask & 65) == 65 && n.joins(-ux - vx, -uy - vy, -uz - vz)) mask |= 128;
		return mask;
	}

	/** A meshing view that knows which of its chunk columns the server has not sent yet. */
	public interface Chunks { boolean arctic$missing(int chunkX, int chunkZ); }

	private static final class Context implements Neighbours {
		BlockView world;
		Block block;
		int data, x, y, z;
		Sprite sheet;
		Sprite[] pane;
		int queued;
		final double[][] quad = new double[4][5];
		void at(BlockView world, Block block, int x, int y, int z) {
			this.world = world; this.block = block; this.x = x; this.y = y; this.z = z;
			data = world.getBlockData(x, y, z);
		}
		/** Same glass, or a chunk that has not arrived yet: its load rebuilds this section with what is really there. */
		@Override public boolean joins(int dx, int dy, int dz) {
			if (world.getBlock(x + dx, y + dy, z + dz) == block && world.getBlockData(x + dx, y + dy, z + dz) == data) return true;
			return (dx != 0 || dz != 0) && GlassTiles.crossesChunk(x, z, dx, dz)
					&& world instanceof Chunks && ((Chunks) world).arctic$missing((x + dx) >> 4, (z + dz) >> 4);
		}
	}
}
//#endif
