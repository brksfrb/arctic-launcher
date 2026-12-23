package com.arcticlauncher.client.packs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PackKeyLogicTest {
	private static final String F7 = "key.keyboard.f7";
	private final Map<String, String> packKeys = new HashMap<String, String>();
	private final Map<String, String> groupKeys = new HashMap<String, String>();
	private final Map<String, String> groupOf = new HashMap<String, String>();

	private static PackInfo pack(String name, boolean on) {
		return new PackInfo("file/" + name, name, "", on, false, new File("rp", name));
	}

	private PackKeyLogic.Change press(PackInfo... installed) {
		return PackKeyLogic.toggle(F7, Arrays.asList(installed), packKeys, groupKeys, groupOf);
	}

	@Test
	void noBindingDoesNothing() {
		assertNull(press(pack("a.zip", true)));
	}

	@Test
	void anyOffEnablesAllAtTopKeepingOthers() {
		packKeys.put("a.zip", F7);
		packKeys.put("b.zip", F7);
		PackKeyLogic.Change c = press(pack("x.zip", true), pack("a.zip", true), pack("b.zip", false), pack("y.zip", false));
		assertTrue(c.enabling);
		assertEquals(Arrays.asList("file/b.zip", "file/x.zip", "file/a.zip"), c.enabledTopFirst);
		assertEquals(2, c.affected.size());
	}

	@Test
	void allOnDisablesAllOfThem() {
		packKeys.put("a.zip", F7);
		packKeys.put("b.zip", F7);
		PackKeyLogic.Change c = press(pack("a.zip", true), pack("x.zip", true), pack("b.zip", true));
		assertFalse(c.enabling);
		assertEquals(Arrays.asList("file/x.zip"), c.enabledTopFirst);
	}

	@Test
	void groupKeyReachesGroupMembersAndDedupes() {
		groupKeys.put("pvp", F7);
		groupOf.put("a.zip", "PvP");
		groupOf.put("b.zip", "pvp");
		groupOf.put("c.zip", "other");
		packKeys.put("a.zip", F7); // also bound directly: still one entry
		PackKeyLogic.Change c = press(pack("a.zip", false), pack("b.zip", false), pack("c.zip", false));
		assertEquals(2, c.affected.size());
		assertEquals(Arrays.asList("file/a.zip", "file/b.zip"), c.enabledTopFirst);
	}

	@Test
	void sharedKeyMixesPacksAndGroups() {
		packKeys.put("a.zip", F7);
		groupKeys.put("g", F7);
		groupOf.put("b.zip", "g");
		packKeys.put("c.zip", "key.keyboard.r");
		PackKeyLogic.Change c = press(pack("a.zip", false), pack("b.zip", true), pack("c.zip", false));
		assertTrue(c.enabling);
		assertEquals(Arrays.asList("file/a.zip", "file/b.zip"), c.enabledTopFirst);
	}

	@Test
	void missingRequiredAndBuiltInPacksAreIgnored() {
		packKeys.put("gone.zip", F7);
		packKeys.put("vanilla", F7);
		packKeys.put("req.zip", F7);
		List<PackInfo> installed = Arrays.asList(new PackInfo("vanilla", "Default", "", true, true, null),
				new PackInfo("file/req.zip", "req", "", true, true, new File("rp", "req.zip")));
		assertNull(PackKeyLogic.toggle(F7, installed, packKeys, groupKeys, groupOf));
	}

	@Test
	void unknownGroupKeyIsIgnored() {
		groupKeys.put("deleted", F7);
		assertNull(press(pack("a.zip", true)));
	}
}
