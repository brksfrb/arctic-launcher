package com.arcticlauncher.legacy.replay;
//#if MC < 1.8
import static org.junit.jupiter.api.Assertions.*;

import com.arcticlauncher.client.replay.Category;
import com.arcticlauncher.client.replay.PacketSorter;
import com.arcticlauncher.client.replay.ReplayBackend;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * 1.7.10's packet bodies, keyed as 1.7.10 writes them (plain int entity ids, x/y/z block positions...).
 * The ids are made up: 1.7.10's NetworkState only loads inside the game (its named jar puts the
 * per-phase classes in another package), and the keys don't depend on them.
 */
class LegacyPacketSorter17Test {
	private static final String[][] NAMES = {
			{"hello", "game_profile"},
			{},
			{"login", "move_entity_pos", "rotate_head", "block_update", "level_chunk", "remove_entities", "map_chunk_bulk"},
	};

	/** A sorter already past the login. */
	private static ReplayBackend.Classifier inPlay() throws IOException {
		ReplayBackend.Classifier c = new LegacyPacketSorter17(new PacketSorter(NAMES, false, false, true));
		Body login = new Body("game_profile", PacketSorter.LOGIN);
		login.string("00000000-0000-0000-0000-000000000000");
		login.string("Steve");
		assertEquals(Category.ALWAYS, c.classify(login.bytes(), new long[1]));
		return c;
	}

	@Test void entityPacketsAreKeyedByTheirIntId() throws IOException {
		ReplayBackend.Classifier c = inPlay();
		long[] key = new long[1];
		Body move = new Body("move_entity_pos", PacketSorter.PLAY);
		move.out.writeInt(1234567);
		move.out.write(new byte[] {1, 2, 3});
		assertEquals(Category.ENTITY_MOVE, c.classify(move.bytes(), key));
		assertEquals(1234567, key[0]);
		Body head = new Body("rotate_head", PacketSorter.PLAY);
		head.out.writeInt(42);
		head.out.writeByte(9);
		assertEquals(Category.ENTITY_HEAD, c.classify(head.bytes(), key));
		assertEquals(42, key[0]);
	}

	@Test void blockUpdatesAreKeyedByTheirChunk() throws IOException {
		ReplayBackend.Classifier c = inPlay();
		long[] key = new long[1];
		Body block = new Body("block_update", PacketSorter.PLAY);
		block.out.writeInt(-17);
		block.out.writeByte(64);
		block.out.writeInt(40);
		block.out.writeByte(1);
		block.out.writeByte(0);
		assertEquals(Category.BLOCK, c.classify(block.bytes(), key));
		assertEquals(Category.chunk(-2, 2), key[0]);
	}

	@Test void anEmptyFullChunkUnloadsIt() throws IOException {
		ReplayBackend.Classifier c = inPlay();
		long[] key = new long[1];
		Body chunk = new Body("level_chunk", PacketSorter.PLAY);
		chunk.out.writeInt(3);
		chunk.out.writeInt(-4);
		chunk.out.writeBoolean(true);
		chunk.out.writeShort(0);
		chunk.out.writeShort(0);
		chunk.out.writeInt(0);
		assertEquals(Category.UNLOAD, c.classify(chunk.bytes(), key));
		assertEquals(Category.chunk(3, -4), key[0]);
	}

	@Test void removedEntitiesAndBulkChunksAreRead() throws IOException {
		ReplayBackend.Classifier c = inPlay();
		Body remove = new Body("remove_entities", PacketSorter.PLAY);
		remove.out.writeByte(2);
		remove.out.writeInt(7);
		remove.out.writeInt(300);
		assertEquals(Category.ENTITY_REMOVE, c.classify(remove.bytes(), new long[1]));
		assertArrayEquals(new int[] {7, 300}, c.removedEntities(remove.bytes()));

		Body bulk = new Body("map_chunk_bulk", PacketSorter.PLAY);
		bulk.out.writeShort(2);
		bulk.out.writeInt(3);
		bulk.out.writeBoolean(true);
		bulk.out.write(new byte[] {9, 9, 9});
		bulk.out.writeInt(1);
		bulk.out.writeInt(2);
		bulk.out.writeShort(1);
		bulk.out.writeShort(0);
		bulk.out.writeInt(-5);
		bulk.out.writeInt(6);
		bulk.out.writeShort(1);
		bulk.out.writeShort(0);
		assertEquals(Category.CHUNK_BULK, c.classify(bulk.bytes(), new long[1]));
		assertEquals(Arrays.toString(new long[] {Category.chunk(1, 2), Category.chunk(-5, 6)}),
				Arrays.toString(c.bulkChunks(bulk.bytes())));
	}

	/** A packet body behind its 1.7.10 id. */
	private static final class Body {
		final ByteArrayOutputStream raw = new ByteArrayOutputStream();
		final DataOutputStream out = new DataOutputStream(raw);

		Body(String name, int phase) {
			String[] table = NAMES[phase];
			int id = Arrays.asList(table).indexOf(name);
			assertTrue(id >= 0, name);
			raw.write(id); // one VarInt byte
		}

		void string(String s) throws IOException {
			byte[] b = s.getBytes("UTF-8");
			out.writeByte(b.length);
			out.write(b);
		}

		ByteBuffer bytes() {
			return ByteBuffer.wrap(raw.toByteArray());
		}
	}
}
//#endif
