package com.arcticlauncher.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import net.minecraft.fake.StringTag;
import net.minecraft.fake.TextComponent;

class HooksTest {
	private final UUID id = UUID.randomUUID();

	@Test
	void namesAreFoundInWhatTheTabListAndNametagsDraw() {
		Map<String, UUID> names = new HashMap<String, UUID>();
		names.put("Steve", id);
		assertEquals(id, Hooks.match("Steve", names));
		assertEquals(id, Hooks.match("§cSteve§r", names), "nametag text");
		assertEquals(id, Hooks.match("§4[Admin] §fSteve", names), "team prefix");
		assertEquals(id, Hooks.match("Steve §7[AFK]", names), "team suffix");
		assertNull(Hooks.match("<Steve> hello", names), "chat line");
		assertNull(Hooks.match("Steve: hello", names), "chat line");
		assertNull(Hooks.match("Steve joined the game", names));
		assertNull(Hooks.match("Steven", names));
		assertNull(Hooks.match("", names));
	}

	@Test
	void formattingCodesAreStripped() {
		assertEquals("ab", Hooks.strip("§ca§lb§r"));
		assertEquals("plain", Hooks.strip("plain"));
	}

	@Test
	void theStandInSaysWhoseItIs() {
		String json = Hooks.standIn(id, "Na\"me\\");
		String value = Base64.getEncoder().encodeToString(json.getBytes());
		assertEquals(id, Hooks.payloadProfile(value));
		assertNull(Hooks.payloadProfile("not base64!"));
		assertNull(Hooks.payloadProfile(Base64.getEncoder().encodeToString("[1]".getBytes())));
		assertNull(Hooks.payloadProfile(null));
	}

	@Test
	void onlyChatTextGetsTheIcon() {
		Hooks hooks = new Hooks(new Looks(new TestSupport.FakeSource(), Looks.SYSTEM_CLOCK, false), TestSupport.SERVER);
		assertTrue(hooks.isTextClass(TextComponent.class));
		assertTrue(hooks.isTextClass(net.minecraft.fake.Component.class));
		assertFalse(hooks.isTextClass(StringTag.class), "NBT goes to servers");
		assertFalse(hooks.isTextClass(String.class));		assertEquals(Hooks.STYLED_TEXT, hooks.textKind(TextComponent.class), "1.16+");
		assertEquals(Hooks.FLAT_TEXT, hooks.textKind(net.minecraft.fake.FlatTextComponent.class), "1.13-1.15");
		assertEquals(Hooks.NOT_TEXT, hooks.textKind(StringTag.class));
	}

	@Test
	void skinLoaderThreadsMayWaitTheGameThreadsNever() throws Exception {
		final Hooks hooks = new Hooks(new Looks(new TestSupport.FakeSource(), Looks.SYSTEM_CLOCK, false), TestSupport.SERVER);
		for (String name : new String[] {"Render thread", "Client thread", "Server thread", "Netty Client IO #3"}) {
			assertFalse(TestSupport.onThread(name, () -> hooks.mayWait()), name);
		}
		for (String name : new String[] {"pool-2-thread-1", "Worker-Main-4", "Download-1"}) {
			assertTrue(TestSupport.onThread(name, () -> hooks.mayWait()), name);
		}
	}
}
