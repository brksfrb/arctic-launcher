package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.config.ClientConfig;
import org.junit.jupiter.api.Test;

class InventorySearchTest {
	@Test
	void onlyAnEnabledAndOpenSearchTakesKeys() {
		ClientConfig config = new ClientConfig();
		config.containerSearch = true;
		InventorySearch.reset();
		try {
			assertFalse(InventorySearch.active(config));
			assertTrue(InventorySearch.key(config, Keys.F, 1, true));
			assertTrue(InventorySearch.active(config));
			config.containerSearch = false;
			assertFalse(InventorySearch.active(config));
		} finally {
			InventorySearch.reset();
		}
	}

	@Test
	void ctrlBackspaceTakesTheLastWord() {
		assertEquals("iron ", InventorySearch.withoutLastWord("iron ingot"));
		assertEquals("iron ", InventorySearch.withoutLastWord("iron ingot  "));
		assertEquals("", InventorySearch.withoutLastWord("ingot"));
		assertEquals("", InventorySearch.withoutLastWord(""));
	}
}
