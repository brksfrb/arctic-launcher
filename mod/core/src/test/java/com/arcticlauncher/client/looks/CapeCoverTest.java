package com.arcticlauncher.client.looks;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

/** Which worn cosmetics count as a 3D cape (the vanilla and flat Arctic cape layers are hidden for them). */
class CapeCoverTest {
	private static Geometry geometry(String rootBone) {
		return Geometry.parse(new JsonParser().parse("{\"minecraft:geometry\":[{\"description\":{\"texture_width\":16,"
				+ "\"texture_height\":16},\"bones\":[{\"name\":\"" + rootBone + "\",\"pivot\":[0,24,0],\"cubes\":"
				+ "[{\"origin\":[-1,0,-1],\"size\":[2,2,2],\"uv\":[0,0]}]}]}]}"));
	}

	private static Cosmetics.Item item(String slot, Geometry geometry) {
		Cosmetics.Item item = new Cosmetics.Item("test", "Test", slot, false, "m", "t", null, null, null);
		item.geometry = geometry;
		return item;
	}

	@Test
	void anItemInTheCapeSlotIsACape() {
		assertTrue(item("cape", geometry("body")).drawsCape());
	}

	@Test
	void anItemInAnotherSlotWithACapeRootIsACapeToo() {
		assertTrue(item("back", geometry("cape")).drawsCape());
		assertTrue(item("back", geometry("Cape")).drawsCape());
	}

	@Test
	void hatsAndWingsOnTheBodyAreNotCapes() {
		assertFalse(item("head", geometry("head")).drawsCape());
		assertFalse(item("back", geometry("body")).drawsCape());
		assertFalse(item("aura", null).drawsCape());
	}
}
