package com.arcticlauncher.client.feature;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Pure-Java converter from Litematica {@code .litematic} (GZIP NBT) to Sponge Schematic v2
 * ({@code .schem}, GZIP NBT) so servers supporting {@code arctic:schem} / WorldEdit / FAWE can
 * paste {@code .litematic} files without server-side changes.
 */
public final class LitematicToSchem {
	private static final int MAX_DIM = 32_767;
	private static final long MAX_VOLUME = 16_777_216L;
	private static final int DEFAULT_DATA_VERSION = 3953; // MC 1.21

	private static final int TAG_END = 0;
	private static final int TAG_BYTE = 1;
	private static final int TAG_SHORT = 2;
	private static final int TAG_INT = 3;
	private static final int TAG_LONG = 4;
	private static final int TAG_FLOAT = 5;
	private static final int TAG_DOUBLE = 6;
	private static final int TAG_BYTE_ARRAY = 7;
	private static final int TAG_STRING = 8;
	private static final int TAG_LIST = 9;
	private static final int TAG_COMPOUND = 10;
	private static final int TAG_INT_ARRAY = 11;
	private static final int TAG_LONG_ARRAY = 12;

	private LitematicToSchem() {}

	/** Converts raw {@code .litematic} bytes into Sponge v2 {@code .schem} bytes. */
	public static byte[] convert(byte[] litematicBytes) throws IOException {
		if (litematicBytes == null || litematicBytes.length < 4) {
			throw new IOException("Empty or invalid .litematic file");
		}
		CompoundTag root = readNbt(litematicBytes);
		CompoundTag regions = root.getCompound("Regions");
		if (regions == null || regions.entries.isEmpty()) {
			throw new IOException("No regions found in .litematic file");
		}
		int dataVersion = root.getInt("MinecraftDataVersion", DEFAULT_DATA_VERSION);

		int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
		int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;

		List<RegionData> parsedRegions = new ArrayList<>();
		for (Map.Entry<String, Tag> entry : regions.entries.entrySet()) {
			if (!(entry.getValue() instanceof CompoundTag)) continue;
			CompoundTag reg = (CompoundTag) entry.getValue();
			CompoundTag pos = reg.getCompound("Position");
			CompoundTag size = reg.getCompound("Size");
			if (pos == null || size == null) continue;
			int px = pos.getInt("x", 0), py = pos.getInt("y", 0), pz = pos.getInt("z", 0);
			int sx = size.getInt("x", 0), sy = size.getInt("y", 0), sz = size.getInt("z", 0);
			int ax = Math.abs(sx), ay = Math.abs(sy), az = Math.abs(sz);
			if (ax == 0 || ay == 0 || az == 0) continue;

			int rMinX = sx < 0 ? px + sx + 1 : px;
			int rMinY = sy < 0 ? py + sy + 1 : py;
			int rMinZ = sz < 0 ? pz + sz + 1 : pz;
			minX = Math.min(minX, rMinX);
			minY = Math.min(minY, rMinY);
			minZ = Math.min(minZ, rMinZ);
			maxX = Math.max(maxX, rMinX + ax - 1);
			maxY = Math.max(maxY, rMinY + ay - 1);
			maxZ = Math.max(maxZ, rMinZ + az - 1);

			parsedRegions.add(new RegionData(reg, rMinX, rMinY, rMinZ, ax, ay, az));
		}

		if (parsedRegions.isEmpty()) {
			throw new IOException("No non-empty regions in .litematic file");
		}
		int width = maxX - minX + 1;
		int height = maxY - minY + 1;
		int length = maxZ - minZ + 1;
		if (width <= 0 || height <= 0 || length <= 0 || width > MAX_DIM || height > MAX_DIM || length > MAX_DIM) {
			throw new IOException("Schematic dimensions out of range: " + width + "x" + height + "x" + length);
		}
		long volume = (long) width * (long) height * (long) length;
		if (volume > MAX_VOLUME) {
			throw new IOException("Schematic too large (" + volume + " blocks)");
		}

		Map<String, Integer> globalPalette = new LinkedHashMap<>();
		globalPalette.put("minecraft:air", 0);
		int[] blocks = new int[(int) volume];
		List<Tag> blockEntities = new ArrayList<>();

		for (RegionData r : parsedRegions) {
			ListTag paletteTag = r.tag.getList("BlockStatePalette");
			long[] states = r.tag.getLongArray("BlockStates");
			if (paletteTag == null || paletteTag.items.isEmpty() || states == null) continue;

			int[] localToGlobal = new int[paletteTag.items.size()];
			for (int i = 0; i < paletteTag.items.size(); i++) {
				Tag t = paletteTag.items.get(i);
				String stateStr = (t instanceof CompoundTag) ? formatBlockState((CompoundTag) t) : "minecraft:air";
				Integer gid = globalPalette.get(stateStr);
				if (gid == null) {
					gid = globalPalette.size();
					globalPalette.put(stateStr, gid);
				}
				localToGlobal[i] = gid;
			}

			int bitsPerEntry = Math.max(2, 32 - Integer.numberOfLeadingZeros(paletteTag.items.size() - 1));
			long mask = (1L << bitsPerEntry) - 1L;
			int ox = r.minX - minX;
			int oy = r.minY - minY;
			int oz = r.minZ - minZ;

			long idx = 0;
			for (int y = 0; y < r.sy; y++) {
				int gy = oy + y;
				for (int z = 0; z < r.sz; z++) {
					int gz = oz + z;
					int rowBase = (gy * length + gz) * width + ox;
					for (int x = 0; x < r.sx; x++, idx++) {
						int localId = unpackBits(states, idx, bitsPerEntry, mask);
						if (localId < 0 || localId >= localToGlobal.length) continue;
						int gid = localToGlobal[localId];
						if (gid != 0) {
							blocks[rowBase + x] = gid;
						}
					}
				}
			}

			ListTag tiles = r.tag.getList("TileEntities");
			if (tiles != null) {
				for (Tag t : tiles.items) {
					if (!(t instanceof CompoundTag)) continue;
					CompoundTag src = (CompoundTag) t;
					CompoundTag dst = new CompoundTag();
					int tx = src.getInt("x", 0) + ox;
					int ty = src.getInt("y", 0) + oy;
					int tz = src.getInt("z", 0) + oz;
					dst.entries.put("Pos", new IntArrayTag(new int[] { tx, ty, tz }));
					String id = src.getString("id");
					if (id != null) {
						dst.entries.put("Id", new StringTag(id));
					}
					for (Map.Entry<String, Tag> kv : src.entries.entrySet()) {
						String k = kv.getKey();
						if ("x".equals(k) || "y".equals(k) || "z".equals(k) || "id".equals(k)) continue;
						dst.entries.put(k, kv.getValue());
					}
					blockEntities.add(dst);
				}
			}
		}

		// VarInt-encode BlockData
		ByteArrayOutputStream blockData = new ByteArrayOutputStream(blocks.length);
		for (int b : blocks) {
			int v = b;
			while ((v & ~0x7F) != 0) {
				blockData.write((v & 0x7F) | 0x80);
				v >>>= 7;
			}
			blockData.write(v);
		}

		CompoundTag paletteOut = new CompoundTag();
		for (Map.Entry<String, Integer> kv : globalPalette.entrySet()) {
			paletteOut.entries.put(kv.getKey(), new IntTag(kv.getValue()));
		}

		CompoundTag schem = new CompoundTag();
		schem.entries.put("Version", new IntTag(2));
		schem.entries.put("DataVersion", new IntTag(dataVersion));
		schem.entries.put("Width", new ShortTag((short) width));
		schem.entries.put("Height", new ShortTag((short) height));
		schem.entries.put("Length", new ShortTag((short) length));
		schem.entries.put("Offset", new IntArrayTag(new int[] { minX, minY, minZ }));
		schem.entries.put("PaletteMax", new IntTag(globalPalette.size()));
		schem.entries.put("Palette", paletteOut);
		schem.entries.put("BlockData", new ByteArrayTag(blockData.toByteArray()));
		if (!blockEntities.isEmpty()) {
			schem.entries.put("BlockEntities", new ListTag(TAG_COMPOUND, blockEntities));
		}

		return writeNbt("Schematic", schem);
	}

