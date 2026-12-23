package com.arcticlauncher.legacy.replay;
//#if MC < 1.8
import com.arcticlauncher.client.replay.Category;
import com.arcticlauncher.client.replay.PacketSorter;
import com.arcticlauncher.client.replay.ReplayBackend;
import java.nio.ByteBuffer;

/**
 * 1.7.10's recordings sorted for jumping. The shared {@link PacketSorter} names the packets and
 * follows the login → play switch, but reads keys the 1.8 way; 1.7.10 writes entity ids as plain
 * ints (not VarInts), block positions as separate x, y, z, and a whole list of entity ids after a
 * byte count, and its map_chunk_bulk puts the chunk list after the compressed data. Wrong keys
 * would make a jump keep the wrong packets, so this reads them as 1.7.10 wrote them.
 */
final class LegacyPacketSorter17 implements ReplayBackend.Classifier {
	private final PacketSorter names;

	LegacyPacketSorter17(PacketSorter names) {
		this.names = names;
	}

	@Override
	public byte classify(ByteBuffer packet, long[] key) {
		boolean play = names.phase() == PacketSorter.PLAY;
		String name = names.nameAt(packet);
		// Follows the phase (and sorts login packets).
		byte shared = names.classify(packet, key);
		if (!play || name == null || "login".equals(name)) {
			return shared;
		}
		byte c = PacketSorter.category(name);
		ByteBuffer b = packet.duplicate();
		try {
			skipVarInt(b);
			switch (c) {
				case Category.CHUNK: {
					int x = b.getInt();
					int z = b.getInt();
					key[0] = Category.chunk(x, z);
					// Full chunk, no sections: how 1.7.10 unloads one too.
					if (b.get() != 0 && b.getShort() == 0) {
						c = Category.UNLOAD;
					}
					break;
				}
				case Category.BLOCK: {
					// block_update: int x, byte y, int z; block_entity_data: int x, short y, int z;
					// chunk_blocks_update: chunk x and z as ints.
					int x = b.getInt();
					if ("chunk_blocks_update".equals(name)) {
						key[0] = Category.chunk(x, b.getInt());
						break;
					}
					if ("block_entity_data".equals(name)) {
						b.getShort();
					} else {
						b.get();
					}
					key[0] = Category.chunk(x >> 4, b.getInt() >> 4);
					break;
				}
				case Category.ENTITY_ADD:
					key[0] = readVarInt(b);
					break;
				case Category.ENTITY_POS:
				case Category.ENTITY_MOVE:
				case Category.ENTITY_HEAD:
				case Category.ENTITY_MOTION:
					key[0] = b.getInt();
					break;
				case Category.ENTITY_OTHER:
					key[0] = "set_entity_link".equals(name) ? Long.MIN_VALUE : b.getInt();
					break;
				default:
					key[0] = 0;
					break;
			}
		} catch (RuntimeException e) {
			// A body shorter than expected: no key, kept like anything else.
			return Category.ALWAYS;
		}
		return c;
	}

	/** remove_entities: a byte count, then each id as an int. */
	@Override
	public int[] removedEntities(ByteBuffer packet) {
		if (!"remove_entities".equals(names.nameAt(packet))) {
			return null;
		}
		try {
			ByteBuffer b = packet.duplicate();
			skipVarInt(b);
			int count = b.get();
			if (count < 0 || count * 4L != b.remaining()) {
				return null;
			}
			int[] ids = new int[count];
			for (int i = 0; i < count; i++) {
				ids[i] = b.getInt();
			}
			return ids;
		} catch (RuntimeException e) {
			return null;
		}
	}

	/**
	 * map_chunk_bulk: chunk count (short), data length (int), skylight flag, the compressed data, then
	 * each chunk's x, z (ints) and its two section masks (shorts).
	 */
	@Override
	public long[] bulkChunks(ByteBuffer packet) {
		if (!"map_chunk_bulk".equals(names.nameAt(packet))) {
			return null;
		}
		try {
			ByteBuffer b = packet.duplicate();
			skipVarInt(b);
			int count = b.getShort();
			int length = b.getInt();
			b.get();
			if (count < 0 || length < 0 || length > b.remaining()) {
				return null;
			}
			b.position(b.position() + length);
			if (count * 12L != b.remaining()) {
				return null;
			}
			long[] chunks = new long[count];
			for (int i = 0; i < count; i++) {
				int x = b.getInt();
				int z = b.getInt();
				b.getShort();
				b.getShort();
				chunks[i] = Category.chunk(x, z);
			}
			return chunks;
		} catch (RuntimeException e) {
			return null;
		}
	}

	private static void skipVarInt(ByteBuffer b) {
		readVarInt(b);
	}

	private static int readVarInt(ByteBuffer b) {
		int value = 0;
		for (int shift = 0; shift < 35; shift += 7) {
			byte k = b.get();
			value |= (k & 0x7F) << shift;
			if ((k & 0x80) == 0) {
				return value;
			}
		}
		throw new IllegalArgumentException("VarInt too long");
	}
}
//#endif
