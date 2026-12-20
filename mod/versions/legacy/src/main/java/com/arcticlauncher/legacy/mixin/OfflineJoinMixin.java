package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.together.OfflineJoin;
import com.mojang.authlib.GameProfile;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.player.ServerPlayerEntity;
import net.minecraft.network.ClientConnection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.server.network.ServerLoginNetworkHandler;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Friends who play offline joining through Play Together, an invite or a code. Their joins reach the world
 * from this PC (the tunnel connects to it), and the game already lets a joiner whose session didn't verify
 * into a world on the integrated server as an offline player. The world's sign-in check stays on for
 * everybody; this only refuses an offline joiner who takes the name of the host or of someone in the world.
 */
@Mixin(ServerLoginNetworkHandler.class)
abstract class OfflineJoinMixin {
	@Shadow
	@Final
	private MinecraftServer server;

	@Shadow
	@Final
	public ClientConnection connection;

	@Shadow
	private GameProfile profile;

	//#if MC >= 1.12
	@Shadow
	public abstract void method_14978(net.minecraft.text.Text reason);
	//#else
	@Shadow
	public abstract void disconnect(String reason);
	//#endif

	/** The joiner was turned away; the login must not carry on. */
	@Unique
	private boolean arctic$refused;

	@Inject(method = "acceptPlayer", at = @At("HEAD"), cancellable = true)
	private void arctic$offlineFriend(CallbackInfo ci) {
		if (arctic$refused) {
			ci.cancel();
			return;
		}
		// After a failed session the integrated server already fills in the offline UUID, so isComplete() is true.
		if (profile == null || !(server instanceof IntegratedServer)
				|| !OfflineJoin.isOfflineProfile(profile.getName(), profile.getId())) {
			return;
		}
		ClientConfig config = ArcticClient.config();
		SocketAddress remote = connection.getAddress();
		boolean loopback = remote instanceof InetSocketAddress && OfflineJoin.loopback(((InetSocketAddress) remote).getAddress());
		List<String> online = new ArrayList<>();
		//#if MC >= 1.8
		for (ServerPlayerEntity player : server.getPlayerManager().getPlayers()) {
			online.add(player.getGameProfile().getName());
		}
		//#else
		for (Object player : server.getPlayerManager().players) {
			online.add(((ServerPlayerEntity) player).getGameProfile().getName());
		}
		//#endif
		OfflineJoin.Verdict verdict = OfflineJoin.decide(config != null && config.allowOfflineFriends, true, loopback, false,
				profile.getName(), MinecraftClient.getInstance().getSession().getUsername(), online);
		if (verdict == OfflineJoin.Verdict.SAME_NAME || verdict == OfflineJoin.Verdict.DISABLED) {
			arctic$refused = true;
			String message = Lang.t(verdict == OfflineJoin.Verdict.SAME_NAME
					? "social.that_name_is_already_in_this_world"
					: "social.offline_friends_cant_join_this_world");
			//#if MC >= 1.12
			method_14978(new net.minecraft.text.LiteralText(message));
			//#else
			disconnect(message);
			//#endif
			ci.cancel();
		}
	}
}