	private static int unpackBits(long[] states, long index, int bitsPerEntry, long mask) {
		long startBit = index * bitsPerEntry;
		int startLong = (int) (startBit >>> 6);
		int bitOffset = (int) (startBit & 63L);
		if (startLong >= states.length) return 0;
		long value = states[startLong] >>> bitOffset;
		if (bitOffset + bitsPerEntry > 64 && startLong + 1 < states.length) {
			value |= states[startLong + 1] << (64 - bitOffset);
		}
		return (int) (value & mask);
	}

	private static String formatBlockState(CompoundTag state) {
		String name = state.getString("Name");
		if (name == null || name.isEmpty()) return "minecraft:air";
		CompoundTag props = state.getCompound("Properties");
		if (props == null || props.entries.isEmpty()) return name;
		TreeMap<String, String> sorted = new TreeMap<>();
		for (Map.Entry<String, Tag> kv : props.entries.entrySet()) {
			if (kv.getValue() instanceof StringTag) {
				sorted.put(kv.getKey(), ((StringTag) kv.getValue()).value);
			}
		}
		if (sorted.isEmpty()) return name;
		StringBuilder sb = new StringBuilder(name).append('[');
		boolean first = true;
		for (Map.Entry<String, String> kv : sorted.entrySet()) {
			if (!first) sb.append(',');
			first = false;
			sb.append(kv.getKey()).append('=').append(kv.getValue());
		}
		return sb.append(']').toString();
	}

