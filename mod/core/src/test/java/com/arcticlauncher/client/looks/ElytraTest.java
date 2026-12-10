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
	void bothFacesReadTheCapeImagesLeftWingDrawingAtNativeResolutionNeverTheRightOne() {
		List<float[]> vertices = new ArrayList<>();
		ElytraModel.VANILLA.emit(recorder(vertices), 0, ElytraPose.of(0, 0, 0, false));
		for (float[] v : vertices) {
			float u = v[3] * 64;
			float t = v[4] * 32;
			assertTrue(t >= 2 && t <= 22, "the wing's 20 art rows, nothing else");
			assertTrue(u >= 24 && u <= 34, "the left wing drawing's columns only, never x 36 to 46");
		}
		// An HD cape (1024 wide: 16 times the layout) is read at its own texels: every corner of a wing row's
		// face lands on a whole pixel of the 1024 by 512 image, and the faces span the full 160 by 320 texels.
		float minU = 1e9f, maxU = -1e9f, minV = 1e9f, maxV = -1e9f;
		for (float[] v : vertices) {
			minU = Math.min(minU, v[3] * 1024);
			maxU = Math.max(maxU, v[3] * 1024);
			minV = Math.min(minV, v[4] * 512);
			maxV = Math.max(maxV, v[4] * 512);
		}
		assertEquals(24 * 16, minU, 1e-2f);
		assertEquals(34 * 16, maxU, 1e-2f);
		assertEquals(2 * 16, minV, 1e-2f);
		assertEquals(22 * 16, maxV, 1e-2f);
	}

	@Test
	void theBackAndEdgesStayRegisteredToThePaintedSilhouette() {
		List<float[]> vertices = new ArrayList<>();
		ElytraModel.VANILLA.emit(recorder(vertices), 0, ElytraPose.of(0, 0, 0, false));
		for (float[] v : vertices.subList(0, vertices.size() / 2)) {
			// In the flat pose the first wing starts at x=6, and its ten columns span 12 model pixels.
			float column = (6f - 16f * v[0]) * 10f / 12f;
			float u = 64f * v[3] - 24f;
			// A side edge can sample half a cell inwards. A face must stay on its painted row.
			assertEquals(column, u, .5001f);
		}
	}

	@Test
	void theRightWingIsTheExactMirrorOfTheLeft() {
		List<float[]> vertices = new ArrayList<>();
		ElytraModel.VANILLA.emit(recorder(vertices), 0, ElytraPose.of(.3f, .1f, -.2f, false));
		int half = vertices.size() / 2;
		for (int i = 0; i < half; i++) {
			float[] left = vertices.get(i);
			float[] right = vertices.get(half + i);
			// Same quad, same corner order up to the winding flip, mirrored in x and sampling the same texels.
			int j = (i & ~3) + (3 - (i & 3));
			float[] mirrored = vertices.get(half + j);
			assertEquals(-left[0], mirrored[0], 1e-5f);
			assertEquals(left[1], mirrored[1], 1e-5f);
			assertEquals(left[2], mirrored[2], 1e-5f);
			assertEquals(left[3], mirrored[3], 0f);
			assertEquals(left[4], mirrored[4], 0f);
			assertNotNull(right);
		}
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
