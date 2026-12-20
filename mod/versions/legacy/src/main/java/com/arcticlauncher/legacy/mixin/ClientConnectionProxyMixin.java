package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.config.ProxyConfig;
import com.arcticlauncher.client.net.ProxyRoutes;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import io.netty.bootstrap.AbstractBootstrap;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelInitializer;
import java.net.InetAddress;
import java.net.UnknownHostException;
import net.minecraft.network.ClientConnection;
import net.minecraft.text.Text;
import com.arcticlauncher.legacy.PendingProxyConnection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Server connections through the user's SOCKS5 proxy: connect to the proxy
 * instead, with a handshake handler first in the pipeline that asks it for
 * the server by name. The "address" of a proxied server only carries its
 * name (ServerLookupMixin), so nothing was looked up locally.
 */
@Mixin(ClientConnection.class)
abstract class ClientConnectionProxyMixin implements PendingProxyConnection {
	@Shadow private Channel channel;
	@Unique private Channel arctic$pendingProxy;

	@Override
	public void arctic$pendingProxy(Channel pending) { arctic$pendingProxy = pending; }

	@Inject(method = "disconnect", at = @At("HEAD"))
	private void arctic$closePendingProxy(Text reason, CallbackInfo ci) {
		// SOCKS deliberately holds channelActive until its handshake completes.
		// Expose the transport only for cleanup, so vanilla can close it and retain
		// the failure reason without sending Minecraft packets into the handshake.
		if (channel == null && arctic$pendingProxy != null) channel = arctic$pendingProxy;
	}
	//#if MC >= 1.8
	private static final String CONNECT = "connect(Ljava/net/InetAddress;IZ)Lnet/minecraft/network/ClientConnection;";
	//#else
	// 1.7.10's has no native-transport (epoll) switch.
	private static final String CONNECT = "connect(Ljava/net/InetAddress;I)Lnet/minecraft/network/ClientConnection;";
	//#endif

	@WrapOperation(method = CONNECT,
			at = @At(value = "INVOKE", target = "Lio/netty/bootstrap/Bootstrap;handler(Lio/netty/channel/ChannelHandler;)Lio/netty/bootstrap/AbstractBootstrap;"))
	private static AbstractBootstrap<?, ?> arctic$proxyHandshake(Bootstrap bootstrap, ChannelHandler handler,
			Operation<AbstractBootstrap<?, ?>> original, @Local(argsOnly = true) InetAddress target, @Local(argsOnly = true) int port,
			@Local ClientConnection connection) {
		final String host = ProxyRoutes.nameOf(target);
		final ProxyConfig proxy = ProxyRoutes.current();
		if (proxy == null || !ProxyRoutes.routes(host)) {
			return original.call(bootstrap, handler);
		}
		final ChannelHandler game = handler;
		final int serverPort = port;
		return original.call(bootstrap, new ChannelInitializer<Channel>() {
			@Override
			protected void initChannel(Channel channel) {
				((PendingProxyConnection) connection).arctic$pendingProxy(channel);
				channel.pipeline().addLast("arctic_socks5", ProxyRoutes.tunnel(proxy, host, serverPort));
				channel.pipeline().addLast(game);
			}
		});
	}

	@WrapOperation(method = CONNECT,
			at = @At(value = "INVOKE", target = "Lio/netty/bootstrap/Bootstrap;connect(Ljava/net/InetAddress;I)Lio/netty/channel/ChannelFuture;"))
	private static ChannelFuture arctic$toProxy(Bootstrap bootstrap, InetAddress address, int port,
			Operation<ChannelFuture> original) throws UnknownHostException {
		ProxyConfig proxy = ProxyRoutes.current();
		if (proxy == null || !ProxyRoutes.routes(ProxyRoutes.nameOf(address))) {
			return original.call(bootstrap, address, port);
		}
		return original.call(bootstrap, InetAddress.getByName(proxy.host()), proxy.port);
	}
}
