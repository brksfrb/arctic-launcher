//#if MC >= 1.20
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.mod.ServerPingCache;
import java.util.List;
import java.util.concurrent.ThreadPoolExecutor;
import net.minecraft.client.gui.screens.multiplayer.ServerSelectionList;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.ServerList;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Fast Server Pings: expands the Multiplayer server list ping thread pool (5 -> 24) and applies
 * SWR caching so cached MOTDs, player counts, icons, and pings appear immediately while
 * revalidating in the background.
 */
@Mixin(ServerSelectionList.class)
abstract class ServerSelectionListMixin {
	@Shadow
	@Final
	static ThreadPoolExecutor THREAD_POOL;

	@Shadow
	@Final
	private List<ServerSelectionList.OnlineServerEntry> onlineServers;

	@Inject(method = "<clinit>", at = @At("TAIL"))
	private static void arctic$expandPingPool(CallbackInfo ci) {
		if (THREAD_POOL != null) {
			try {
				THREAD_POOL.setMaximumPoolSize(32);
				THREAD_POOL.setCorePoolSize(24);
			} catch (RuntimeException ignored) {
			}
		}
	}

	@Inject(method = "updateOnlineServers", at = @At("HEAD"))
	private void arctic$snapshotBeforeRefresh(ServerList servers, CallbackInfo ci) {
		if (ArcticClient.config() == null || !ArcticClient.config().fastServerPings || onlineServers == null) {
			return;
		}
		for (ServerSelectionList.OnlineServerEntry entry : onlineServers) {
			if (entry != null) {
				ServerPingCache.record(entry.getServerData());
			}
		}
	}

	@Inject(method = "updateOnlineServers", at = @At("TAIL"))
	private void arctic$hydrateFromCache(ServerList servers, CallbackInfo ci) {
		if (ArcticClient.config() == null || !ArcticClient.config().fastServerPings || servers == null) {
			return;
		}
		for (int i = 0; i < servers.size(); i++) {
			ServerData data = servers.get(i);
			ServerPingCache.hydrate(data);
		}
	}
}
//#endif
