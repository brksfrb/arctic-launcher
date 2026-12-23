package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.replay.Recorder;
import com.arcticlauncher.legacy.replay.LegacyReplayConnection;
import com.arcticlauncher.legacy.replay.LegacyReplayPlayback;
import com.arcticlauncher.legacy.replay.LegacyReplayRecording;
import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.ClientConnection;
//#if MC >= 1.8
import net.minecraft.network.NetworkSide;
//#endif
import net.minecraft.network.Packet;
import net.minecraft.network.listener.ClientLoginPacketListener;
import net.minecraft.network.listener.PacketListener;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Replays on the connection: each login records what it receives; a replay's own connection never does. */
@Mixin(ClientConnection.class)
abstract class ClientConnectionReplayMixin implements LegacyReplayConnection {
	//#if MC >= 1.8
	@Shadow
	@Final
	private NetworkSide side;
	//#else
	@Shadow
	@Final
	private boolean isClient;
	//#endif

	@Unique
	private volatile Recorder.Take arctic$take;
	@Unique
	private boolean arctic$replay;
	@Unique
	private boolean arctic$retired;

	@Inject(method = "setPacketListener", at = @At("HEAD"))
	private void arctic$listener(PacketListener listener, CallbackInfo ci) {
		//#if MC >= 1.8
		if (side != NetworkSide.CLIENTBOUND || arctic$replay || arctic$take != null) {
		//#else
		if (!isClient || arctic$replay || arctic$take != null) {
		//#endif
			return;
		}
		if (listener instanceof ClientLoginPacketListener) {
			arctic$take = LegacyReplayRecording.begin((ClientConnection) (Object) this);
		}
	}

	@Inject(method = "channelRead0(Lio/netty/channel/ChannelHandlerContext;Lnet/minecraft/network/Packet;)V", at = @At("HEAD"))
	@SuppressWarnings("rawtypes")
	private void arctic$record(ChannelHandlerContext ctx, Packet packet, CallbackInfo ci) {
		Recorder.Take take = arctic$take;
		if (take != null) {
			LegacyReplayRecording.record(take, packet);
		}
	}

	//#if MC >= 1.8
	@Inject(method = "handleDisconnection", at = @At("HEAD"), cancellable = true)
	private void arctic$closed(CallbackInfo ci) {
		Recorder.Take take = arctic$take;
		if (take != null) {
			arctic$take = null;
			take.end();
		}
		if (arctic$retired) {
			ci.cancel();
		} else if (arctic$replay) {
			LegacyReplayPlayback.INSTANCE.closed((ClientConnection) (Object) this);
		}
	}
	//#else
	/**
	 * 1.7.10 has no handleDisconnection: every close (the server, leaving the world, the channel
	 * going inactive) goes through disconnect, and whoever ticks the connection then tells its
	 * listener each tick.
	 */
	@Inject(method = "disconnect", at = @At("HEAD"))
	private void arctic$closed(net.minecraft.text.Text reason, CallbackInfo ci) {
		Recorder.Take take = arctic$take;
		if (take != null) {
			arctic$take = null;
			take.end();
		}
		if (arctic$replay && !arctic$retired) {
			LegacyReplayPlayback.INSTANCE.closed((ClientConnection) (Object) this);
		}
	}

	/** A connection replaced by a fresh one (jumping back) closes quietly: its old world doesn't hear of it. */
	@Inject(method = "getPacketListener", at = @At("HEAD"), cancellable = true)
	private void arctic$quietWhenRetired(org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<PacketListener> cir) {
		if (arctic$retired) {
			cir.setReturnValue(com.arcticlauncher.legacy.replay.LegacyReplayPlayback.QUIET);
		}
	}
	//#endif

	@Override
	public void arctic$markReplay() {
		arctic$replay = true;
	}

	@Override
	public void arctic$attach(Recorder.Take take) {
		if (!arctic$replay && arctic$take == null) {
			arctic$take = take;
		}
	}

	@Override
	public void arctic$retire() {
		arctic$retired = true;
	}
	//#if MC < 1.8

	@Override
	public boolean arctic$recording() {
		return arctic$take != null;
	}
	//#endif
}
