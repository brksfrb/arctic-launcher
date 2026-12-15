package com.arcticlauncher.client.menu;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.arcticlauncher.client.Lang;
import com.google.gson.Gson;
import com.google.gson.JsonObject;

/** The Modrinth pages' category names and "by" line are in the player's language. */
class PackLabelsTest {
	private static JsonObject looks(String code) throws Exception {
		try (Reader in = new InputStreamReader(Lang.class.getResourceAsStream("/assets/arctic/lang/" + code + "/looks.json"), StandardCharsets.UTF_8)) {
			return new Gson().fromJson(in, JsonObject.class);
		}
	}

	private static Set<String> ids() {
		Set<String> ids = new HashSet<String>();
		for (String[][] table : new String[][][] {PacksTab.CATEGORIES, PacksTab.DETAILS}) {
			for (String[] row : table) {
				for (String id : row) {
					if (!id.isEmpty() && !Character.isDigit(id.charAt(0))) {
						ids.add(id);
					}
				}
			}
		}
		return ids;
	}

	@Test
	void everyCategoryHasANameInEveryLanguage() throws Exception {
		assertTrue(ids().contains("optimization") && ids().contains("potato") && ids().contains("vanilla-like"));
		for (String code : Lang.CODES) {
			JsonObject text = looks(code);
			for (String id : ids()) {
				assertTrue(text.has(PacksTab.CATEGORY_KEY + id), code + " has no name for " + id);
				assertFalse(text.get(PacksTab.CATEGORY_KEY + id).getAsString().trim().isEmpty(), code + " " + id);
			}
		}
	}

	@Test
	void categoriesAndTheAuthorLineFollowTheLanguage() throws Exception {
		try {
			for (String code : new String[] {"de", "tr", "ja"}) {
				JsonObject text = looks(code);
				Lang.init(null, code);
				for (String id : ids()) {
					assertEquals(text.get(PacksTab.CATEGORY_KEY + id).getAsString(), PacksTab.label(id), code + " " + id);
				}
				assertNotEquals("Game mechanics", PacksTab.label("game-mechanics"), code);
				String line = PacksTab.summary("Someone", 12, "What it does");
				assertFalse(line.startsWith("by "), code + ": " + line);
				assertTrue(line.startsWith(text.get("looks.gallery_by_author").getAsString().replace("{0}", "Someone")), code + ": " + line);
			}
			// Sizes stay as they are, and a category Modrinth adds later still reads well.
			assertEquals("32x", PacksTab.label("32x"));
			assertEquals("Brand new", PacksTab.label("brand-new"));
		} finally {
			Lang.init(null, "en");
		}
	}
}
