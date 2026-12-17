package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.Platform;
import java.io.File;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PlaytimeLogTest {
	@TempDir
	Path game;

	@Test
	void writesOffTheGameThreadAndCloseWaitsForTheLastLine() throws Exception {
		File config = game.resolve("config").toFile();
		assertTrue(config.mkdirs());
		AtomicReference<String> server = new AtomicReference<>(null);
		Thread gameThread = Thread.currentThread();
		Platform platform = (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class}, (p, method, args) -> {
			switch (method.getName()) {
				case "configDir": return config;
				case "inWorld": return server.get() != null;
				case "server": return server.get();
				default: throw new AssertionError(method);
			}
		});
		PlaytimeLog log = new PlaytimeLog();
		log.tick(platform);
		Thread.sleep(1100);
		server.set("play.example.net");
		log.tick(platform); // the menu stretch is finished: queued, not written here
		assertSame(gameThread, Thread.currentThread());
		Thread.sleep(1100);
		log.close();
		String text = new String(Files.readAllBytes(game.resolve("arctic-playtime.jsonl")), StandardCharsets.UTF_8);
		String[] lines = text.trim().split("\n");
		assertEquals(2, lines.length, text);
		assertTrue(lines[0].contains("\"k\":\"menu\""), lines[0]);
		assertTrue(lines[1].contains("\"k\":\"server\"") && lines[1].contains("play.example.net"), lines[1]);
	}
}
