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
		assertNull(looks.elytra(REMOTE, true, true), "vanilla stays until the textures are ready");
		looks.textureReady(HASH, 2);

		config.reduceCapeMotion = true;
		Looks.Elytra replacement = looks.elytra(REMOTE, true, true);
		assertNotNull(replacement);
		assertEquals(looks.frame(HASH), replacement.texture, "the cape's own texture and frame");
		assertEquals(HASH + "/0", replacement.texture);
		assertSame(ElytraModel.VANILLA, replacement.model);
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
	void theModelIsVanillasElytraWithOnlyAThinSlab() {
		List<float[]> vertices = new ArrayList<>();
		ElytraModel.VANILLA.emit(recorder(vertices), 0, ElytraPose.of(0, 0, 0, false));
		// Both wings are one slab (two faces and its edges) of the same vanilla outline.
		assertEquals(0, vertices.size() % 8);
		float minX = 99, maxX = -99, minY = 99, maxY = -99, minZ = 99, maxZ = -99;
		for (float[] v : vertices) {
			minX = Math.min(minX, v[0]);
			maxX = Math.max(maxX, v[0]);
			minY = Math.min(minY, v[1]);
			maxY = Math.max(maxY, v[1]);
			minZ = Math.min(minZ, v[2]);
			maxZ = Math.max(maxZ, v[2]);
			assertTrue(v[3] > 0 && v[3] < 1 && v[4] > 0 && v[4] < 1, "uv inside the 64x32 texture");
		}
		// Vanilla's wing box: 12 wide (5 out from each shoulder), 22 tall, 2 pixels behind the body.
		assertEquals(-6f / 16, minX, 1e-4f);
		assertEquals(6f / 16, maxX, 1e-4f);
		assertEquals(-1f / 16, minY, 1e-4f);
		assertEquals(21f / 16, maxY, 1e-4f);
		assertEquals(1f / 16, maxZ - minZ, 1e-4f, "one pixel of depth");
		assertEquals(3f / 16, (maxZ + minZ) / 2 + 0f, 1e-4f, "centred in vanilla's box, 2 pixels behind the body");
	}

	@Test
	void facesUseVanillasOuterAndInnerUvRectanglesAndEdgesTheirBorderPixels() {
		List<float[]> vertices = new ArrayList<>();
		ElytraModel.VANILLA.emit(recorder(vertices), 0, ElytraPose.of(0, 0, 0, false));
		int outside = 0;
		int inside = 0;
		for (float[] v : vertices) {
			float u = v[3] * 64;
			float t = v[4] * 32;
			assertTrue(t >= 2 && t <= 22, "the wing's face rows");
			assertTrue((u >= 36 && u <= 46) || (u >= 24 && u <= 34), "outer or inner face columns only");
			if (u >= 36) {
				outside++;
			} else {
				inside++;
			}
		}
		assertEquals(outside, inside);
	}

	@Test
	void foldedAndGlidingPosesFollowVanilla() {
		ElytraPose folded = ElytraPose.ease(SELF, false, false, 0, 0, 0);
		assertEquals(0.2617994f, folded.x, 1e-5f);
		assertEquals(-0.2617994f, folded.z, 1e-5f);
		// Flying level eases a tenth of the way per tick toward the glide pose; zero ticks leave it be.
		ElytraPose still = ElytraPose.ease(SELF, true, false, 0, 0, 0.5);
		assertEquals(folded.x, still.x, 1e-3f);
		ElytraPose crouch = ElytraPose.ease(REMOTE, false, true, 0, 0, 0);
		assertEquals(3f, crouch.pivot, 0f);
		assertEquals(0f, ElytraPose.of(0, 0, 0, false).pivot, 0f);
	}

	private static Xform recorder(List<float[]> out) {
		return new Xform() {
			@Override
			public void position(float x, float y, float z) {
				this.x = x;
				this.y = y;
				this.z = z;
			}

			@Override
			public void normal(float x, float y, float z) {
				position(x, y, z);
			}

			@Override
			public void vertex(float x, float y, float z, int argb, float u, float v, int light, float nx, float ny, float nz) {
				assertEquals(1, nx * nx + ny * ny + nz * nz, .001f);
				out.add(new float[] {x, y, z, u, v});
			}
		};
	}

	@SuppressWarnings("unchecked")
	private static <T> T field(Looks looks, String name) throws ReflectiveOperationException {
		Field field = Looks.class.getDeclaredField(name);
		field.setAccessible(true);
		return (T) field.get(looks);
	}
}
