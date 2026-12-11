package com.arcticlauncher.client.looks;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AssetCacheTest {
	@TempDir
	File dir;

	@AfterEach
	void off() {
		AssetCache.use(null);
	}

	private static byte[] bytes(String s) {
		return s.getBytes(StandardCharsets.UTF_8);
	}

	@Test
	void aFileIsDownloadedOnceAndThenReadFromDisk() throws IOException {
		AssetCache.use(dir);
		byte[] model = bytes("{\"cube\":1}");
		String hash = AssetCache.sha1(model);
		AtomicInteger downloads = new AtomicInteger();
		AssetCache.Fetch server = () -> {
			downloads.incrementAndGet();
			return model;
		};
		assertArrayEquals(model, AssetCache.get(hash, server));
		assertArrayEquals(model, AssetCache.get(hash, server));
		assertEquals(1, downloads.get());
		assertTrue(AssetCache.file(hash).isFile());
	}

	@Test
	void aGalleryCapeKeepsItsFrameLayoutOnFirstRequest() throws Exception {
		AssetCache.use(dir);
		for (int width : new int[] {64, 256}) {
			int frames = width == 64 ? 1 : 2;
			int height = width / 2 * frames;
			BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
			// A pixel on the cape's last row of art.
			int lastArtRow = 17 * (width / 64) - 1;
			image.setRGB(width / 64, lastArtRow, 0xFF2266BB);
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			ImageIO.write(image, "png", out);
			byte[] png = out.toByteArray();
			String hash = AssetCache.sha1(png);
			AssetCache.get(hash, () -> png);
			CompletableFuture<Object[]> upload = new CompletableFuture<Object[]>();
			Platform platform = (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(),
					new Class<?>[] {Platform.class}, (proxy, method, args) -> {
						if (method.getName().equals("registerTexture")) upload.complete(args);
						return null;
					});
			Looks looks = new Looks(platform, new ClientConfig(), "http://localhost", null);
			assertFalse(looks.capeTexture(hash));
			Object[] args = upload.get(5, TimeUnit.SECONDS);
			assertEquals(hash, args[0]);
			assertEquals(Boolean.TRUE, args[2]);
			BufferedImage registered = ImageIO.read(new ByteArrayInputStream((byte[]) args[1]));
			assertEquals(width, registered.getWidth());
			assertEquals(height, registered.getHeight());
			assertEquals(0xFF2266BB, registered.getRGB(width / 64, lastArtRow));
		}
	}

	@Test
	void aDamagedFileIsDownloadedAgain() throws IOException {
		AssetCache.use(dir);
		byte[] png = bytes("png bytes");
		String hash = AssetCache.sha1(png);
		AssetCache.get(hash, () -> png);
		Files.write(AssetCache.file(hash).toPath(), bytes("png byte"));
		AtomicInteger downloads = new AtomicInteger();
		assertArrayEquals(png, AssetCache.get(hash, () -> {
			downloads.incrementAndGet();
			return png;
		}));
		assertEquals(1, downloads.get());
		assertArrayEquals(png, Files.readAllBytes(AssetCache.file(hash).toPath()), "repaired");
	}

	@Test
	void onlyFilesThatMatchTheirNameAreKept() throws IOException {
		AssetCache.use(dir);
		String hash = AssetCache.sha1(bytes("expected"));
		// The server answered something else: shown as before, but not kept.
		assertArrayEquals(bytes("other"), AssetCache.get(hash, () -> bytes("other")));
		assertFalse(AssetCache.file(hash).exists());
		// Not a SHA-1 name: never cached (and no path outside the folder).
		assertNull(AssetCache.file("../../evil"));
		assertNull(AssetCache.file("ABCDEF"));
		AtomicInteger downloads = new AtomicInteger();
		AssetCache.get("x", () -> {
			downloads.incrementAndGet();
			return bytes("x");
		});
		AssetCache.get("x", () -> {
			downloads.incrementAndGet();
			return bytes("x");
		});
		assertEquals(2, downloads.get());
	}

	@Test
	void withoutAFolderItJustDownloads() throws IOException {
		AssetCache.use(null);
		byte[] b = bytes("abc");
		assertArrayEquals(b, AssetCache.get(AssetCache.sha1(b), () -> b));
	}

	@Test
	void anUnwritableFolderStillDownloads() throws IOException {
		File file = new File(dir, "plain-file");
		Files.write(file.toPath(), bytes("not a folder"));
		AssetCache.use(file);
		byte[] b = bytes("abc");
		assertArrayEquals(b, AssetCache.get(AssetCache.sha1(b), () -> b));
	}

	@Test
	void pruningDropsOldFilesThenTheLeastRecentlyUsed() throws IOException {
		AssetCache.use(dir);
		long now = 10_000_000_000L;
		String[] hashes = new String[4];
		for (int i = 0; i < 4; i++) {
			byte[] b = new byte[100];
			b[0] = (byte) i;
			hashes[i] = AssetCache.sha1(b);
			AssetCache.get(hashes[i], () -> b);
		}
		// 0: not used for ages; 1 the oldest of the rest; 3 the newest.
		AssetCache.file(hashes[0]).setLastModified(now - AssetCache.MAX_AGE_MS - 1000);
		AssetCache.file(hashes[1]).setLastModified(now - 3000);
		AssetCache.file(hashes[2]).setLastModified(now - 2000);
		AssetCache.file(hashes[3]).setLastModified(now - 1000);
		File stray = new File(AssetCache.file(hashes[3]).getParentFile(), "x.part");
		Files.write(stray.toPath(), new byte[5]);
		AssetCache.prune(dir, 200, AssetCache.MAX_AGE_MS, now);
		assertFalse(AssetCache.file(hashes[0]).exists(), "too old");
		assertFalse(AssetCache.file(hashes[1]).exists(), "least recently used, over the size");
		assertTrue(AssetCache.file(hashes[2]).exists());
		assertTrue(AssetCache.file(hashes[3]).exists());
		assertFalse(stray.exists(), "unfinished write");
	}
}
