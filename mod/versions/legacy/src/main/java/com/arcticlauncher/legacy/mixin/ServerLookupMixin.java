package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.net.ProxyRoutes;
import java.net.InetAddress;
import java.net.UnknownHostException;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Joining a server looked its name up here, before connecting: through a
 * proxy it isn't looked up at all (the proxy does it), so the local DNS
 * never learns where you're going.
 */
//#if MC >= 1.8
@Mixin(targets = "net.minecraft.client.gui.screen.ConnectScreen$1")
//#else
// 1.7.10's connect thread (ConnectScreen's anonymous Thread) is unnamed in its yarn.
@Mixin(targets = "net.minecraft.client.class_1812")
//#endif
abstract class ServerLookupMixin {
	@Redirect(method = "run", at = @At(value = "INVOKE", target = "Ljava/net/InetAddress;getByName(Ljava/lang/String;)Ljava/net/InetAddress;"))
	private InetAddress arctic$lookup(String host) throws UnknownHostException {
		return ProxyRoutes.lookup(host);
	}
}
