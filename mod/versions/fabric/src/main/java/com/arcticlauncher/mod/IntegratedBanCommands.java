//#if MC >= 1.14
package com.arcticlauncher.mod;

import com.arcticlauncher.client.together.HostedBanCommands;
import com.arcticlauncher.client.together.HostedBanCommands.Action;
import com.arcticlauncher.client.together.WorldBanStore;
import com.arcticlauncher.mod.mixin.CommandSourceStackAccess;
//#if MC < 1.21.9
import com.mojang.authlib.GameProfile;
//#endif
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.ArgumentType;
//#if MC < 26.4
import com.mojang.brigadier.arguments.StringArgumentType;
//#endif
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import io.netty.channel.local.LocalAddress;
import java.net.SocketAddress;
import java.util.List;
import java.util.UUID;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
//#if MC >= 26.4
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.commands.suggestions.SuggestionProviders;
//#endif
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
//#if MC >= 1.21.9
import net.minecraft.server.players.NameAndId;
//#endif
import net.minecraft.server.players.ServerOpListEntry;

public final class IntegratedBanCommands extends HostedBanCommands<ServerPlayer> {
	private final IntegratedServer server;

	private IntegratedBanCommands(IntegratedServer server) {
		super((WorldBanStore.Holder) server.getPlayerList());
		this.server = server;
	}

	// 26.4 only accepts argument types that wrap a SerializableArgument (Fabric's Commands.argument hook calls
	// SerializableArgument.castOrThrow), so Brigadier's StringArgumentType is replaced by vanilla's StringArgument.
	private static ArgumentType<String> word() {
		//#if MC >= 26.4
		return StringArgument.word();
		//#else
		return StringArgumentType.word();
		//#endif
	}

	private static ArgumentType<String> greedy() {
		//#if MC >= 26.4
		return StringArgument.greedyString();
		//#else
		return StringArgumentType.greedyString();
		//#endif
	}

	private static String text(CommandContext<CommandSourceStack> ctx, String name) {
		//#if MC >= 26.4
		return StringArgument.getString(ctx, name);
		//#else
		return StringArgumentType.getString(ctx, name);
		//#endif
	}

	private static final org.apache.logging.log4j.Logger LOG = org.apache.logging.log4j.LogManager.getLogger("Arctic");

	/** Registers the commands; a failure is logged and never aborts the world load that is building the dispatcher. */
	public static void registerSafely(CommandDispatcher<CommandSourceStack> dispatcher) {
		try {
			register(dispatcher);
		} catch (Throwable t) {
			LOG.warn("Could not register the host ban commands", t);
		}
	}

