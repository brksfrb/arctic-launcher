package com.arcticlauncher.client.looks;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Collection;
import java.util.TreeSet;
import java.util.UUID;

/** The heartbeat's tab field. Hashes obscure UUIDs but offline names can still be guessed. */
final class TabList {
	private static final int LIMIT = 256;

	private TabList() {}

	/** Self first, then the lowest 255 distinct other UUIDs in Java UUID order, regardless of row order. */
	static String encode(UUID self, Collection<UUID> listed) {
		TreeSet<UUID> others = new TreeSet<UUID>();
		for (UUID id : listed) {
			if (id != null && !self.equals(id) && others.add(id) && others.size() >= LIMIT) {
				others.pollLast();
			}
		}
		MessageDigest digest;
		try {
			digest = MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException unavailable) {
			throw new IllegalStateException(unavailable);
		}
		ByteBuffer packed = ByteBuffer.allocate(8 * (1 + others.size()));
		append(packed, digest, self);
		for (UUID id : others) {
			append(packed, digest, id);
		}
		return Base64.getEncoder().encodeToString(packed.array());
	}

	private static void append(ByteBuffer packed, MessageDigest digest, UUID id) {
		byte[] input = ("arctic-tab|" + Looks.compact(id)).getBytes(StandardCharsets.US_ASCII);
		packed.put(digest.digest(input), 0, 8);
	}
}
