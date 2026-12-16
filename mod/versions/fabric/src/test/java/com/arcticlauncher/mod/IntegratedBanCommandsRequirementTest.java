//#if MC >= 26.4
package com.arcticlauncher.mod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.tree.CommandNode;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.permissions.PermissionProviderCheck;
import org.junit.jupiter.api.Test;

/** 26.4 throws "Unsupported predicate" while loading a world when a requirement is a plain lambda. */
class IntegratedBanCommandsRequirementTest {
	@Test
	void everyRequirementIsAPermissionProviderCheck() {
		CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
		IntegratedBanCommands.register(dispatcher);
		assertEquals(5, dispatcher.getRoot().getChildren().size());
		for (CommandNode<CommandSourceStack> node : dispatcher.getRoot().getChildren()) {
			assertTrue(node.getRequirement() instanceof PermissionProviderCheck,
					node.getName() + ": " + node.getRequirement());
		}
	}
}
//#endif
