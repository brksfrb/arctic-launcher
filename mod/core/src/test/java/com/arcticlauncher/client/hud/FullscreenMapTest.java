package com.arcticlauncher.client.hud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.waypoints.Waypoints;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class FullscreenMapTest {
	private static final int M = 77;
	private static final int U = 85;
	private static final int MAP_COLOR = 0xFF336644;
	private static final double[] POSITION = {10, 64, -20, 180};

	private final ClientConfig config = new ClientConfig();
	private final Map<Field, Object> saved = new LinkedHashMap<>();
	private Hud hud;
	private FullscreenMap page;
	private int fullReads;
	private int hudUploads;
	private int mapUploads;
	private boolean inWorld = true;

	@BeforeEach
	void setUp() throws Exception {
		Platform platform = (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(),
				new Class<?>[] {Platform.class}, (proxy, method, args) -> {
					switch (method.getName()) {
						case "hasFeatures":
						case "minimapWorks":
							return true;
						case "inWorld":
							return inWorld;
						case "keyName":
							return (int) args[0] == M ? "key.keyboard.m" : "key.keyboard.u";
						case "keyLabel":
							return "M";
						case "position":
							return POSITION;
						case "openPage":
							page = (FullscreenMap) args[0];
							page.init(480, 230);
							return null;
						case "closePage":
							page = null;
							return null;
						case "mapColumns":
							if ((int) args[2] == MinimapView.GRID && (int) args[3] == MinimapView.GRID) {
								fullReads++;
							}
							Arrays.fill((int[]) args[4], MAP_COLOR);
							return true;
						case "minimapPixels":
							hudUploads++;
							return "dyn:minimap";
						case "fullscreenMapPixels":
							mapUploads++;
							assertEquals(MAP_COLOR, ((int[]) args[0])[0]);
							return "dyn:fullscreen-map";
						case "otherPlayers":
							return Collections.emptyList();
						default:
							return defaultValue(method.getReturnType());
					}
				});
		install("platform", platform);
		install("config", config);
		install("waypoints", Waypoints.load(new File("")));
		hud = new Hud(config);
		install("hud", hud);
	}

	private void install(String name, Object value) throws Exception {
		Field field = ArcticClient.class.getDeclaredField(name);
		field.setAccessible(true);
		saved.put(field, field.get(null));
		field.set(null, value);
	}

	@AfterEach
	void restore() throws Exception {
		for (Map.Entry<Field, Object> entry : saved.entrySet()) {
			entry.getKey().set(null, entry.getValue());
		}
	}

	private static Object defaultValue(Class<?> type) {
		if (type == boolean.class) {
			return false;
		}
		return type == int.class ? 0 : null;
	}

	private static Gfx gfx() {
		return (Gfx) Proxy.newProxyInstance(Gfx.class.getClassLoader(), new Class<?>[] {Gfx.class},
				(proxy, method, args) -> method.getReturnType() == float.class ? (Object) 1f
						: defaultValue(method.getReturnType()));
	}

	@Test
	void theCurrentBindingOpensAndClosesAndEscapeAlsoCloses() {
		inWorld = false;
		assertFalse(ArcticClient.keyPressed(M, M));
		inWorld = true;
		assertTrue(ArcticClient.keyPressed(M, M));
		assertTrue(page.keyPressed(M, M));
		assertNull(page);

		config.fullscreenMapKey = "key.keyboard.u";
		assertFalse(ArcticClient.keyPressed(M, M));
		assertTrue(ArcticClient.keyPressed(U, U));
		assertFalse(page.keyPressed(M, M));
		assertTrue(page.keyPressed(Keys.ESCAPE, 256));
		assertNull(page);
		assertTrue(ArcticClient.keyPressed(U, U));
		assertTrue(page.keyPressed(U, U));
		assertNull(page);
	}

	@Test
	void draggingMovesTheTerrainAndZoomKeepsThePointerAnchored() {
		assertTrue(ArcticClient.keyPressed(M, M));
		assertFalse(page.mouseDragged(270, 110, Keys.MOUSE_LEFT));
		assertTrue(page.mouseClicked(240, 100, Keys.MOUSE_LEFT));
		assertTrue(page.mouseDragged(270, 110, Keys.MOUSE_LEFT));
		assertTrue(page.mouseReleased(270, 110, Keys.MOUSE_LEFT));
		assertEquals(270, page.screenX(10), 1e-8);
		assertEquals(126, page.screenY(-20), 1e-8);

		assertTrue(page.mouseScrolled(270, 126, 1));
		assertEquals(270, page.screenX(10), 1e-8);
		assertEquals(126, page.screenY(-20), 1e-8);
		assertEquals(282.5, page.screenX(20), 1e-8);
	}

	@Test
	void bothViewsUseOneGridAndOnlyTheOpenScreenUploadsItsTexture() {
		Minimap minimap = (Minimap) hud.widgets().stream()
				.filter(w -> w instanceof Minimap).findFirst().get();
		minimap.use(hud.slot(minimap));
		Gfx gfx = gfx();
		minimap.render(gfx, ArcticClient.style(), false);
		assertEquals(1, hudUploads);
		assertEquals(1, fullReads);
		assertEquals(0, mapUploads);

		assertTrue(ArcticClient.keyPressed(M, M));
		assertEquals(0, mapUploads);
		page.render(gfx, 0, 0);
		assertTrue(page.mouseClicked(240, 100, Keys.MOUSE_LEFT));
		assertTrue(page.mouseDragged(250, 110, Keys.MOUSE_LEFT));
		assertTrue(page.mouseReleased(250, 110, Keys.MOUSE_LEFT));
		assertTrue(page.mouseScrolled(250, 110, 1));
		page.render(gfx, 0, 0);
		assertEquals(1, fullReads);
		assertEquals(1, mapUploads);

		assertTrue(page.keyPressed(Keys.ESCAPE, 256));
		minimap.render(gfx, ArcticClient.style(), false);
		assertEquals(2, hudUploads);
		assertEquals(1, fullReads);
		assertEquals(1, mapUploads);
	}
}
