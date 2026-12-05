package com.arcticlauncher.client.looks;

import static org.junit.jupiter.api.Assertions.*;

import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.Platform;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.awt.image.BufferedImage;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ElytraTest {
	private static final String HASH = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
	private static final UUID SELF = new UUID(0, 1);
	private static final UUID REMOTE = new UUID(0, 2);

	@Test
	void oneReplacementOnlyForAnEquippedVisibleArcticCape() throws Exception {
		ClientConfig config = new ClientConfig();
		Platform platform = (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(),
				new Class<?>[] {Platform.class}, (proxy, method, args) -> SELF);
		Looks looks = new Looks(platform, config, "", "test");
		Map<UUID, Look> players = field(looks, "players");
		Set<String> loading = field(looks, "loading");
		Map<String, ElytraDesign> wings = field(looks, "wings");
		Set<String> external = field(looks, "externalCapes");
		JsonObject outfit = new JsonObject();
		outfit.add("arctic", new JsonPrimitive(true));
		players.put(REMOTE, looks.parseLook(outfit, System.currentTimeMillis()));
		assertNull(looks.elytra(REMOTE, true, true), "without a cape, the vanilla pass owns the wings");

		outfit.add("cape", new JsonPrimitive(HASH));
		Look wearing = looks.parseLook(outfit, System.currentTimeMillis());
		players.put(SELF, wearing);
		players.put(REMOTE, wearing);
		loading.add(HASH);
		loading.add("elytra/" + HASH);
		assertNull(looks.elytra(REMOTE, true, true), "vanilla stays until the textures are ready");
		looks.textureReady(HASH, 2);
		assertNull(looks.elytra(REMOTE, true, true), "a loaded cape alone is insufficient");

		wings.put(HASH, ElytraDesign.forArt(HASH, null, new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB)));
		looks.textureReady("elytra/" + HASH, 2);
		config.reduceCapeMotion = true;
		Looks.Elytra replacement = looks.elytra(REMOTE, true, true);
		assertNotNull(replacement);
		assertEquals("elytra/" + looks.frame(HASH), replacement.texture);
		assertEquals("elytra/" + HASH + "/0", replacement.texture);
		assertSame(replacement.model, looks.elytra(SELF, true, true).model);
		assertNull(looks.elytra(REMOTE, false, true), "cape hidden in skin options");
		assertNull(looks.elytra(REMOTE, true, false), "empty chest slot");
		config.showCosmetics = false;
		assertNull(looks.elytra(REMOTE, true, true), "cosmetics hidden");
		config.showCosmetics = true;
		external.add(HASH);
		assertNull(looks.elytra(REMOTE, true, true), "OptiFine keeps its previous path");
	}

	@Test
	void atlasSplitsTheMotifAndCarriesEveryFrameAndAnOpaqueTrim() throws Exception {
		BufferedImage cape = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
		for (int frame = 0; frame < 2; frame++) {
			for (int y = 1; y <= 16; y++) {
				for (int x = 1; x <= 10; x++) {
					cape.setRGB(x, frame * 32 + y, x < 6 ? 0xffff0000 : (frame == 0 ? 0xff00ff00 : 0xff0000ff));
				}
			}
		}
		ElytraDesign design = ElytraDesign.forArt(HASH, null, cape);
		BufferedImage atlas = ElytraDesign.decode(design.atlas(cape));
		assertEquals(128, atlas.getWidth());
		assertEquals(2, Looks.capeFrames(atlas.getWidth(), atlas.getHeight()));
		assertEquals(0xffff0000, atlas.getRGB(5, 6));
		assertEquals(0xff00ff00, atlas.getRGB(37, 6));
		assertNotEquals(atlas.getRGB(37, 6), atlas.getRGB(37, 70));
		assertEquals(255, atlas.getRGB(125, 6) >>> 24);
		assertEquals(atlas.getRGB(125, 6), atlas.getRGB(125, 70));
		assertEquals(0, cape.getRGB(40, 6), "the original cape remains untouched");

		float folded = extent(design.model, 0);
		float open = extent(design.model, 1);
		assertTrue(open > folded * 1.4f, "wings spread away from the back in flight");
	}

	private static float extent(ElytraModel model, float spread) {
		List<Float> xs = new ArrayList<>();
		model.emit(new Xform() {
			@Override
			public void position(float x, float y, float z) {
				this.x = x;
				this.y = y;
				this.z = z;
			}

			@Override
			public void normal(float x, float y, float z) {
				assertEquals(1, x * x + y * y + z * z, .001f);
				position(x, y, z);
			}

			@Override
			public void vertex(float x, float y, float z, int argb, float u, float v, int light, float nx, float ny, float nz) {
				assertTrue(u > 0 && u < 1 && v > 0 && v < 1);
				xs.add(Math.abs(x));
			}
		}, 0, spread, false);
		assertEquals(272, xs.size(), "twenty face quads and fourteen rim quads per wing");
		return java.util.Collections.max(xs);
	}

	@SuppressWarnings("unchecked")
	private static <T> T field(Looks looks, String name) throws ReflectiveOperationException {
		Field field = Looks.class.getDeclaredField(name);
		field.setAccessible(true);
		return (T) field.get(looks);
	}
}
