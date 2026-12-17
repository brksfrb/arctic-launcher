//#if MC >= 26.4
package com.arcticlauncher.mod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.suggestions.CustomSuggestion;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.permissions.PermissionSetSupplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Runs the ban command tree through the checks Fabric's command API applies to every node on 26.4:
 * CommandsMixin.validateArgumentType (SerializableArgument.castOrThrow on each argument type) and the
 * suggestion validator (CustomSuggestion.castOrThrow). Those are the real classes from
 * fabric-command-api-v2, called with the vanilla registries bootstrapped, not a stand-in.
 */
class IntegratedBanCommandsFabricValidationTest {
	@BeforeAll
	static void bootstrap() {
		SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
	}

	private static CommandDispatcher<CommandSourceStack> dispatcher() {
		CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
		IntegratedBanCommands.register(dispatcher);
		return dispatcher;
	}

	private static void validateArgumentType(String name, ArgumentType<?> type) throws Exception {
		Method method = Class.forName("net.fabricmc.fabric.mixin.command.CommandsMixin").getDeclaredMethod(
				"validateArgumentType", String.class, ArgumentType.class,
				org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable.class);
		method.setAccessible(true);
		try {
			method.invoke(null, name, type, null);
		} catch (InvocationTargetException ex) {
			throw new AssertionError(name + ": " + ex.getCause(), ex.getCause());
		}
	}

	private static void collect(CommandNode<CommandSourceStack> node, List<ArgumentCommandNode<CommandSourceStack, ?>> out) {
		for (CommandNode<CommandSourceStack> child : node.getChildren()) {
			if (child instanceof ArgumentCommandNode<CommandSourceStack, ?> argument) {
				out.add(argument);
			}
			collect(child, out);
		}
	}

	@Test
	void everyArgumentTypeAndSuggestionPassesFabricValidation() throws Exception {
		List<ArgumentCommandNode<CommandSourceStack, ?>> arguments = new ArrayList<>();
		collect(dispatcher().getRoot(), arguments);
		// ban <target> [reason], pardon <target>, ban-ip <target>, pardon-ip <target>
		assertEquals(5, arguments.size());
		for (ArgumentCommandNode<CommandSourceStack, ?> node : arguments) {
			validateArgumentType(node.getName(), node.getType());
			SuggestionProvider<CommandSourceStack> suggestions = node.getCustomSuggestions();
			if (suggestions != null) {
				assertNotNull(CustomSuggestion.castOrThrow(suggestions), node.getName());
			}
		}
	}

	@Test
	void vanillaStringArgumentsAreAcceptedAndBrigadierOnesAreNot() throws Exception {
		validateArgumentType("a", net.minecraft.commands.arguments.StringArgument.word());
		validateArgumentType("b", net.minecraft.commands.arguments.StringArgument.greedyString());
		AssertionError ex = org.junit.jupiter.api.Assertions.assertThrows(AssertionError.class,
				() -> validateArgumentType("c", com.mojang.brigadier.arguments.StringArgumentType.word()));
		assertTrue(ex.getMessage().contains("Invalid argument type"), ex.getMessage());
	}

	@SuppressWarnings({"rawtypes", "unchecked"})
	private static ParseResults<CommandSourceStack> parse(CommandDispatcher<CommandSourceStack> dispatcher, String input) {
		// The requirement is a PermissionProviderCheck, which only reads permissions from the source.
		PermissionSetSupplier source = () -> PermissionSet.NO_PERMISSIONS;
		return ((CommandDispatcher) dispatcher).parse(input, source);
	}

	private static void assertParses(CommandDispatcher<CommandSourceStack> dispatcher, String input, String... nodes) {
		ParseResults<CommandSourceStack> parsed = parse(dispatcher, input);
		assertTrue(parsed.getExceptions().isEmpty(), input + ": " + parsed.getExceptions());
		assertFalse(parsed.getReader().canRead(), input + " left unread: " + parsed.getReader().getRemaining());
		assertEquals(List.of(nodes), parsed.getContext().getNodes().stream().map(n -> n.getNode().getName()).toList(), input);
		assertNotNull(parsed.getContext().build(input).getCommand(), input + " has no command");
	}

	@Test
	void banPardonAndListParse() {
		CommandDispatcher<CommandSourceStack> dispatcher = dispatcher();
		assertParses(dispatcher, "ban Alex", "ban", "target");
		assertParses(dispatcher, "ban Alex griefing the base", "ban", "target", "reason");
		assertParses(dispatcher, "pardon Alex", "pardon", "target");
		assertParses(dispatcher, "banlist", "banlist");
		assertParses(dispatcher, "banlist players", "banlist", "players");
		assertParses(dispatcher, "banlist ips", "banlist", "ips");
		assertParses(dispatcher, "ban-ip 203.0.113.9", "ban-ip", "target");
		assertParses(dispatcher, "ban-ip 2001:db8::1 spamming", "ban-ip", "target");
		assertParses(dispatcher, "pardon-ip 203.0.113.9", "pardon-ip", "target");
	}
}
//#endif
