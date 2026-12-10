package com.arcticlauncher.legacy;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.ctm.GlassPacks;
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
	public static volatile GlassPacks packs = GlassPacks.EMPTY;
	private static final boolean CONTINUITY = FabricLoader.getInstance().isModLoaded("continuity");
	private static volatile Map<Sprite, Sprite[][]> sprites = new IdentityHashMap<>();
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
		Map<Sprite, Sprite[][]> found = new IdentityHashMap<>();
		GlassPacks rules = LegacyGlassCtm.packs;
		int count = tileCount();
		for (Map.Entry<String, Sprite> e : names.entrySet()) {
			String name = e.getKey();
			if (GlassTiles.paneEdge(name)) { found.put(e.getValue(), new Sprite[0][]); continue; }
			if (!rules.acceptsSprite(name)) continue;
			int[] banks = rules.variantBanks(name);
			Sprite[][] variants = new Sprite[banks.length][];
			boolean complete = true;
			for (int bank = 0; bank < banks.length; bank++) {
				if (banks[bank] != bank) { variants[bank] = variants[banks[bank]]; continue; }
				Sprite[] tiles = variants[bank] = new Sprite[count];
				for (int i = 0; i < count; i++) {
					tiles[i] = names.get(GlassTiles.variant(name, bank * GlassTiles.COUNT + i));
					complete &= tiles[i] != null;
				}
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
		int[] banks = c.blocks.computeIfAbsent(block.getBlock(), LegacyGlassCtm::blockBanks);
		if (banks.length == 0) return;
		c.world = world; c.block = block.getBlock(); c.data = c.block.getData(block);
		c.bank = banks[banks.length == 1 ? 0 : c.data & 15];
		c.pane = (c.bank & 1) != 0;
		c.x = pos.getX(); c.y = pos.getY(); c.z = pos.getZ();
		c.checked = 0; c.connected = 0; c.faces = 0; c.viewIndex = 0; c.active = true;
		//#if DEV_SCENES
		//#if MC < 1.9
		if (GlassBordersTest.watching(pos)) GlassBordersTest.observe(pos, c.mask(Direction.DOWN) << 8 | c.mask(Direction.SOUTH));
		//#endif
		GlassFramesTest.meshing(c.x, c.y, c.z);
		//#endif
	}

	private static int[] blockBanks(Block block) {
		String id = Block.REGISTRY.getIdentifier(block).toString();
		int bank = GlassTiles.bank(id, 0);
		if (bank < 0) return new int[0];
		if (!id.equals("minecraft:stained_glass") && !id.equals("minecraft:stained_glass_pane")) return new int[]{bank};
		int[] banks = new int[16];
		for (int data = 0; data < banks.length; data++) banks[data] = GlassTiles.bank(id, data);
		return banks;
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
		int data, bank, x, y, z, checked, connected, faces, viewIndex;
		Block block;
		BlockView world;
		final BlockPos.Mutable scratch = new BlockPos.Mutable();
		final int[] masks = new int[6];
		final IdentityHashMap<Block, int[]> blocks = new IdentityHashMap<>();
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
			BakedQuad[] bank = variants.quads[context.bank];
			return bank[bank.length == 1 ? 0 : tile];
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
		Sprite[][] tiles = sprites.get(sprite);
		return tiles == null ? null : new Variants(quad, sprite, tiles);
	}

	public static final class Variants {
		final BakedQuad[][] quads;
		final boolean edge, boundary;
		final Direction direction;
		final int orientation;
		Variants(BakedQuad quad, Sprite sprite, Sprite[][] tiles) {
			direction = quad.getFace();
			edge = tiles.length == 0;
			int axis = direction == Direction.UP || direction == Direction.DOWN ? 1 : direction == Direction.NORTH || direction == Direction.SOUTH ? 2 : 0;
			float plane = coordinate(quad, 0, axis);
			boundary = Math.abs(plane) < 0.00001f || Math.abs(plane - 1) < 0.00001f;
			orientation = orientation(quad, direction);
			quads = new BakedQuad[tiles.length][];
			if (edge) return;
			Map<Sprite[], BakedQuad[]> baked = new IdentityHashMap<>();
			for (int bank = 0; bank < tiles.length; bank++) {
				quads[bank] = baked.computeIfAbsent(tiles[bank], bankTiles -> {
					BakedQuad[] variants = new BakedQuad[bankTiles.length];
					for (int i = 0; i < variants.length; i++) variants[i] = remap(quad, sprite, bankTiles[i]);
					return variants;
				});
			}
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
