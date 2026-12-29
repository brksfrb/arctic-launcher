package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MusicCommandsTest {
	@Test
	void interceptsMusicAndManagesQueue() {
		MusicCommands.clearForTest();
		ClientConfig c = new ClientConfig();
		List<String> urls = new ArrayList<>();
		MusicCommands.urlOpener = urls::add;
		Platform p = (Platform) Proxy.newProxyInstance(
				Platform.class.getClassLoader(),
				new Class<?>[] {Platform.class},
				(proxy, method, args) -> null);

		assertFalse(MusicCommands.intercept("/help", c, p));
		assertTrue(MusicCommands.intercept("/music queue lofi beats", c, p));
		assertEquals(1, MusicCommands.queueSizeForTest());
		assertTrue(MusicCommands.intercept("/music skip", c, p));
		assertEquals(0, MusicCommands.queueSizeForTest());
		assertEquals(1, urls.size());
		assertTrue(urls.get(0).contains("music.youtube.com/search?q=lofi%20beats"));
		c.musicSpotifyOnly = true;
		assertEquals("https://open.spotify.com/search/test%20song", MusicCommands.resolveUrl("test song", c));
	}
}
