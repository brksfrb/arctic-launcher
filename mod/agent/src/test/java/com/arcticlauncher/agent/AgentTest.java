package com.arcticlauncher.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentTest {
	private static final List<String> NONE = Collections.emptyList();

	@Test
	void optionsDefaultToOnAndTheArcticServer() {
		Agent.Options o = Agent.Options.parse(null);
		assertTrue(o.looks);
		assertEquals("https://cosmetics.arcticlauncher.com", o.server);
	}

	@Test
	void theLauncherSwitchTurnsLooksOff() {
		assertFalse(Agent.Options.parse("looks=off").looks);
		assertTrue(Agent.Options.parse("looks=on").looks);
	}

	@Test
	void theServerCanBeChosenButOnlyAsAWebAddress() {
		assertEquals("http://127.0.0.1:1234", Agent.Options.parse("looks=on,server=http://127.0.0.1:1234/").server);
		assertEquals(Agent.Options.DEFAULT_SERVER, Agent.Options.parse("server=file:///etc/passwd").server);
	}

	@Test
	void theAccountComesWithItsUuidAndName() {
		Agent.Options o = Agent.Options.parse("self=15ca04c0103740f1bb700438e7761362,name=brksfrb2");
		assertEquals(java.util.UUID.fromString("15ca04c0-1037-40f1-bb70-0438e7761362"), o.self);
		assertEquals("brksfrb2", o.name);
		assertNull(Agent.Options.parse("self=15ca04c0103740f1bb700438e7761362").self, "both or neither");
		assertNull(Agent.Options.parse("self=nope,name=brksfrb2").name);
		assertNull(Agent.Options.parse("self=15ca04c0103740f1bb700438e7761362,name=bad name!").self);
	}

	@Test
	void plainGamesAreNotSkipped() {
		assertNull(Agent.Skip.reason(Arrays.asList("sodium-fabric-0.6.jar", "skinlayers3d-1.6.jar", "optifine_1.8.9_m5.jar"),
				Arrays.asList("-Xmx4G", "-javaagent:/x/arctic-agent.jar"), new Properties(), null));
	}

	@Test
	void theArcticClientAndPolariumAreLeftAlone() {
		assertTrue(Agent.Skip.reason(Arrays.asList("arctic-mod.jar"), NONE, new Properties(), null).contains("Arctic Client"));
		assertTrue(Agent.Skip.reason(Arrays.asList("polarium-arctic.jar"), NONE, new Properties(), null).contains("Polarium"));
	}

	@Test
	void skinModsAreLeftAlone() {
		for (String mod : Arrays.asList("customskinloader_forge-14.20.jar", "skinsrestorer-15.0.jar", "elyby-skinsystem-1.0.jar",
				"moreskin-1.2.jar", "skin-swapper-2.0.jar", "fabrictailor-2.3.jar", "skinshuffle-2.0.jar", "offlineskins-1.0.jar",
				"tlskincape-1.4.jar", "essential (fabric_1.20.1).jar", "essential-forge-1.8.9.jar", "minecraftcapes-fabric-1.21-12.0.jar",
				"capes-1.5.4+1.20.jar", "cosmetica-1.2.0-fabric.jar", "labymod-4.jar")) {
			assertNotNull(Agent.Skip.reason(Arrays.asList(mod), NONE, new Properties(), null), mod);
		}
	}

	@Test
	void authlibInjectorIsLeftAlone() {
		assertNotNull(Agent.Skip.reason(NONE, Arrays.asList("-javaagent:/opt/authlib-injector-1.2.5.jar=https://example"),
				new Properties(), null));
		Properties p = new Properties();
		p.setProperty("authlibinjector.side", "client");
		assertNotNull(Agent.Skip.reason(NONE, NONE, p, null));
	}

	@Test
	void classesOfSkinModsStopTheAgentWhileTheGameRuns() {
		assertNotNull(Agent.Skip.forClass("customskinloader/CustomSkinLoader"));
		assertNotNull(Agent.Skip.forClass("com/arcticlauncher/client/ArcticClient"));
		assertNotNull(Agent.Skip.forClass("com/arcticlauncher/polarium/Polarium"));
		assertNotNull(Agent.Skip.forClass("moe/yushi/authlibinjector/Premain"));
		for (String c : Arrays.asList("gg/essential/loader/stage0/EssentialLoader", "net/minecraftcapes/MinecraftCapes",
				"me/cael/capes/Capes", "cc/cosmetica/core/CosmeticaCore", "net/labymod/api/Laby")) {
			assertNotNull(Agent.Skip.forClass(c), c);
		}
		assertNull(Agent.Skip.forClass("com/arcticlauncher/agent/Hooks"));
		assertNull(Agent.Skip.forClass("net/minecraft/client/Minecraft"));
	}

	@Test
	void modFilesAreFoundOneFolderDeep(@TempDir File dir) throws Exception {
		File mods = new File(dir, "mods");
		new File(mods, "1.8.9").mkdirs();
		Files.write(new File(mods, "A.jar").toPath(), new byte[0]);
		Files.write(new File(mods, "1.8.9/CustomSkinLoader.jar").toPath(), new byte[0]);
		Files.write(new File(mods, "notes.txt").toPath(), new byte[0]);
		List<String> found = Agent.modFiles(dir);
		Collections.sort(found);
		assertEquals(Arrays.asList("a.jar", "customskinloader.jar"), found);
		assertEquals(NONE, Agent.modFiles(new File(dir, "missing")));
	}
}
