package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.jupiter.api.Test;

/** The version adapters are not in the core's classpath: this keeps their Fuel Info wiring from being dropped. */
class FuelHookCoverageTest {
	private static String read(String relative) throws Exception {
		Path p = Paths.get("..", "versions").resolve(relative);
		if (!Files.exists(p)) {
			p = Paths.get("mod", "versions").resolve(relative);
		}
		return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
	}

	@Test
	void modernScreensDrawTheHoverAndRegisterTheirMixins() throws Exception {
		assertTrue(read("fabric/src/main/java/com/arcticlauncher/mod/ContainerOverlay.java").contains("FuelHover.draw("),
				"every container screen hook goes through ContainerOverlay");
		String json = read("fabric/src/main/resources/arctic.mixins.json");
		assertTrue(json.contains("<% if (fuelInfo) { %>\t\t\"FuelTooltipMixin\""));
		assertTrue(json.contains("\"FurnaceMenuAccess\"") && json.contains("\"ContainerPosAccess\""));
		assertTrue(read("fabric/common.gradle").contains("fuelInfo: atLeast('1.14')"));
		String hover = read("fabric/src/main/java/com/arcticlauncher/mod/FuelHover.java");
		assertTrue(hover.contains("catch (RuntimeException | LinkageError"), "a modded screen must never crash the render");
		assertTrue(hover.contains("FuelInfo.furnaceHit(") && hover.contains("FuelInfo.brewingHit("));
	}

	@Test
	void legacyScreensDrawTheHoverAndRegisterTheirMixin() throws Exception {
		assertTrue(read("legacy/src/main/java/com/arcticlauncher/legacy/mixin/HandledScreenLockMixin.java")
				.contains("LegacyFuel.draw("));
		assertTrue(read("legacy/src/main/resources/arctic-legacy.mixins.json").contains("\"FuelTooltipMixin\""));
		String fuel = read("legacy/src/main/java/com/arcticlauncher/legacy/LegacyFuel.java");
		assertTrue(fuel.contains("catch (RuntimeException | LinkageError"));
		assertTrue(fuel.contains("FurnaceBlockEntity.getBurnTime("), "the game's own fuel lookup, never a table of ours");
	}
}
