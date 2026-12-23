package com.arcticlauncher.legacy.mixin;
//#if MC < 1.8
import com.arcticlauncher.client.replay.ReplayChannel;
import com.arcticlauncher.legacy.replay.LegacyReplayConnection;
import com.arcticlauncher.legacy.replay.LegacyWirePacket;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import java.util.List;
import net.minecraft.network.DecoderHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * While a 1.7.10 connection is recorded, each packet it decodes keeps the bytes it was read from
 * (see LegacyWirePacket): the recording stores exactly what the server sent.
 */
@Mixin(DecoderHandler.class)
abstract class ReplayWireDecoderMixin {
	/** Where this frame starts in the buffer (one decoder per channel, on its own thread). */
	@Unique
	private int arctic$start;

	@Inject(method = "decode", at = @At("HEAD"))
	private void arctic$frameStart(ChannelHandlerContext ctx, ByteBuf buf, List<Object> out, CallbackInfo ci) {
		arctic$start = buf.readerIndex();
	}

	@Redirect(method = "decode", at = @At(value = "INVOKE", target = "Ljava/util/List;add(Ljava/lang/Object;)Z"))
	private boolean arctic$keepWire(List<Object> list, Object packet, ChannelHandlerContext ctx, ByteBuf buf, List<Object> out) {
		Object connection = ctx.pipeline().get(ReplayChannel.CONNECTION);
		if (packet instanceof LegacyWirePacket && connection instanceof LegacyReplayConnection
				&& ((LegacyReplayConnection) connection).arctic$recording()) {
			byte[] bytes = new byte[buf.readerIndex() - arctic$start];
			buf.getBytes(arctic$start, bytes);
			((LegacyWirePacket) packet).arctic$wire(bytes);
		}
		return list.add(packet);
	}
}
//#endif
