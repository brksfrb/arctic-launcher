package com.arcticlauncher.client.social;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class ChatPngTest {
	private static byte[] png(int w, int h, int extra) {
		byte[] b = new byte[33 + extra];
		byte[] sig = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
		System.arraycopy(sig, 0, b, 0, 8);
		b[11] = 13;
		b[12] = 'I';
		b[13] = 'H';
		b[14] = 'D';
		b[15] = 'R';
		for (int i = 0; i < 4; i++) {
			b[16 + i] = (byte) (w >>> (24 - 8 * i));
			b[20 + i] = (byte) (h >>> (24 - 8 * i));
		}
		return b;
	}

	@Test
	void accepts_a_normal_header() {
		assertArrayEquals(new int[] {1920, 1080}, Social.checkedPng(png(1920, 1080, 0)));
	}

	@Test
	void rejects_bad_signature_and_chunk() {
		byte[] b = png(10, 10, 0);
		b[1] = 'X';
		assertNull(Social.checkedPng(b));
		b = png(10, 10, 0);
		b[12] = 'X';
		assertNull(Social.checkedPng(b));
		assertNull(Social.checkedPng(null));
		assertNull(Social.checkedPng(new byte[10]));
	}

	@Test
	void rejects_huge_dimensions() {
		assertNull(Social.checkedPng(png(30000, 30000, 0)));
		assertNull(Social.checkedPng(png(8193, 10, 0)));
		assertNull(Social.checkedPng(png(10, 8193, 0)));
		assertNull(Social.checkedPng(png(8192, 8192, 0)));
		assertNull(Social.checkedPng(png(0, 10, 0)));
		assertNotNull(Social.checkedPng(png(8192, 2048, 0)));
	}

	@Test
	void rejects_oversized_downloads() {
		assertNotNull(Social.checkedPng(png(10, 10, Social.MAX_SHOT_BYTES - 33)));
		assertNull(Social.checkedPng(png(10, 10, Social.MAX_SHOT_BYTES - 32)));
	}
}