	private static final class RegionData {
		final CompoundTag tag;
		final int minX, minY, minZ, sx, sy, sz;

		RegionData(CompoundTag tag, int minX, int minY, int minZ, int sx, int sy, int sz) {
			this.tag = tag;
			this.minX = minX;
			this.minY = minY;
			this.minZ = minZ;
			this.sx = sx;
			this.sy = sy;
			this.sz = sz;
		}
	}

	// ---- Minimal GZIP NBT reader & writer ----

	static CompoundTag readNbt(byte[] bytes) throws IOException {
		boolean gzip = bytes.length >= 2 && (bytes[0] & 0xFF) == 0x1F && (bytes[1] & 0xFF) == 0x8B;
		try (DataInputStream in = new DataInputStream(new BufferedInputStream(
				gzip ? new GZIPInputStream(new ByteArrayInputStream(bytes)) : new ByteArrayInputStream(bytes)))) {
			int type = in.readUnsignedByte();
			if (type != TAG_COMPOUND) {
				throw new IOException("Expected root NBT CompoundTag, got " + type);
			}
			readString(in); // root name
			return (CompoundTag) readPayload(in, TAG_COMPOUND, 0);
		}
	}

	static byte[] writeNbt(String rootName, CompoundTag root) throws IOException {
		ByteArrayOutputStream baos = new ByteArrayOutputStream();
		try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(baos))) {
			out.writeByte(TAG_COMPOUND);
			writeString(out, rootName);
			writePayload(out, root);
		}
		return baos.toByteArray();
	}

	private static Tag readPayload(DataInputStream in, int type, int depth) throws IOException {
		if (depth > 128) throw new IOException("NBT nesting too deep");
		switch (type) {
			case TAG_BYTE: return new ByteTag(in.readByte());
			case TAG_SHORT: return new ShortTag(in.readShort());
			case TAG_INT: return new IntTag(in.readInt());
			case TAG_LONG: return new LongTag(in.readLong());
			case TAG_FLOAT: return new FloatTag(in.readFloat());
			case TAG_DOUBLE: return new DoubleTag(in.readDouble());
			case TAG_BYTE_ARRAY: {
				int len = in.readInt();
				if (len < 0 || len > 32_000_000) throw new IOException("Invalid byte array length: " + len);
				byte[] b = new byte[len];
				in.readFully(b);
				return new ByteArrayTag(b);
			}
			case TAG_STRING: return new StringTag(readString(in));
			case TAG_LIST: {
				int elemType = in.readUnsignedByte();
				int len = in.readInt();
				if (len < 0 || len > 4_000_000) throw new IOException("Invalid list length: " + len);
				List<Tag> items = new ArrayList<>(Math.min(len, 1024));
				for (int i = 0; i < len; i++) {
					items.add(readPayload(in, elemType, depth + 1));
				}
				return new ListTag(elemType, items);
			}
			case TAG_COMPOUND: {
				CompoundTag c = new CompoundTag();
				while (true) {
					int t = in.readUnsignedByte();
					if (t == TAG_END) break;
					String name = readString(in);
					c.entries.put(name, readPayload(in, t, depth + 1));
				}
				return c;
			}
			case TAG_INT_ARRAY: {
				int len = in.readInt();
				if (len < 0 || len > 8_000_000) throw new IOException("Invalid int array length: " + len);
				int[] a = new int[len];
				for (int i = 0; i < len; i++) a[i] = in.readInt();
				return new IntArrayTag(a);
			}
			case TAG_LONG_ARRAY: {
				int len = in.readInt();
				if (len < 0 || len > 8_000_000) throw new IOException("Invalid long array length: " + len);
				long[] a = new long[len];
				for (int i = 0; i < len; i++) a[i] = in.readLong();
				return new LongArrayTag(a);
			}
			default:
				throw new IOException("Unknown NBT tag type: " + type);
		}
	}

	private static void writePayload(DataOutputStream out, Tag tag) throws IOException {
		switch (tag.type()) {
			case TAG_BYTE: out.writeByte(((ByteTag) tag).value); break;
			case TAG_SHORT: out.writeShort(((ShortTag) tag).value); break;
			case TAG_INT: out.writeInt(((IntTag) tag).value); break;
			case TAG_LONG: out.writeLong(((LongTag) tag).value); break;
			case TAG_FLOAT: out.writeFloat(((FloatTag) tag).value); break;
			case TAG_DOUBLE: out.writeDouble(((DoubleTag) tag).value); break;
			case TAG_BYTE_ARRAY: {
				byte[] b = ((ByteArrayTag) tag).value;
				out.writeInt(b.length);
				out.write(b);
				break;
			}
			case TAG_STRING: writeString(out, ((StringTag) tag).value); break;
			case TAG_LIST: {
				ListTag l = (ListTag) tag;
				out.writeByte(l.elemType);
				out.writeInt(l.items.size());
				for (Tag item : l.items) writePayload(out, item);
				break;
			}
			case TAG_COMPOUND: {
				CompoundTag c = (CompoundTag) tag;
				for (Map.Entry<String, Tag> kv : c.entries.entrySet()) {
					out.writeByte(kv.getValue().type());
					writeString(out, kv.getKey());
					writePayload(out, kv.getValue());
				}
				out.writeByte(TAG_END);
				break;
			}
			case TAG_INT_ARRAY: {
				int[] a = ((IntArrayTag) tag).value;
				out.writeInt(a.length);
				for (int v : a) out.writeInt(v);
				break;
			}
			case TAG_LONG_ARRAY: {
				long[] a = ((LongArrayTag) tag).value;
				out.writeInt(a.length);
				for (long v : a) out.writeLong(v);
				break;
			}
			default:
				throw new IOException("Unsupported NBT tag type: " + tag.type());
		}
	}

	private static String readString(DataInputStream in) throws IOException {
		int len = in.readUnsignedShort();
		byte[] b = new byte[len];
		in.readFully(b);
		return new String(b, StandardCharsets.UTF_8);
	}

	private static void writeString(DataOutputStream out, String s) throws IOException {
		byte[] b = s.getBytes(StandardCharsets.UTF_8);
		out.writeShort(b.length);
		out.write(b);
	}

	interface Tag { int type(); }
	static final class ByteTag implements Tag { final byte value; ByteTag(byte v) { value = v; } public int type() { return TAG_BYTE; } }
	static final class ShortTag implements Tag { final short value; ShortTag(short v) { value = v; } public int type() { return TAG_SHORT; } }
	static final class IntTag implements Tag { final int value; IntTag(int v) { value = v; } public int type() { return TAG_INT; } }
	static final class LongTag implements Tag { final long value; LongTag(long v) { value = v; } public int type() { return TAG_LONG; } }
	static final class FloatTag implements Tag { final float value; FloatTag(float v) { value = v; } public int type() { return TAG_FLOAT; } }
	static final class DoubleTag implements Tag { final double value; DoubleTag(double v) { value = v; } public int type() { return TAG_DOUBLE; } }
	static final class ByteArrayTag implements Tag { final byte[] value; ByteArrayTag(byte[] v) { value = v; } public int type() { return TAG_BYTE_ARRAY; } }
	static final class StringTag implements Tag { final String value; StringTag(String v) { value = v; } public int type() { return TAG_STRING; } }
	static final class IntArrayTag implements Tag { final int[] value; IntArrayTag(int[] v) { value = v; } public int type() { return TAG_INT_ARRAY; } }
	static final class LongArrayTag implements Tag { final long[] value; LongArrayTag(long[] v) { value = v; } public int type() { return TAG_LONG_ARRAY; } }
	static final class ListTag implements Tag {
		final int elemType;
		final List<Tag> items;
		ListTag(int t, List<Tag> i) { elemType = t; items = i; }
		public int type() { return TAG_LIST; }
	}
	static final class CompoundTag implements Tag {
		final Map<String, Tag> entries = new LinkedHashMap<>();
		public int type() { return TAG_COMPOUND; }
		CompoundTag getCompound(String k) { Tag t = entries.get(k); return t instanceof CompoundTag ? (CompoundTag) t : null; }
		ListTag getList(String k) { Tag t = entries.get(k); return t instanceof ListTag ? (ListTag) t : null; }
		String getString(String k) { Tag t = entries.get(k); return t instanceof StringTag ? ((StringTag) t).value : null; }
		int getInt(String k, int def) { Tag t = entries.get(k); return t instanceof IntTag ? ((IntTag) t).value : def; }
		short getShort(String k, short def) { Tag t = entries.get(k); return t instanceof ShortTag ? ((ShortTag) t).value : def; }
		long[] getLongArray(String k) { Tag t = entries.get(k); return t instanceof LongArrayTag ? ((LongArrayTag) t).value : null; }
		byte[] getByteArray(String k) { Tag t = entries.get(k); return t instanceof ByteArrayTag ? ((ByteArrayTag) t).value : null; }
		int[] getIntArray(String k) { Tag t = entries.get(k); return t instanceof IntArrayTag ? ((IntArrayTag) t).value : null; }
	}
}
