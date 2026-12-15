//#if MC >= 26.1
package com.arcticlauncher.mod;

import static org.junit.jupiter.api.Assertions.*;

import com.arcticlauncher.client.sky.SkyBlend;
import com.arcticlauncher.client.sky.SkyLayer;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class CustomSkyGpuTest {
	@Test
	void releasingBetweenExtractionAndDrawDropsOnlyThatFrame() {
		var frame = new CustomSkyGpu.PendingFrame();
		SkyLayer[] old = new SkyLayer[1];
		frame.set(old, false);
		frame.clear();
		assertNull(frame.take(true));

		frame.begin(() -> fail("already released"));
		SkyLayer[] fresh = new SkyLayer[1];
		frame.set(fresh, false);
		assertNull(frame.take(false));
		assertSame(fresh, frame.take(true));
		assertNull(frame.take(true));
	}

	@Test
	void aLostViewDoesNotDisableLaterFrames() {
		var frame = new CustomSkyGpu.PendingFrame();
		frame.set(new SkyLayer[1], true);
		assertNotNull(frame.take(false));
		frame.textureLost();
		var reloads = new java.util.concurrent.atomic.AtomicInteger();
		frame.begin(reloads::incrementAndGet);
		assertEquals(1, reloads.get());
		SkyLayer[] fresh = new SkyLayer[1];
		frame.set(fresh, true);
		assertSame(fresh, frame.take(false));
		frame.begin(() -> fail("already reloaded"));
	}

	@Test
	void reloadHookShipsEvenWhenTheSkyIsHidden() throws IOException {
		assertTrue(resource("arctic.mixins.json").contains("\"CustomSkyReloadMixin\""));
	}

	@Test
	void onlyReplaceUsesTheCutoutShader() throws IOException {
		for (SkyBlend blend : SkyBlend.values()) {
			String shader = CustomSkyGpu.fragmentShader(blend).toString();
			assertEquals(blend == SkyBlend.REPLACE ? "arctic:core/custom_sky_replace" : "minecraft:core/position_tex", shader);
		}
		String source = resource("resourcepacks/client/assets/arctic/shaders/core/custom_sky_replace.fsh");
		//#if MC >= 26.3
		assertTrue(source.contains("#include <minecraft:dynamictransforms.glsl>"));
		//#else
		assertTrue(source.contains("#moj_import <minecraft:dynamictransforms.glsl>"));
		//#endif
	}

	private static String resource(String name) throws IOException {
		try (var in = CustomSkyGpuTest.class.getClassLoader().getResourceAsStream(name)) {
			assertNotNull(in, name);
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}
}
//#endif
