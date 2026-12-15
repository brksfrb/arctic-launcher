//#if MC >= 26.4
package com.arcticlauncher.mod;

import static org.junit.jupiter.api.Assertions.*;

import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.DebugStyle;
import com.arcticlauncher.client.feature.DebugStyle.Group;
import java.util.List;
import net.minecraft.client.gui.components.debug.DebugGroupContents;
import net.minecraft.client.gui.components.debug.DebugGroups;
import net.minecraft.network.chat.Component;
import org.junit.jupiter.api.Test;

class DebugGroupStyleTest {
	@Test void hiddenGroupsLoseTheirTitleAndAllFacts() {
		ClientConfig config = new ClientConfig();
		DebugStyle.setHidden(config, Group.TARGETED_BLOCK.ordinal(), true);
		for (var target : List.of(DebugGroups.LOOKING_AT_BLOCK, DebugGroups.LOOKING_AT_FLUID, DebugGroups.LOOKING_AT_ENTITY)) {
			var contents = new DebugGroupContents(target);
			contents.addFact("Coordinates", Component.literal("1, 2, 3"));
			contents.addFact("Type", Component.literal("minecraft:stone"));
			config.debugStyle = false;
			assertSame(contents, DebugGroupStyle.apply(contents, config));
			config.debugStyle = true;
			assertNull(DebugGroupStyle.apply(contents, config));
		}
		var memory = new DebugGroupContents(DebugGroups.MEMORY);
		memory.addFact("Used", Component.literal("300 MiB"));
		memory.addFact("Alloc rate", Component.literal("20 MiB/s"));
		assertEquals(2, DebugGroupStyle.apply(memory, config).lines().size());
		DebugStyle.setHidden(config, Group.SYSTEM.ordinal(), true);
		assertNull(DebugGroupStyle.apply(memory, config));
	}

	@Test void mixedFactsDoNotInheritThePreviousFilter() {
		ClientConfig config = new ClientConfig();
		config.debugStyle = true;
		DebugStyle.setHidden(config, Group.COORDINATES.ordinal(), true);
		DebugStyle.setHidden(config, Group.BIOME_AND_DIFFICULTY.ordinal(), true);
		var position = new DebugGroupContents(DebugGroups.POSITION);
		position.addFact("Section-Relative", Component.literal("01 02 03"));
		position.addFact("Facing", Component.literal("north"));
		position.addFact("Server Biome", Component.literal("minecraft:plains"));
		position.addFact("Speed", Component.literal("0"));
		assertEquals(List.of(DebugStyle.color("Facing: north", config), DebugStyle.color("Speed: 0", config)),
				DebugGroupStyle.apply(position, config).lines());
	}
}
//#endif