	public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		dispatcher.register(root(Action.BAN)
				.then(target(Action.BAN, word())
						.executes(ctx -> run(ctx.getSource(), Action.BAN, value(ctx), null))
						.then(Commands.argument("reason", greedy())
								.executes(ctx -> run(ctx.getSource(), Action.BAN, value(ctx),
										text(ctx, "reason"))))));
		dispatcher.register(root(Action.PARDON)
				.then(target(Action.PARDON, word())
						.executes(ctx -> run(ctx.getSource(), Action.PARDON, value(ctx), null))));
		// A greedy argument accepts bare IPv6 literals. Only the first word is the target.
		dispatcher.register(root(Action.BAN_IP)
				.then(target(Action.BAN_IP, greedy()).executes(ctx -> {
					String value = value(ctx);
					int space = value.indexOf(' ');
					String ip = space < 0 ? value : value.substring(0, space);
					String reason = space < 0 ? "" : value.substring(space + 1).trim();
					return run(ctx.getSource(), Action.BAN_IP, ip, reason.isEmpty() ? null : reason);
				})));
		dispatcher.register(root(Action.PARDON_IP)
				.then(target(Action.PARDON_IP, greedy())
						.executes(ctx -> run(ctx.getSource(), Action.PARDON_IP, value(ctx).trim(), null))));
		dispatcher.register(root(Action.LIST).executes(ctx -> run(ctx.getSource(), Action.LIST, null, null))
				.then(Commands.literal("players").executes(ctx -> run(ctx.getSource(), Action.LIST, "players", null)))
				.then(Commands.literal("ips").executes(ctx -> run(ctx.getSource(), Action.LIST, "ips", null))));
	}

	private static LiteralArgumentBuilder<CommandSourceStack> root(Action action) {
		//#if MC >= 26.4
		// 26.4 only accepts PermissionProviderCheck as a requirement (CommandBox.canNodeRun throws for
		// anything else, which fails every world load). It sees permissions, not the entity, so the
		// nodes always pass and run() and the suggestions apply allowed().
		return Commands.literal(action.command).requires(net.minecraft.server.permissions.PermissionProviderCheck.ALWAYS_PASS.cast());
		//#else
		return Commands.literal(action.command).requires(IntegratedBanCommands::allowed);
		//#endif
	}

	private static RequiredArgumentBuilder<CommandSourceStack, String> target(Action action, ArgumentType<String> type) {
		//#if MC >= 26.4
		// Suggestions must also be vanilla CustomSuggestions (Fabric calls CustomSuggestion.castOrThrow on
		// them), so a lambda is wrapped by SuggestionProviders.serverOnly. The suggestion context is not a
		// CommandSourceStack, so the host check uses its entity.
		return Commands.argument("target", type).suggests(SuggestionProviders.serverOnly((server, ctx, builder) -> {
			if (!(server instanceof IntegratedServer) || !(ctx.getSource().entity() instanceof ServerPlayer)
					|| !allowed(server, (ServerPlayer) ctx.getSource().entity())) {
				return builder.buildFuture();
			}
			return SharedSuggestionProvider.suggest(new IntegratedBanCommands((IntegratedServer) server).suggestions(action), builder);
		}));
		//#else
		return Commands.argument("target", type).suggests((ctx, builder) ->
				SharedSuggestionProvider.suggest(commands(ctx.getSource()).suggestions(action), builder));
		//#endif
	}

	private static String value(CommandContext<CommandSourceStack> ctx) {
		return text(ctx, "target");
	}

	private static IntegratedBanCommands commands(CommandSourceStack source) {
		return new IntegratedBanCommands((IntegratedServer) source.getServer());
	}

	private static int run(CommandSourceStack source, Action action, String target, String reason)
			throws CommandSyntaxException {
		//#if MC >= 26.4
		if (!allowed(source)) {
			throw CommandSyntaxException.BUILT_IN_EXCEPTIONS.dispatcherUnknownCommand().create();
		}
		//#endif
		try {
			return commands(source).run(action, target, reason, message -> {
				Component text = Compat.literal(message);
				//#if MC >= 1.20
				source.sendSuccess(() -> text, action != Action.LIST);
				//#else
				source.sendSuccess(text, action != Action.LIST);
				//#endif
			});
		} catch (Rejected ex) {
			throw new SimpleCommandExceptionType(Compat.literal(ex.getMessage())).create();
		}
	}

	private static boolean allowed(CommandSourceStack source) {
		if (!(source.getServer() instanceof IntegratedServer) || !(source.getEntity() instanceof ServerPlayer)) {
			return false;
		}
		ServerPlayer player = (ServerPlayer) source.getEntity();
		// The executing entity can change in a vanilla command. Check who submitted it as well.
		CommandSource origin = ((CommandSourceStackAccess) (Object) source).arctic$source();
		//#if MC >= 1.21.2
		if (origin != player.commandSource()) {
		//#else
		if (origin != player) {
		//#endif
			return false;
		}
		return allowed(source.getServer(), player);
	}

	private static boolean allowed(net.minecraft.server.MinecraftServer server, ServerPlayer player) {
		if (address(player) instanceof LocalAddress) {
			return true;
		}
		//#if MC >= 1.21.9
		ServerOpListEntry op = server.getPlayerList().getOps().get(new NameAndId(player.getGameProfile()));
		//#else
		ServerOpListEntry op = server.getPlayerList().getOps().get(player.getGameProfile());
		//#endif
		//#if MC >= 26.4
		return op != null && op.permissions().hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_ADMIN);
		//#elif MC >= 1.21.11
		return op != null && Commands.LEVEL_ADMINS.check(op.permissions());
		//#else
		return op != null && op.getLevel() >= 3;
		//#endif
	}

	private static SocketAddress address(ServerPlayer player) {
		//#if MC >= 1.19.4
		return player.connection.getRemoteAddress();
		//#else
		return player.connection.connection.getRemoteAddress();
		//#endif
	}

	@Override
	protected List<ServerPlayer> players() {
		return server.getPlayerList().getPlayers();
	}

	@Override
	protected String name(ServerPlayer player) {
		return Compat.profileName(player.getGameProfile());
	}

	@Override
	protected UUID id(ServerPlayer player) {
		return Compat.profileId(player.getGameProfile());
	}

	@Override
	protected SocketAddress remote(ServerPlayer player) {
		return address(player);
	}

	@Override
	protected Profile resolveProfile(String name) {
		//#if MC >= 1.21.9
		return server.services().nameToIdCache().get(name).map(p -> new Profile(p.name(), p.id())).orElse(null);
		//#elif MC >= 1.17
		GameProfile profile = server.getProfileCache().get(name).orElse(null);
		//#else
		GameProfile profile = server.getProfileCache().get(name);
		//#endif
		//#if MC < 1.21.9
		return profile == null ? null : new Profile(Compat.profileName(profile), Compat.profileId(profile));
		//#endif
	}

	@Override
	protected String hostName() {
		//#if MC >= 1.19
		return Compat.profileName(server.getSingleplayerProfile());
		//#else
		return server.getSingleplayerName();
		//#endif
	}

	@Override
	protected void disconnect(ServerPlayer player, String message) {
		player.connection.disconnect(Compat.literal(message));
	}
}
//#endif
